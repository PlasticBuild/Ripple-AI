package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Explicit user-configured API connections. No website cookies, implicit login or cross-provider retry. */
internal object OnlineProviderTransport {
    suspend fun complete(record: ProviderRecord, key: String, history: List<LumoMessage>, system: String,
        update: (String) -> Unit): String =
        completeWithConnection(record, key, history, system, { it.openConnection() as HttpURLConnection }, update)

    internal suspend fun completeWithConnection(record: ProviderRecord, key: String,
        history: List<LumoMessage>, system: String, open: (URL) -> HttpURLConnection,
        update: (String) -> Unit): String {
        return try { withTimeout(180_000) { withContext(Dispatchers.IO) {
            coroutineScope {
                val owner = currentCoroutineContext()
                fun recheck() { owner.ensureActive(); owner[AssistantRecoveryTransportCheck]?.check() }
                recheck()
                if (GhostOnlinePolicy.active() && OnlineMediaProcessing.hasPhotos(history))
                    throw IOException("Ghost photo assistance requires a local AI description. Original photos were not sent online.")
                // Metadata normalization can decode a legacy photo. Finish it off
                // the UI thread and before opening any connection or sending bytes.
                val request = OnlineProviderProtocol.request(record, history, system)
                try {
                recheck()
                val http = OnlineRequestGuard.connect(URL(request.url), open)
                val cancel = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { http.disconnect() } }
                try {
                    recheck()
                    http.requestMethod = "POST"; http.doOutput = true; http.useCaches = false; http.instanceFollowRedirects = false
                    http.connectTimeout = 20_000; http.readTimeout = 45_000
                    http.setRequestProperty("Content-Type", "application/json"); http.setRequestProperty("Accept", "text/event-stream")
                    when (record.kind) {
                        ProviderKind.GEMINI -> http.setRequestProperty("x-goog-api-key", key)
                        ProviderKind.CLAUDE -> { http.setRequestProperty("x-api-key", key); http.setRequestProperty("anthropic-version", "2023-06-01") }
                        else -> http.setRequestProperty("Authorization", "Bearer $key")
                    }
                    http.setFixedLengthStreamingMode(request.body.size())
                    recheck()
                    http.run { OnlineRequestGuard.requireAllowed(url.toExternalForm()); outputStream }.use(request.body::writeToAndRelease)
                    recheck()
                    if (http.responseCode != 200) throw IOException(when (http.responseCode) {
                        401, 403 -> "${record.title} did not authorize this request. Check its API key and model access in Settings."
                        429 -> "${record.title}'s API usage limit was reached. Check your provider's quota or try later."
                        413 -> "This provider could not accept these attachments. Try a smaller file."
                        301, 302, 303, 307, 308 -> "The API endpoint redirected. Update the connection with its final HTTPS API URL."
                        else -> "${record.title} returned an API error (${http.responseCode}). Check its model ID and connection settings."
                    })
                    val stream = OnlineProviderStream(record.kind)
                    var lastUpdate = 0L
                    http.inputStream.reader(Charsets.UTF_8).use { reader ->
                        val lines = BoundedSseLineReader(reader, 1024 * 1024)
                        val data = StringBuilder(); var received = 0L
                        while (!stream.done) {
                            recheck()
                            val line = lines.readLine()
                            recheck()
                            if (line == null || line.isEmpty()) {
                                if (data.isNotEmpty()) {
                                    stream.accept(data.toString()); data.clear()
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (now - lastUpdate >= 80 || stream.done) { update(stream.text); lastUpdate = now }
                                }
                                if (line == null) break
                            } else if (line.startsWith("data:")) {
                                received += line.length
                                if (received > 16 * 1024 * 1024 || data.length + line.length > 1024 * 1024) throw IOException("The provider response was too large.")
                                if (data.isNotEmpty()) data.append('\n')
                                data.append(line.substring(5).trimStart())
                            }
                        }
                    }
                    recheck()
                    stream.result().also {
                        val terminal = currentCoroutineContext()[AssistantCompletionCapture]
                        if (stream.reason == AssistantCompletionReason.OUTPUT_LIMIT && terminal == null)
                            throw IOException("The provider stopped before finishing. Retry or shorten the request.")
                        terminal?.record(stream.reason)
                    }
                } catch (failure: IOException) {
                    // A Stop disconnect can surface as socket I/O failure.
                    // Preserve actual owner cancellation before reporting an API error.
                    recheck()
                    throw failure
                } finally { cancel.cancel(); http.disconnect() }
                } finally { request.body.close() }
            }
        } } } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("The provider took too long. Your chat is kept; try again.", timeout)
        }
    }
}

