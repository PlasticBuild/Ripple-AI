package com.plasticbuild.ripple

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One explicitly selected, saved API recipient. Only this generation prompt is sent. */
internal object OnlineImageGeneration {
    const val NAME = "Online image generation"
    internal const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
    internal const val MAX_RESPONSE_BYTES = 18 * 1024 * 1024
    private const val MAX_IMAGE_CHARS = (MAX_IMAGE_BYTES + 2) / 3 * 4
    data class EncodedImage(val data: String, val mimeType: String? = null)

    suspend fun execute(context: Context, provider: ChatProvider, prompt: String, allowed: () -> Boolean = { true },
        post: (suspend (ProviderRecord, String, OnlineApiRequest, () -> Boolean) -> String)? = null,
    ): List<LumoAttachment> {
        val owner = currentCoroutineContext()
        val fingerprint = ImageGenerationSettings.fingerprint(context)
        fun checkpoint() {
            owner.ensureActive()
            if (!allowed() || ChatRoutingSettings.localOnly(context) || ImageGenerationSettings.fingerprint(context) != fingerprint)
                throw CancellationException("Image generation settings changed or online access was revoked")
        }
        if (ChatRoutingSettings.localOnly(context)) throw IOException("Local only is on. The image prompt was not sent online.")
        checkpoint()
        val target = ImageGenerationSettings.resolve(context)
        val record = target.record
        if (record.id != provider.key || record.kind == ProviderKind.LUMO)
            throw IOException("The image provider changed. Send the request again to the selected image provider.")
        fun recipientAllowed() = allowed() && !ChatRoutingSettings.localOnly(context) &&
            ImageGenerationSettings.fingerprint(context) == fingerprint && ProviderRegistry.records.value.any { it == record && it.enabled }
        checkpoint()
        if (!recipientAllowed()) throw CancellationException("The image connection changed")
        val request = request(record, target.model, prompt)
        val owned = mutableListOf<LumoAttachment>()
        var handedOff = false
        try {
            val result = try { withTimeout(180_000) {
                val key = ProviderRegistry.credential(context, record.id)
                checkpoint()
                if (!recipientAllowed()) throw CancellationException("The image connection changed")
                val body = (post ?: ::send)(record, key, request, ::recipientAllowed)
                checkpoint()
                if (!recipientAllowed()) throw CancellationException("The image connection changed")
                val images = try { withContext(Dispatchers.Default) { parse(record.kind, body) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { throw IOException("The provider did not return a complete supported image. Check the image model ID and its API access in Settings.") }
                for ((index, image) in images.withIndex()) {
                    checkpoint()
                    withContext(Dispatchers.Default) {
                        val bytes = decode(image.data)
                        try { owned += LumoPhotoEditing.output(bytes, "Generated image ${index + 1}.png") }
                        finally { bytes.fill(0) }
                    }
                }
                checkpoint()
                if (!recipientAllowed()) throw CancellationException("The image connection changed")
                owned.toList()
            } } catch (timeout: TimeoutCancellationException) {
                owner.ensureActive()
                throw IOException("The image provider took too long. Your prompt is kept; try again.")
            }
            checkpoint()
            if (!recipientAllowed()) throw CancellationException("The image connection changed")
            handedOff = true
            return result
        } finally {
            request.bytes.fill(0)
            if (!handedOff) owned.flatMap { it.images }.forEach { it.preview?.let { bitmap -> if (!bitmap.isRecycled) bitmap.recycle() } }
        }
    }

    internal fun request(record: ProviderRecord, model: String, prompt: String): OnlineApiRequest {
        require(ImageGenerationSettings.compatible(record) && ImageGenerationSettings.validModel(record.kind, model)) { "Choose a supported image connection and exact model ID." }
        require(prompt.trim().length in 1..4000 && prompt.none { it.isISOControl() && it !in "\n\r\t" }) { "Use one image prompt of at most 4,000 characters." }
        val endpoint = ProviderRegistry.endpoint(record.kind, record.endpoint)
        val payload: JSONObject
        val url: String
        if (record.kind == ProviderKind.GEMINI) {
            url = "$endpoint/models/${URLEncoder.encode(model.removePrefix("models/"), "UTF-8")}:generateContent"
            payload = JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("TEXT").put("IMAGE")))
        } else {
            url = "$endpoint/images/generations"
            payload = JSONObject().put("model", model).put("prompt", prompt).put("n", 1)
            // Official GPT Image always returns base64; its API rejects legacy response_format.
            if (record.kind != ProviderKind.OPENAI) payload.put("response_format", "b64_json")
        }
        return OnlineApiRequest(url, payload.toString().toByteArray(Charsets.UTF_8))
    }

