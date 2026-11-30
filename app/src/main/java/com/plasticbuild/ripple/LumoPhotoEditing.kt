package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** Native Lumo image tools. Callers own fresh online/media approval; no history or file originals enter this API. */
internal object LumoPhotoEditing {
    const val NAME = "Lumo image tools"
    const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
    const val MAX_PIXELS = 4_194_304
    private const val MAX_BASE64 = (MAX_IMAGE_BYTES / 3) * 4
    private const val MAX_SIDE = 4096
    private const val MAX_IMAGES = 4
    private const val MAX_PROMPT = 4000
    private val ratios = setOf("1:1", "2:3", "3:2", "9:16", "16:9")
    enum class Operation { GENERATE, EDIT }
    data class Plan(val operation: Operation, val prompt: String, val aspectRatio: String = "1:1", val forceLumo: Boolean = false)
    sealed interface Decision {
        data object None : Decision
        data class Clarify(val message: String) : Decision
        data class Run(val plan: Plan, val description: String) : Decision
    }
    private fun forbiddenControl(char: Char) = char.isISOControl() && char !in "\r\n\t"

    fun decide(text: String, sources: List<LumoAttachment>): Decision {
        val original = text.trim()
        if (original.isEmpty() || original.any(::forbiddenControl) || original.first() in "\"'`<") return Decision.None
        val polite = original.replace(Regex("^(?:please\\s+)?(?:(?:can|could|would) you\\s+)?(?:please\\s+)?", RegexOption.IGNORE_CASE), "")
        val named = polite.startsWith("Use Lumo to ", true)
        val command = if (named) polite.substring(12) else polite
        if (original.length > MAX_PROMPT) return if (Regex("^(?:modify with lumo\\s*:|generate with lumo\\s*:|(?:create|generate|draw|make) (?:me )?(?:a |an )?(?:image|picture|photo|illustration)\\b|(?:edit|modify|change|retouch|transform) (?:this|the attached|my|the) (?:image|photo|picture)\\b)", RegexOption.IGNORE_CASE).containsMatchIn(command))
            Decision.Clarify("Shorten the image instructions to 4,000 characters or fewer. Nothing was sent to an image provider.") else Decision.None
        fun match(pattern: String) = Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).matchEntire(command)
        val explicitModify = match("modify with lumo\\s*:\\s*(.*)")
        // A phrase described in prose is reference text, even when it starts with an edit verb.
        // The visible Modify action has an explicit prefix and accepts arbitrary edit instructions.
        val describesPhotoEdit = Regex("^(?:(?:edit|modify|change|retouch|transform) (?:this|the attached|my|the) (?:image|photo|picture)\\b|make (?:this|the attached|my) (?:image|photo|picture)\\b|(?:remove|erase|replace|add)\\b)", RegexOption.IGNORE_CASE).containsMatchIn(command)
        if (explicitModify == null && describesPhotoEdit && Regex("\\b(?:is|was|means|refers to)\\s+(?:(?:a|an|the|just|only|merely)\\s+)*(?:command|phrase|example|instruction|tutorial|expression|wording)\\b", RegexOption.IGNORE_CASE).containsMatchIn(command)) return Decision.None
        val directEditVerb = "(?:remove|erase|replace|add|make|change|turn|color|recolor|crop|resize|rotate|blur|sharpen|brighten|darken|increase|decrease|draw|paint|fix|clean|restore|enhance|adjust|convert)"
        val edit = explicitModify?.groupValues?.get(1)
            ?: match("(?:edit|modify|change|retouch|transform) (?:this|the attached|my|the) (?:image|photo|picture)(?:\\s*[:,]\\s*|\\s+(?:to|with|by|so|into|as)\\s+|\\s+(?=$directEditVerb\\b))(.*)")?.groupValues?.get(1)
            ?: match("make (?:this|the attached|my) (?:image|photo|picture) look like (.*)")?.groupValues?.get(1)
            ?: semanticEdit(command, sources)
        if (edit != null || match("(?:edit|modify) (?:this|the attached|my|the) (?:image|photo|picture)[.!?]?") != null) {
            if (edit.isNullOrBlank()) return Decision.Clarify("Describe the change you want to make to the image.")
            if (sources.size != 1 || sources.single().pdf != null || sources.single().images.size != 1)
                return Decision.Clarify("Choose one image to modify with Lumo, then describe the change.")
            return Decision.Run(Plan(Operation.EDIT, edit.trim()), "Modify the selected image with Lumo")
        }
        val generate = match("generate with lumo\\s*:\\s*(.*)")?.groupValues?.get(1)
            ?: match("(?:create|generate|draw|make) (?:me )?(?:a |an )?(?:image|picture|photo|illustration)(?: (?:of|with|depicting) |\\s*:\\s*)(.*)")?.groupValues?.get(1)
        if (generate != null || match("(?:create|generate|draw|make) (?:me )?(?:a |an )?(?:image|picture|photo|illustration)[.!?]?") != null) {
            if (generate.isNullOrBlank()) return Decision.Clarify("Describe the image you want to create.")
            return Decision.Run(Plan(Operation.GENERATE, generate.trim(), forceLumo = named || Regex("^generate with lumo\\s*:", RegexOption.IGNORE_CASE).containsMatchIn(command)), "Create an image")
        }
        return Decision.None
    }

    /** Bounded direct photo edits; exact on-device color/geometry commands keep their own route. */
    private fun semanticEdit(command: String, sources: List<LumoAttachment>): String? {
        if (command.length > 1200 || command.any { it in "\r\n\"'`<>;" } || Regex("(?:https?|content|file|intent):|\\b(?:if|unless|suppose|pretend|example|tutorial|means|explain|upload|send|share|download|delete|save|files?|links?|urls?|metadata|exif|gps|geotag|location)\\b", RegexOption.IGNORE_CASE).containsMatchIn(command)) return null
        val target = "(?:this|attached|selected|the attached|the selected) (?:image|photo|picture)"
        val subject = "([^\\r\\n]{1,240}?)"
        val patterns = listOf(
            "(?:remove|erase) $subject from $target[.!?]?",
            "add $subject (?:to|onto|in) $target[.!?]?",
            "replace $subject (?:in|on|of) $target with $subject[.!?]?",
            "replace $subject with $subject (?:in|on) $target[.!?]?",
        )
        if (patterns.none { Regex(it, RegexOption.IGNORE_CASE).matches(command) }) return null
        if (AssistantImageUtilities.decide(command, sources) is AssistantImageUtilities.Decision.Run) return null
        return command
    }

    internal fun valid(plan: Plan) = plan.prompt.isNotBlank() && plan.prompt.length <= MAX_PROMPT &&
        plan.prompt.none(::forbiddenControl) && plan.aspectRatio in ratios

    /** `sources` contains only the selected prepared JPEG, never the conversation or LumoDocument bytes. */
    internal fun payload(plan: Plan, sources: List<LumoAttachment>, model: String): JSONObject {
        if (!valid(plan) || model !in LumoModel.entries.map { it.id }) throw IOException("These Lumo image settings are invalid.")
        val parts = JSONArray()
        val prompt = if (plan.operation == Operation.EDIT) {
            if (sources.size != 1 || sources.single().pdf != null || sources.single().images.size != 1)
                throw IOException("Choose exactly one image to modify.")
            val encoded = preparedJpeg(sources.single().images.single().jpeg)
            val marker = "<lumo-image id=\"${UUID.randomUUID()}\" source=\"user\" name=\"selected-image.jpg\" />"
            parts.put(JSONObject().put("type", "text").put("text", plan.prompt + "\n" + marker))
            parts.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$encoded")))
            null
        } else {
            if (sources.isNotEmpty()) throw IOException("Image generation accepts only your new prompt. Choose Modify to edit an image.")
            plan.prompt
        }
        val message = JSONObject().put("role", "user").put("content", prompt ?: parts)
        return JSONObject().put("model", model).put("messages", JSONArray().put(message)).put("stream", true)
            .put("stream_options", JSONObject().put("include_usage", true)).put("reasoning_effort", "none")
            .put("tools", JSONArray().put(JSONObject().put("name", if (plan.operation == Operation.EDIT) "edit_image" else "generate_image")))
            .put("tool_choice", "auto").put("lumo", JSONObject().put("client_type", "frontend").put("target", "message").put("image_aspect_ratio", plan.aspectRatio))
    }

    /** Bound a restored prepared raster before metadata sanitization can render it. */
    internal fun preparedJpeg(selected: String): String {
        fun validate(encoded: String) {
            val bytes = base64(encoded, 3 * 1024 * 1024)
            try { imageInfo(bytes, maxPixels = MAX_PIXELS, maxSide = 1600).also { if (it.mime != "image/jpeg") throw IOException("Use a prepared JPEG for Lumo image editing.") } }
            finally { bytes.fill(0) }
        }
        validate(selected)
        return PhotoUploadPrivacy.outgoingJpeg(selected).also(::validate)
    }

    suspend fun execute(context: Context, plan: Plan, sources: List<LumoAttachment>, allowed: () -> Boolean = { true },
        model: String = LumoModelSettings.get(context).id): List<LumoAttachment> {
        val owner = currentCoroutineContext()
        if (plan.operation == Operation.EDIT && GhostOnlinePolicy.active())
            throw IOException("Original photos stay on this device in Ghost chats. Use a normal chat to modify an image with Lumo.")
        val provider = ProviderRegistry.resolve(context, "lumo")
        if (provider?.kind != ProviderKind.LUMO || !provider.enabled) throw IOException("Lumo is unavailable in provider settings.")
        fun checkpoint() {
            owner.ensureActive()
            if (ChatRoutingSettings.localOnly(context)) throw IOException("Local only is on. Nothing was sent to Lumo image tools.")
            if (!allowed()) throw CancellationException("Lumo image approval or settings changed")
        }
        checkpoint()
        if (!valid(plan)) throw IOException("These Lumo image settings are invalid.")
        DeviceConnectivity.requireOnline(context, "Lumo image tools")
        val request = withContext(Dispatchers.Default) { checkpoint(); payload(plan, sources, model) }
        checkpoint()
        val images = request(request, ::checkpoint)
        val outputs = mutableListOf<LumoAttachment>()
        var handedOff = false
        try {
            for ((index, image) in images.withIndex()) {
                checkpoint()
                val produced = output(image, "Lumo-${if (plan.operation == Operation.EDIT) "modified" else "generated"}${if (images.size > 1) "-${index + 1}" else ""}.png")
                if (outputs.sumOf { it.document?.size?.toLong() ?: 0L } + (produced.document?.size ?: 0) > MAX_IMAGE_BYTES) {
                    produced.discard(); throw IOException("Lumo's generated PNG files exceed the 12 MiB result limit.")
                }
                outputs += produced
            }
            checkpoint()
            handedOff = true
            return outputs.toList()
        } finally {
            images.forEach { it.fill(0) }
            if (!handedOff) outputs.forEach(LumoAttachment::discard)
        }
    }

    private suspend fun request(payload: JSONObject, checkpoint: () -> Unit): List<ByteArray> {
        val stream = Stream()
        var handedOff = false
        try {
            val result = withContext(Dispatchers.IO) { coroutineScope {
            val http = OnlineRequestGuard.connect(URL(LumoProtocol.ENDPOINT)) { it.openConnection() as HttpURLConnection }
            val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { http.disconnect() }
            }
            try {
                checkpoint()
                http.requestMethod = "POST"; http.doOutput = true; http.useCaches = false; http.instanceFollowRedirects = false
                http.connectTimeout = 20000; http.readTimeout = 60000
                http.setRequestProperty("Content-Type", "application/json"); http.setRequestProperty("Accept", "text/event-stream")
                http.setRequestProperty("x-pm-appversion", "web-lumo@5.0.999.999")
                http.setRequestProperty("Cookie", ""); http.setRequestProperty("Cookie2", "")
                val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                try { http.setFixedLengthStreamingMode(bytes.size); checkpoint(); http.run { OnlineRequestGuard.requireAllowed(url.toExternalForm()); outputStream }.use { it.write(bytes) } }
                finally { bytes.fill(0) }
                if (http.responseCode != 200) throw IOException(when (http.responseCode) {
                    401, 403 -> "Lumo image tools are unavailable for this guest session. Try Lumo while signed in."
                    429 -> "Lumo's image limit was reached. Try again later or use Lumo while signed in."
                    413 -> "Lumo could not accept this image size. Choose a smaller image."
                    else -> "Lumo image tools returned an error (${http.responseCode})."
                })
                val deadline = SystemClock.elapsedRealtime() + 180000L
                http.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        checkpoint()
                        if (SystemClock.elapsedRealtime() > deadline) throw IOException("Lumo image tools took too long.")
                        val line = line(reader) {
                            checkpoint()
                            if (SystemClock.elapsedRealtime() > deadline) throw IOException("Lumo image tools took too long.")
                        } ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.substring(5).trim()
                        if (data.isEmpty()) continue
                        stream.consume(data)
                        if (stream.done) break
                    }
                }
                checkpoint()
                stream.finish()
            } finally {
                cancellation.cancel(); http.disconnect()
            }
            } }
            currentCoroutineContext().ensureActive()
            handedOff = true
            return result
        } finally { if (!handedOff) stream.discard() }
    }

    private fun line(reader: BufferedReader, checkpoint: () -> Unit): String? {
        val result = StringBuilder()
        while (true) {
            if (result.length % 4096 == 0) checkpoint()
            val ch = reader.read()
            if (ch == -1) return result.takeIf { it.isNotEmpty() }?.toString()
            if (ch == 10) return result.toString().removeSuffix("\r")
            if (result.length >= MAX_BASE64 + 8192) throw IOException("Lumo returned an oversized image event.")
            result.append(ch.toChar())
        }
    }

    /** Server image events contain complete base64 rasters, never URLs or text markdown. */
    internal class Stream {
        private val images = linkedMapOf<String, ByteArray>()
        private var total = 0L
        private var textLength = 0
        private var events = 0
        var done = false; private set
        fun consume(data: String) {
            if (done) throw IOException("Lumo sent data after the image stream finished.")
            if (++events > 20000 || data.length > MAX_BASE64 + 8192) throw IOException("Lumo image response was too large.")
            if (data == "[DONE]") { done = true; return }
            val value = try { JSONObject(data) } catch (_: Exception) { throw IOException("Lumo returned an invalid image event.") }
            if (value.has("error") || value.optString("type") in setOf("error", "tool-error", "timeout", "rejected", "harmful"))
                throw IOException("Lumo could not complete this image request. Nothing was created.")
            if (value.optString("type") == "done") { done = true; return }
            val image = when {
                value.optString("object") == "lumo.image_data" -> value.optJSONObject("image") ?: throw IOException("Lumo returned an invalid image event.")
                value.optString("type") == "image_data" && (!value.has("is_final") || value.opt("is_final") == true) -> value
                else -> null
            }
            if (image != null) {
                if (image.has("encrypted") && image.opt("encrypted") !is Boolean || image.optBoolean("encrypted", false))
                    throw IOException("Lumo returned an encrypted image that this guest connection cannot open. Use Lumo while signed in.")
                val id = image.opt(if (value.optString("object") == "lumo.image_data") "id" else "image_id") as? String
                val encoded = image.opt("data") as? String
                if (id == null || !id.matches(Regex("[A-Za-z0-9_.:-]{1,128}")) || encoded == null) throw IOException("Lumo returned an invalid image event.")
                val bytes = base64(encoded)
                if (id in images) { val same = images.getValue(id).contentEquals(bytes); bytes.fill(0); if (!same) throw IOException("Lumo returned conflicting image data."); return }
                if (images.size >= MAX_IMAGES || total + bytes.size > MAX_IMAGE_BYTES) { bytes.fill(0); throw IOException("Lumo returned too many or oversized images.") }
                total += bytes.size; images[id] = bytes
            }
            val delta = value.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
            if (delta != null && delta.optBoolean("encrypted", false)) throw IOException("Lumo returned an encrypted response this guest connection cannot open.")
            textLength += (delta?.opt("content") as? String)?.length ?: 0
            if (textLength > 64000) throw IOException("Lumo image response was too long.")
        }
        fun finish(): List<ByteArray> {
            if (!done) throw IOException("Lumo's image response did not finish. No result was retained.")
            if (images.isEmpty()) throw IOException("Lumo did not return an image. Guest image access or its image limit may be unavailable; try Lumo while signed in.")
            return images.values.toList()
        }
        fun discard() { images.values.forEach { it.fill(0) }; images.clear() }
    }

    private fun base64(value: String, maximum: Int = MAX_IMAGE_BYTES): ByteArray {
        if (value.isEmpty() || value.length > ((maximum + 2) / 3) * 4 || value.length % 4 != 0 ||
            !value.matches(Regex("[A-Za-z0-9+/]*={0,2}"))) throw IOException("The returned image encoding is invalid or too large.")
        val bytes = try { Base64.decode(value, Base64.NO_WRAP) } catch (_: Exception) { throw IOException("The returned image encoding is invalid.") }
        if (bytes.size > maximum || Base64.encodeToString(bytes, Base64.NO_WRAP) != value) { bytes.fill(0); throw IOException("The returned image encoding is invalid or too large.") }
        return bytes
    }

    private data class ImageInfo(val mime: String, val width: Int, val height: Int)
    private fun imageInfo(bytes: ByteArray, maxPixels: Int = MAX_PIXELS, maxSide: Int = MAX_SIDE): ImageInfo {
        if (bytes.size !in 12..MAX_IMAGE_BYTES) throw IOException("The returned image is empty or too large.")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outMimeType !in setOf("image/png", "image/jpeg", "image/webp") || options.outWidth !in 1..maxSide ||
            options.outHeight !in 1..maxSide || options.outWidth.toLong() * options.outHeight > maxPixels)
            throw IOException("Use a static PNG, JPEG or WebP image up to four megapixels and 4,096 pixels per side.")
        completeStatic(bytes, options.outMimeType)
        return ImageInfo(options.outMimeType, options.outWidth, options.outHeight)
    }

    private fun completeStatic(bytes: ByteArray, mime: String) {
        fun ascii(offset: Int, count: Int) = String(bytes, offset, count, Charsets.US_ASCII)
        fun uint(offset: Int, little: Boolean): Long = (0..3).fold(0L) { sum, index -> sum or ((bytes[offset + index].toLong() and 255) shl (8 * if (little) index else 3 - index)) }
        fun invalid(): Nothing = throw IOException("Lumo returned an incomplete or animated image. No result was retained.")
        when (mime) {
            "image/jpeg" -> if ((bytes[0].toInt() and 255) != 255 || (bytes[1].toInt() and 255) != 216 ||
                (bytes[bytes.size - 2].toInt() and 255) != 255 || (bytes.last().toInt() and 255) != 217) invalid()
            "image/png" -> {
                if (!bytes.take(8).toByteArray().contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))) invalid()
                var offset = 8; var chunks = 0; var ended = false
                while (offset + 12 <= bytes.size && ++chunks <= 10000) {
                    val length = uint(offset, false); val type = ascii(offset + 4, 4)
                    if (length > bytes.size - offset - 12 || type == "acTL") invalid()
                    offset += length.toInt() + 12
                    if (type == "IEND") { if (length != 0L || offset != bytes.size) invalid(); ended = true; break }
                }
                if (!ended) invalid()
            }
            "image/webp" -> {
                if (ascii(0, 4) != "RIFF" || ascii(8, 4) != "WEBP" || uint(4, true) != bytes.size.toLong() - 8) invalid()
                var offset = 12; var chunks = 0
                while (offset + 8 <= bytes.size && ++chunks <= 10000) {
                    val type = ascii(offset, 4); val length = uint(offset + 4, true)
                    if (length > bytes.size - offset - 8 || type in setOf("ANIM", "ANMF") || type == "VP8X" && length > 0 && (bytes[offset + 8].toInt() and 2) != 0) invalid()
                    offset += length.toInt() + 8 + (length.toInt() and 1)
                }
                if (offset != bytes.size) invalid()
            }
        }
    }

    /** Shared inline-raster output validator for saved image providers; never fetches generated URLs. */
    internal suspend fun output(bytes: ByteArray, name: String): LumoAttachment {
        var owned: LumoAttachment? = null
        var handedOff = false
        try {
            val result = withContext(Dispatchers.Default) {
                currentCoroutineContext().ensureActive()
                val info = imageInfo(bytes)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
                    ?: throw IOException("The returned image could not be decoded.")
                try {
                    if (bitmap.width != info.width || bitmap.height != info.height) throw IOException("The returned image dimensions changed while decoding.")
                    val stream = object : ByteArrayOutputStream() {
                        override fun write(b: Int) { if (count >= MAX_IMAGE_BYTES) throw IOException("The generated PNG is too large."); super.write(b) }
                        override fun write(b: ByteArray, off: Int, len: Int) { if (len < 0 || count.toLong() + len > MAX_IMAGE_BYTES) throw IOException("The generated PNG is too large."); super.write(b, off, len) }
                    }
                    val encoded = stream.use { if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("Could not save the returned image."); it.toByteArray() }
                    try {
                        currentCoroutineContext().ensureActive()
                        val preview = LumoAttachments.fromBitmap(bitmap, name)
                        owned = preview
                        preview.copy(document = LumoDocument.fromBytes(encoded, "image/png")).also { owned = it }
                    } finally { encoded.fill(0) }
                } finally { bitmap.recycle() }
            }
            currentCoroutineContext().ensureActive()
            handedOff = true
            return result
        } finally { if (!handedOff) owned?.discard() }
    }
}
