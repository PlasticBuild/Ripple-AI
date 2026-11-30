package com.plasticbuild.ripple

import android.os.SystemClock
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Shared bounded SSE transport. Cancellation disconnects even while a socket read is blocked. */
internal object LumoTransport {
    suspend fun request(payload: JSONObject, crypto: LumoCrypto.RequestCrypto? = null, update: (String) -> Unit = {}): String = withContext(Dispatchers.IO) {
        coroutineScope {
            val owner = currentCoroutineContext()
            fun recheck() { owner.ensureActive(); owner[AssistantRecoveryTransportCheck]?.check() }
            recheck()
            // Transient policy waves (HTTP 403 blocked_by_policy) have been observed to
            // clear within seconds; retry exactly once with a freshly encoded body.
            var attempt = 0
            while (true) {
                attempt += 1
                val http = OnlineRequestGuard.connect(URL(LumoProtocol.ENDPOINT)) { it.openConnection() as HttpURLConnection }
                val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { http.disconnect() }
                }
                try {
                    recheck()
                    http.requestMethod = "POST"; http.doOutput = true; http.useCaches = false; http.instanceFollowRedirects = false
                    http.connectTimeout = 20000; http.readTimeout = 45000
                    http.setRequestProperty("Content-Type", "application/json")
                    http.setRequestProperty("Accept", "text/event-stream")
                    // Match the official web client; bot-like agents are scored harder.
                    http.setRequestProperty("x-pm-appversion", "web-lumo@2.0.4.4")
                    http.setRequestProperty("x-pm-locale", "en_US")
                    http.setRequestProperty("Origin", "https://lumo.proton.me")
                    http.setRequestProperty("Referer", "https://lumo.proton.me/")
                    http.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                    JsonUtf8RequestBody.encode(payload).use { body ->
                        http.setFixedLengthStreamingMode(body.size())
                        recheck()
                        http.run { OnlineRequestGuard.requireAllowed(url.toExternalForm()); outputStream }.use {
                            body.writeToAndRelease(it)
                        }
                    }
                    if (http.responseCode != 200) {
                        // Bounded server error detail for diagnosing remote policy changes; never user content.
                        val detail = runCatching {
                            (http.errorStream ?: http.inputStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(160) }
                        }.getOrNull()
                        if (!detail.isNullOrBlank()) android.util.Log.w("RippleLumo", "HTTP " + http.responseCode + " body: " + detail)
                        if (http.responseCode == 403 && attempt == 1 && detail?.contains("policy") == true) {
                            android.util.Log.w("RippleLumo", "policy rejection; retrying once after 1500 ms")
                            delay(1500)
                            continue
                        }
                        throw IOException(when (http.responseCode) {
                            429 -> "Lumo's guest limit was reached."
                            401, 403 -> "Lumo guest access is unavailable."
                            413 -> "Lumo could not accept this screen size."
                            else -> "Lumo returned an error (" + http.responseCode + ")."
                        })
                    }
                    val output = ReplyTextAccumulator()
                    val deadline = SystemClock.elapsedRealtime() + 120000L
                    var lastUpdate = 0L
                    var done = false
                    val terminal = LumoCompletionObservation()
                    http.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        while (true) {
                            recheck()
                            if (SystemClock.elapsedRealtime() > deadline) throw IOException("Lumo took too long.")
                            val line = readLine(reader) ?: break
                            recheck()
                            if (!line.startsWith("data:")) continue
                            val data = line.substring(5).trim()
                            if (data == "[DONE]") { done = true; break }
                            val packet = JSONObject(data)
                            try { LumoProtocol.token(packet, crypto)?.let(output::append) }
                            catch (decrypt: Exception) {
                                if (decrypt is IOException) throw decrypt
                                throw IOException("Lumo's encrypted reply could not be read.")
                            }
                            terminal.accept(packet)
                            if (output.length > 256000) throw IOException("Lumo response was too long.")
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastUpdate >= 80) { update(output.snapshot()); lastUpdate = now }
                        }
                    }
                    recheck()
                    if (output.isEmpty() || !done) throw IOException("Lumo's answer did not finish.")
                    owner[AssistantCompletionCapture]?.record(terminal.result())
                    return@coroutineScope output.snapshot()
                } finally {
                    cancellation.cancel()
                    http.disconnect()
                }
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }
    private fun readLine(reader: BufferedReader): String? {
        val line = StringBuilder()
        while (true) {
            val value = reader.read()
            if (value == -1) return line.takeIf { it.isNotEmpty() }?.toString()
            if (value == 10) return line.toString().removeSuffix("\r")
            if (line.length >= 1024 * 1024) throw IOException("Lumo response was too large.")
            line.append(value.toChar())
        }
    }
}

/** Only explicit, consistent provider metadata can justify automatic continuation. */
internal class LumoCompletionObservation {
    private var observed: AssistantCompletionReason? = null

    fun accept(packet: JSONObject) {
        val choice = packet.optJSONArray("choices")?.optJSONObject(0) ?: return
        if (choice.isNull("finish_reason")) return
        val reason = AssistantCompletionReason.fromOpenAi(choice.optString("finish_reason"))
        observed = if (observed == null || observed == reason) reason else AssistantCompletionReason.UNKNOWN
    }

    fun result(): AssistantCompletionReason = observed ?: AssistantCompletionReason.UNKNOWN
}
