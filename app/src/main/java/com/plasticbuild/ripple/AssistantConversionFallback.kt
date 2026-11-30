package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.merge
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** An optional, fresh per-file upload. Local conversion never calls this without visible consent. */
internal object AssistantConversionFallback {
    const val ORIGIN = "https://usa.vertd.vert.sh"
    /** Immutable, closed settings are shared by the grant and the network request. */
    data class Settings(val audioBitrate: Int? = null, val sampleRate: Int? = null, val channels: Int? = null,
                        val fps: Int? = null, val resolution: String? = null, val metadata: Boolean = false) {
        fun json(): JSONObject = JSONObject().put("vertdSpeed", 3).put("videoCodec", "auto")
            .put("audioCodec", "auto").put("metadata", metadata).apply {
                audioBitrate?.let { put("audioBitrate", it.toString()) }
                sampleRate?.let { put("sampleRate", it.toString()) }
                channels?.let { put("audioChannels", it.toString()) }
                fps?.let { put("fps", it.toString()) }
                resolution?.let { put("resolution", it) }
            }
    }
    data class Consent(val token: String = UUID.randomUUID().toString(), val name: String, val bytes: Int,
                       val sha256: String, val target: String, val server: String = ORIGIN,
                       val settings: Settings = Settings())
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).writeTimeout(25, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    internal data class Upload(val id: String, val token: String)

    internal fun eligible(catalog: JSONObject, from: String, target: String): Boolean {
        val formats = catalog.optJSONObject("engines")?.optJSONArray("videoFallback") ?: return false
        fun contains(value: String, permission: String) = (0 until formats.length()).any {
            formats.getJSONObject(it).let { item -> item.optString("extension") == value && item.optBoolean(permission) }
        }
        return catalog.optInt("schema") == 1 && contains(from, "read") && contains(target, "write")
    }

    /** Unsupported options decline fallback instead of silently changing the requested operation. */
    internal fun settings(params: JSONObject): Settings? {
        if (!params.has("options")) return Settings()
        val options = params.optJSONObject("options") ?: return null
        val allowed = setOf("bitrate", "sampleRate", "channels", "fps", "resolution", "metadata")
        if (options.keys().asSequence().any { it !in allowed }) return null
        fun integer(key: String, minimum: Int, maximum: Int): Int? {
            if (!options.has(key)) return null
            val raw = options.opt(key) as? Number ?: throw IllegalArgumentException()
            val value = raw.toInt()
            require(value in minimum..maximum && raw.toDouble() == value.toDouble())
            return value
        }
        return try {
            val resolution = if (options.has("resolution")) {
                val value = options.opt("resolution") as? String ?: return null
                val match = Regex("([1-9][0-9]{0,3})x([1-9][0-9]{0,3})").matchEntire(value) ?: return null
                require(match.groupValues[1].toLong() * match.groupValues[2].toLong() <= 16_777_216L)
                value
            } else null
            val metadata = if (options.has("metadata")) options.opt("metadata") as? Boolean ?: return null else false
            Settings(integer("bitrate", 8, 2048), integer("sampleRate", 8000, 192000),
                integer("channels", 1, 2), integer("fps", 1, 120), resolution, metadata)
        } catch (_: IllegalArgumentException) { null }
    }

    /** Null means this local failure has no supported online fallback; it never uploads speculatively. */
    suspend fun execute(context: Context, plan: AssistantPdfPlan, sources: List<LumoAttachment>,
                        approve: suspend (Consent) -> Boolean, report: (String) -> Unit): List<LumoAttachment>? {
        val step = plan.steps.singleOrNull()?.takeIf { it.tool == "convert-file" } ?: return null
        if (ChatRoutingSettings.localOnly(context) || !ConversionFallbackSettings.enabled(context)) return null
        val settings = settings(step.params) ?: return null
        val source = sources.singleOrNull() ?: return null
        val original = source.document ?: return null
        val target = step.params.optString("target").lowercase(Locale.ROOT)
        val from = source.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val catalog = context.assets.open(OfflinePdfAssets.ROOT + "conversion/catalog.json").bufferedReader().use { JSONObject(it.readText()) }
        if (!eligible(catalog, from, target) || ChatRoutingSettings.localOnly(context) || !ConversionFallbackSettings.enabled(context)) return null
        val bytes = original.bytes
        try {
            require(bytes.size in 1..LumoAttachments.MAX_FILE_BYTES)
            val consent = Consent(name = OfflinePdfBridge.filename(source.name), bytes = bytes.size, sha256 = hash(bytes), target = target, settings = settings)
            if (!approve(consent)) throw IOException("Kept this file on your device. Nothing was uploaded for conversion.")
            currentCoroutineContext().ensureActive()
            if (ChatRoutingSettings.localOnly(context) || !ConversionFallbackSettings.enabled(context) || !validGrant(consent, source.name, bytes, target, settings))
                throw IOException("The conversion permission expired or Local only is on. Nothing was uploaded.")
            return withTimeout(150_000) {
                val processing = currentCoroutineContext()[Job]!!
                val policyWatch = launch(start = CoroutineStart.UNDISPATCHED) {
                    merge(ChatRoutingSettings.revision, ConversionFallbackSettings.revision).collect {
                        if (ChatRoutingSettings.localOnly(context) || !ConversionFallbackSettings.enabled(context))
                            processing.cancel(BackgroundResponseExit("Online conversion was disabled; processing stopped"))
                    }
                }
                try {
                report("Converting this approved file online…")
                val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("file", consent.name, bytes.toRequestBody(original.mime.toMediaType())).build()
                val receipt = JSONObject(String(http(Request.Builder().url("$ORIGIN/api/upload").post(body).build(), 16_384), Charsets.UTF_8))
                val upload = parseUpload(receipt)
                var socket: WebSocket? = null
                var completed = false
                try {
                    awaitConversion(upload, target, settings) { socket = it }
                    val output = http(Request.Builder().url("$ORIGIN/api/download/${upload.id}/${upload.token}").build(), LumoAttachments.MAX_FILE_BYTES)
                    if (output.isEmpty()) throw IOException("The conversion server returned an empty result.")
                    try {
                        currentCoroutineContext().ensureActive()
                        if (ChatRoutingSettings.localOnly(context) || !ConversionFallbackSettings.enabled(context)) throw IOException("Online conversion was disabled. The remote result was discarded.")
                        val name = OfflinePdfBridge.filename(consent.name.substringBeforeLast('.', consent.name) + ".$target")
                        val mime = LumoDocument.mimeForImport("application/octet-stream", name)
                            ?: throw IOException("The remote result type is unavailable.")
                        val result = LumoAttachment(name, document = LumoDocument.fromBytes(output, mime))
                        completed = true
                        // Requests daemon cleanup; it is not a promise of remote erasure.
                        withTimeoutOrNull(3_000) {
                            try { http(Request.Builder().url("$ORIGIN/api/confirm/${upload.id}/${upload.token}").build(), 16_384) }
                            catch (_: IOException) { /* Remote cleanup is best effort. */ }
                        }
                        listOf(result)
                    } finally { output.fill(0) }
                } finally {
                    if (!completed) socket?.send(cancelMessage(upload))
                    socket?.close(1000, "")
                }
                } finally { policyWatch.cancel() }
            }
        } catch (canceled: CancellationException) { throw canceled }
        catch (failure: IOException) {
            // Keep our fixed user-facing explanations; never expose remote URLs or job credentials.
            if (failure.message?.startsWith("Kept this file") == true || failure.message?.startsWith("The conversion permission") == true) throw failure
            throw IOException("Online conversion could not finish. Your original file is unchanged.")
        } catch (_: Exception) { throw IOException("Online conversion could not finish. Your original file is unchanged.") }
        finally { bytes.fill(0) }
    }

    internal fun validGrant(grant: Consent, name: String, bytes: ByteArray, target: String, settings: Settings = Settings()): Boolean =
        grant.server == ORIGIN && grant.name == OfflinePdfBridge.filename(name) && grant.bytes == bytes.size &&
            grant.sha256 == hash(bytes) && grant.target == target && grant.settings == settings &&
            Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}").matches(grant.token)

    internal fun parseUpload(record: JSONObject): Upload {
        val value = record.optJSONObject("data")
        val id = value?.optString("id").orEmpty()
        val token = value?.optString("auth").orEmpty()
        if (record.optString("type") != "success" || !Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}").matches(id) || !Regex("[a-f0-9]{128}").matches(token))
            throw IOException("Invalid conversion upload receipt")
        return Upload(id, token)
    }
    private fun cancelMessage(upload: Upload) = JSONObject().put("type", "cancelJob")
        .put("data", JSONObject().put("jobId", upload.id).put("token", upload.token)).toString()
    private suspend fun awaitConversion(upload: Upload, target: String, settings: Settings, opened: (WebSocket) -> Unit) = suspendCancellableCoroutine<Unit> { waiting ->
        val socket = client.newWebSocket(Request.Builder().url("wss://usa.vertd.vert.sh/api/ws").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!waiting.isActive) { webSocket.send(cancelMessage(upload)); webSocket.close(1000, ""); return }
                webSocket.send(JSONObject().put("type", "startJob").put("data", JSONObject().put("jobId", upload.id)
                    .put("token", upload.token).put("to", target).put("settings", settings.json())).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!waiting.isActive) return
                try {
                    if (text.length > 16_384) throw IOException()
                    val message = JSONObject(text)
                    when (message.optString("type")) {
                        "jobFinished" -> {
                            if (message.optJSONObject("data")?.optString("jobId") != upload.id) throw IOException()
                            waiting.resume(Unit)
                        }
                        "error", "jobCancelled" -> waiting.resumeWithException(IOException("The conversion server could not finish"))
                    }
                } catch (_: Exception) { if (waiting.isActive) waiting.resumeWithException(IOException("Invalid conversion response")) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                response?.close()
                if (waiting.isActive) waiting.resumeWithException(IOException("The conversion server connection failed"))
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (waiting.isActive) waiting.resumeWithException(IOException("The conversion server closed before finishing"))
            }
        })
        opened(socket)
        waiting.invokeOnCancellation { socket.send(cancelMessage(upload)); socket.close(1000, "") }
    }
    private suspend fun http(request: Request, maximum: Int): ByteArray = withContext(Dispatchers.IO) {
        coroutineScope {
            val call = client.newCall(request)
            val cancel = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
            try {
                currentCoroutineContext().ensureActive()
                call.execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Conversion server request failed")
                    val body = response.body ?: throw IOException("Missing conversion response")
                    if (body.contentLength() > maximum) throw IOException("Conversion response exceeds file limit")
                    body.byteStream().use { input ->
                        val output = ByteArrayOutputStream(); val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer); if (count < 0) break
                            if (output.size() + count > maximum) throw IOException("Conversion response exceeds file limit")
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                }
            } finally { cancel.cancel(); call.cancel() }
        }
    }
    private fun hash(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it.toInt() and 255) }
}