internal data class OnlineApiRequest(val url: String, val bytes: ByteArray)
internal data class OnlineProviderRequest(val url: String, val body: JsonUtf8RequestBody) {
    /** Compatibility for protocol inspection; production writes and releases the segmented body. */
    val bytes: ByteArray get() = body.snapshotBytes()
}
internal object OnlineProviderProtocol {
    fun request(record: ProviderRecord, history: List<LumoMessage>, system: String): OnlineProviderRequest {
        require(history.isNotEmpty() && history.size <= 80 && history.last().role == "user") { "This conversation is too long or incomplete. Start a new chat." }
        require(history.all { it.role in setOf("user", "assistant") }) { "The conversation contains an unsupported role." }
        val images = history.flatMap { it.attachments }.flatMap { it.images }
        if (!record.vision && images.isNotEmpty()) throw IOException("This connection is configured for text only. Choose a vision-capable provider to send photos.")
        if (images.size > 12 || images.sumOf { it.jpeg.length.toLong() } > 20 * 1024 * 1024) throw IOException("This conversation contains too many photos for this connection. Start a new chat.")
        if (system.length.toLong() + history.sumOf { chatMessageText(it).length.toLong() } > 512 * 1024) throw IOException("This conversation is too long for this connection. Start a new chat.")
        val endpoint = ProviderRegistry.endpoint(record.kind, record.endpoint)
        val payload: JSONObject
        val url: String
        when (record.kind) {
            ProviderKind.OPENAI -> {
                url = "$endpoint/responses"
                payload = JSONObject().put("model", record.effectiveModel).put("instructions", system).put("store", false).put("stream", true)
                    .put("input", JSONArray().apply { history.forEach { message ->
                        val content = JSONArray().put(JSONObject().put("type", if (message.role == "assistant") "output_text" else "input_text").put("text", chatMessageText(message)))
                        message.attachments.flatMap { it.images }.forEach { image -> content.put(JSONObject().put("type", "input_image").put("image_url", "data:image/jpeg;base64,${PhotoUploadPrivacy.outgoingJpeg(image)}")) }
                        put(JSONObject().put("role", message.role).put("content", content))
                    } })
            }
            ProviderKind.GEMINI -> {
                val model = record.effectiveModel.removePrefix("models/")
                require(model.matches(Regex("[A-Za-z0-9._-]+"))) { "Enter a Gemini model ID, not a website URL." }
                url = "$endpoint/models/${URLEncoder.encode(model, "UTF-8")}:streamGenerateContent?alt=sse"
                payload = JSONObject().put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                    .put("contents", JSONArray().apply { history.forEach { message ->
                        val parts = JSONArray().put(JSONObject().put("text", chatMessageText(message)))
                        message.attachments.flatMap { it.images }.forEach { image -> parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", PhotoUploadPrivacy.outgoingJpeg(image)))) }
                        put(JSONObject().put("role", if (message.role == "assistant") "model" else "user").put("parts", parts))
                    } })
            }
            ProviderKind.CLAUDE -> {
                url = "$endpoint/messages"
                payload = JSONObject().put("model", record.effectiveModel).put("system", system).put("max_tokens", 4096).put("stream", true)
                    .put("messages", JSONArray().apply { history.forEach { message ->
                        val parts = JSONArray().put(JSONObject().put("type", "text").put("text", chatMessageText(message)))
                        message.attachments.flatMap { it.images }.forEach { image -> parts.put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", PhotoUploadPrivacy.outgoingJpeg(image)))) }
                        put(JSONObject().put("role", message.role).put("content", parts))
                    } })
            }
            ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO -> {
                url = "$endpoint/chat/completions"
                payload = LumoProtocol.payload(history, systemPrompt = system, visualSearchPrompt = false)
                    .put("model", record.effectiveModel).also { it.remove("tools") }
            }
            else -> throw IOException("This connection does not use a public API adapter.")
        }
        val body = try { JsonUtf8RequestBody.encode(payload, 24 * 1024 * 1024) }
        catch (_: JsonUtf8RequestBody.BodyLimitException) {
            throw IOException("This request is too large. Start a new chat with fewer attachments.")
        }
        return OnlineProviderRequest(url, body)
    }
}

internal class OnlineProviderStream(private val kind: ProviderKind) {
    private val output = ReplyTextAccumulator()
    val text: String get() = output.snapshot()
    var done = false; private set
    var reason = AssistantCompletionReason.UNKNOWN; private set
    private var terminalSeen = false
    private fun terminal(value: AssistantCompletionReason) {
        reason = if (terminalSeen && value != reason) AssistantCompletionReason.UNKNOWN else value
        terminalSeen = true
    }
    fun accept(data: String) {
        if (data == "[DONE]") { if (kind in setOf(ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO)) done = true; return }
        val json = JSONObject(data)
        if (json.has("error") || json.optString("type") == "error") throw IOException("The provider could not finish this reply. Check its API access or usage limits.")
        when (kind) {
            ProviderKind.OPENAI -> when (json.optString("type")) {
                "response.output_text.delta", "response.refusal.delta" -> output.append(json.optString("delta"))
                "response.completed" -> { terminal(AssistantCompletionReason.COMPLETED); done = true }
                "response.incomplete" -> {
                    if (json.optJSONObject("response")?.optJSONObject("incomplete_details")?.optString("reason") != "max_output_tokens")
                        throw IOException("The provider's answer did not finish. Retry or shorten the request.")
                    terminal(AssistantCompletionReason.OUTPUT_LIMIT); done = true
                }
                "response.failed" -> throw IOException("The provider's answer did not finish. Retry or shorten the request.")
            }
            ProviderKind.CLAUDE -> when (json.optString("type")) {
                "content_block_start" -> json.optJSONObject("content_block")?.takeIf { it.optString("type") == "text" }?.let { output.append(it.optString("text")) }
                "content_block_delta" -> json.optJSONObject("delta")?.takeIf { it.optString("type") == "text_delta" }?.let { output.append(it.optString("text")) }
                "message_delta" -> json.optJSONObject("delta")?.takeUnless { it.isNull("stop_reason") }?.optString("stop_reason")?.let {
                    when (it) {
                        "end_turn", "stop_sequence" -> terminal(AssistantCompletionReason.COMPLETED)
                        "max_tokens" -> terminal(AssistantCompletionReason.OUTPUT_LIMIT)
                        "" -> Unit
                        else -> throw IOException("The provider stopped before finishing. Retry or shorten the request.")
                    }
                }
                "message_stop" -> done = true
            }
            ProviderKind.GEMINI -> {
                if (json.optJSONObject("promptFeedback")?.has("blockReason") == true) throw IOException("The provider could not answer this request.")
                val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
                val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
                if (parts != null) for (i in 0 until parts.length()) parts.getJSONObject(i).takeUnless { it.optBoolean("thought", false) }?.let { output.append(it.optString("text")) }
                candidate?.takeUnless { it.isNull("finishReason") }?.optString("finishReason")?.takeIf { it.isNotBlank() }?.let {
                    when (it) {
                        "STOP" -> { terminal(AssistantCompletionReason.COMPLETED); done = true }
                        "MAX_TOKENS" -> { terminal(AssistantCompletionReason.OUTPUT_LIMIT); done = true }
                        else -> throw IOException("The provider stopped before finishing. Retry or shorten the request.")
                    }
                }
            }
            ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO -> {
                val choice = json.optJSONArray("choices")?.optJSONObject(0)
                choice?.optJSONObject("delta")?.let { delta ->
                    if (kind == ProviderKind.LM_STUDIO &&
                        ((!delta.isNull("tool_calls") && delta.optJSONArray("tool_calls")?.length() != 0) || !delta.isNull("function_call")))
                        throw IOException("This server returned an unsupported API function call. Nothing was executed. Ask for a text reply or a Ripple-supported tool proposal.")
                    if (!delta.isNull("content")) output.append(delta.optString("content"))
                }
                choice?.optString("finish_reason")?.takeIf { it.isNotBlank() && it != "null" }?.let {
                    if (it !in setOf("stop", "length")) throw IOException("The provider stopped before finishing. Retry or shorten the request.")
                    terminal(AssistantCompletionReason.fromOpenAi(it))
                }
            }
            else -> throw IOException("Unsupported stream type.")
        }
        if (output.length > 256_000) throw IOException("The provider response was too long.")
    }
    fun result(): String {
        if (!done || output.isBlank()) throw IOException("The provider's answer did not finish. Your chat is kept; try again.")
        return text
    }
}