    /** Nonstreaming complete response only. Text, thought images and remote URLs cannot become output cards. */
    internal fun parse(kind: ProviderKind, body: String): List<EncodedImage> {
        require(body.length <= MAX_RESPONSE_BYTES && body.toByteArray(Charsets.UTF_8).size <= MAX_RESPONSE_BYTES)
        val root = JSONObject(body)
        if (root.has("error")) throw IOException("The image API could not finish this request.")
        val result = mutableListOf<EncodedImage>()
        if (kind == ProviderKind.GEMINI) {
            if (root.optJSONObject("promptFeedback")?.has("blockReason") == true) throw IOException("The provider could not generate this image.")
            val candidates = root.optJSONArray("candidates") ?: throw IOException("No image returned")
            require(candidates.length() == 1)
            val candidate = candidates.getJSONObject(0)
            require(candidate.optString("finishReason") == "STOP")
            val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: throw IOException("No image returned")
            require(parts.length() <= 32)
            for (index in 0 until parts.length()) {
                val part = parts.optJSONObject(index) ?: continue
                if (part.optBoolean("thought", false)) continue
                val data = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data") ?: continue
                val mime = data.optString("mimeType").ifBlank { data.optString("mime_type") }
                require(mime in setOf("image/png", "image/jpeg", "image/webp"))
                val encoded = data.get("data") as? String ?: throw IOException("No image data returned")
                require(encoded.length in 4..MAX_IMAGE_CHARS)
                result += EncodedImage(encoded, mime)
            }
        } else {
            require(kind in setOf(ProviderKind.OPENAI, ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE))
            val rows = root.optJSONArray("data") ?: throw IOException("No image returned")
            require(rows.length() == 1)
            val row = rows.getJSONObject(0)
            if (row.has("respect_moderation") && !row.getBoolean("respect_moderation")) throw IOException("The provider could not generate this image.")
            val encoded = row.opt("b64_json") as? String ?: throw IOException("The provider returned no inline image. Choose a model that supports base64 image output.")
            require(encoded.length in 4..MAX_IMAGE_CHARS)
            result += EncodedImage(encoded)
        }
        require(result.size == 1) { "The provider did not return exactly one image." }
        return result
    }

    internal fun decode(encoded: String): ByteArray {
        require(encoded.length in 4..MAX_IMAGE_CHARS && encoded.length % 4 == 0 && encoded.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "+/=" }) { "Invalid image data" }
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        if (bytes.size !in 1..MAX_IMAGE_BYTES || Base64.encodeToString(bytes, Base64.NO_WRAP) != encoded) {
            bytes.fill(0); throw IOException("Invalid image data")
        }
        return bytes
    }

    private suspend fun send(record: ProviderRecord, key: String, request: OnlineApiRequest, recipientAllowed: () -> Boolean): String = withContext(Dispatchers.IO) {
        coroutineScope {
            val owner = currentCoroutineContext()
            fun checkpoint() { owner.ensureActive(); if (!recipientAllowed()) throw CancellationException("Image generation was revoked") }
            checkpoint()
            val http = OnlineRequestGuard.connect(URL(request.url)) { it.openConnection() as HttpURLConnection }
            val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { http.disconnect() } }
            try {
                http.requestMethod = "POST"; http.doOutput = true; http.useCaches = false; http.instanceFollowRedirects = false
                http.connectTimeout = 20_000; http.readTimeout = 90_000
                http.setRequestProperty("Content-Type", "application/json"); http.setRequestProperty("Accept", "application/json")
                http.setRequestProperty("Accept-Encoding", "identity"); http.setRequestProperty("Cookie", ""); http.setRequestProperty("Cookie2", "")
                if (record.kind == ProviderKind.GEMINI) http.setRequestProperty("x-goog-api-key", key)
                else http.setRequestProperty("Authorization", "Bearer $key")
                http.setFixedLengthStreamingMode(request.bytes.size)
                checkpoint()
                http.run { OnlineRequestGuard.requireAllowed(url.toExternalForm()); outputStream }.use { output ->
                    var offset = 0
                    while (offset < request.bytes.size) {
                        checkpoint(); val count = minOf(8192, request.bytes.size - offset)
                        output.write(request.bytes, offset, count); offset += count
                    }
                }
                checkpoint()
                val code = http.responseCode; checkpoint()
                if (code != 200) throw IOException(when (code) {
                    401, 403 -> "${record.title} did not authorize image generation. Check the API key and image model access in Settings."
                    429 -> "${record.title}'s API limit was reached. Check its quota or try later."
                    in 300..399 -> "The image API redirected. Update the connection with its final HTTPS endpoint."
                    else -> "${record.title} returned an image API error ($code). Check the exact image model ID and access in Settings."
                })
                if (!http.contentType.orEmpty().startsWith("application/json", true)) throw IOException("The image provider returned an unsupported response format.")
                if (http.contentLengthLong > MAX_RESPONSE_BYTES) throw IOException("The image response was too large.")
                val encoding = http.contentEncoding.orEmpty()
                if (encoding.isNotBlank() && !encoding.equals("identity", true)) throw IOException("The image response used an unsupported encoding.")
                http.inputStream.use { bounded(it, ::checkpoint).toString(Charsets.UTF_8) }
            } finally { cancellation.cancel(); http.disconnect() }
        }
    }

    internal fun bounded(input: InputStream, checkpoint: () -> Unit = {}): ByteArray {
        val output = ByteArrayOutputStream(); val buffer = ByteArray(8192)
        while (true) {
            checkpoint(); val count = input.read(buffer); if (count < 0) break
            if (count > MAX_RESPONSE_BYTES - output.size()) throw IOException("The image response was too large.")
            output.write(buffer, 0, count)
        }
        checkpoint(); return output.toByteArray()
    }
}
