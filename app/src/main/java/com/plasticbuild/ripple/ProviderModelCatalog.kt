package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal data class ProviderModelChoice(val id: String, val title: String)

/** Exact IDs from the chosen provider's authenticated API; never a guessed product/model name. */
internal object ProviderModelCatalog {
    suspend fun fetch(context: Context, kind: ProviderKind, key: String, suppliedEndpoint: String = "",
        open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }): List<ProviderModelChoice> {
        require(kind !in setOf(ProviderKind.LOCAL, ProviderKind.LUMO, ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE))
        require(key.length in 8..8192 && key.none(Char::isISOControl)) { "Enter a valid API key first." }
        UserOwnedServerConnectivity.requireReachableNetwork(context, kind, "Model list")
        val endpoint = ProviderRegistry.endpoint(kind, suppliedEndpoint)
        val path = when (kind) {
            ProviderKind.GROK -> "/language-models"
            ProviderKind.GEMINI -> "/models?pageSize=1000"
            ProviderKind.CLAUDE -> "/models?limit=100"
            else -> "/models"
        }
        return withTimeout(20_000) { withContext(Dispatchers.IO) { coroutineScope {
            val http = OnlineRequestGuard.connect(URL(endpoint + path), open)
            val cancel = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { http.disconnect() } }
            try {
                ensureActive()
                http.requestMethod = "GET"; http.doOutput = false
                http.connectTimeout = 10_000; http.readTimeout = 10_000; http.useCaches = false; http.instanceFollowRedirects = false
                when (kind) {
                    ProviderKind.GEMINI -> http.setRequestProperty("x-goog-api-key", key)
                    ProviderKind.CLAUDE -> { http.setRequestProperty("x-api-key", key); http.setRequestProperty("anthropic-version", "2023-06-01") }
                    else -> http.setRequestProperty("Authorization", "Bearer $key")
                }
                if (http.responseCode != 200) throw IOException(when (http.responseCode) {
                    401, 403 -> "This API key cannot list models. Check its permissions, or enter your provider's exact chat model ID."
                    404, 405 -> "This API does not expose a supported model list. Enter its exact chat model ID."
                    else -> "The model list is unavailable (${http.responseCode}). Your saved model is unchanged."
                })
                val body = http.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(4096)
                    while (true) {
                        ensureActive(); val count = input.read(buffer); if (count < 0) break
                        if (output.size() + count > 1024 * 1024) throw IOException("The provider model list was too large.")
                        output.write(buffer, 0, count)
                    }
                    output.toString("UTF-8")
                }
                ensureActive()
                parse(kind, body).ifEmpty { throw IOException("No chat models were listed for this API key. Enter an exact supported model ID if your provider requires one.") }
            } catch (failure: IOException) {
                // Closing a canceled model-list socket may throw before the next loop check.
                ensureActive()
                throw failure
            } finally { cancel.cancel(); http.disconnect() }
        } } }
    }

    internal fun parse(kind: ProviderKind, body: String): List<ProviderModelChoice> {
        val root = JSONObject(body)
        val rows = root.optJSONArray(if (kind in setOf(ProviderKind.GEMINI, ProviderKind.GROK)) "models" else "data") ?: return emptyList()
        return (0 until minOf(rows.length(), 1000)).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val id = row.optString(if (kind == ProviderKind.GEMINI) "name" else "id").let {
                if (kind == ProviderKind.LM_STUDIO) it else it.removePrefix("models/")
            }
            if (id.length !in 1..160 || id != id.trim() || id.any(Char::isISOControl)) return@mapNotNull null
            if (kind == ProviderKind.GEMINI) {
                val methods = row.optJSONArray("supportedGenerationMethods") ?: return@mapNotNull null
                if ((0 until methods.length()).none { methods.optString(it) == "generateContent" }) return@mapNotNull null
                if (!id.matches(Regex("[A-Za-z0-9._-]+"))) return@mapNotNull null
            }
            if (kind == ProviderKind.OPENAI && (!Regex("^(?:gpt-|chatgpt-|o[0-9](?:-|$)|ft:(?:gpt-|o[0-9]))").containsMatchIn(id) ||
                    Regex("(?:image|audio|realtime|transcri|tts|search-preview)", RegexOption.IGNORE_CASE).containsMatchIn(id))) return@mapNotNull null
            val label = row.optString(if (kind == ProviderKind.CLAUDE) "display_name" else "displayName")
                .filterNot(Char::isISOControl).trim().take(120).ifBlank { id }
            ProviderModelChoice(id, label)
        }.distinctBy { it.id }.sortedBy { it.id }.take(200)
    }
}
