package com.plasticbuild.ripple

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/** Reimports the original crop once if Google's import/session URL has disappeared. */
internal object GoogleImageRoute {
    private fun secure(raw: String?): URI? = try {
        raw?.takeIf { it.length in 1..8192 && it.none { c -> c.isWhitespace() || c.isISOControl() } }
            ?.let(::URI)?.takeIf { it.scheme == "https" && it.userInfo == null && it.port in setOf(-1, 443) && it.host != null }
    } catch (_: Exception) { null }
    private fun google(raw: String?): URI? = secure(raw)?.takeIf {
        it.host.lowercase(Locale.ROOT) in setOf("google.com", "www.google.com", "lens.google.com")
    }
    fun imageUrl(startUrl: String): String? {
        return try {
            val uri = google(startUrl) ?: return null
            val key = when {
                uri.host == "lens.google.com" && uri.path in setOf("/uploadbyurl", "/v3/upload") -> "url"
                uri.host in setOf("google.com", "www.google.com") && uri.path == "/searchbyimage" -> "image_url"
                else -> return null
            }
            val values = uri.rawQuery.orEmpty().split('&').map { it.split('=', limit = 2) }
                .filter { URLDecoder.decode(it[0], "UTF-8") == key }
            if (values.size != 1 || values[0].size != 2) return null
            URLDecoder.decode(values[0][1], "UTF-8").takeIf { it.length <= 2048 && secure(it) != null }
        } catch (_: Exception) { null }
    }
    fun isImageFailure(startUrl: String, failedUrl: String?, method: String, code: Int): Boolean {
        if (method != "GET" || code !in setOf(404, 410) || imageUrl(startUrl) == null) return false
        val failed = google(failedUrl) ?: return false
        return when (failed.host) {
            "lens.google.com" -> failed.path in setOf("/uploadbyurl", "/v3/upload") ||
                (failed.path in setOf("/search", "/v3/results") && hasImageSession(failed))
            else -> failed.path == "/searchbyimage" || (failed.path == "/search" && hasImageSession(failed))
        }
    }
    private fun hasImageSession(uri: URI): Boolean = try {
        // An image search can later become an ordinary typed search in the same
        // WebView. Only a result carrying an image-session marker may replay the crop.
        uri.rawQuery.orEmpty().split('&').map { it.split('=', limit = 2) }.any {
            it.size == 2 && URLDecoder.decode(it[0], "UTF-8") in setOf("vsrid", "vsint", "lns_vfs", "lns_mode") &&
                URLDecoder.decode(it[1], "UTF-8").isNotBlank()
        }
    } catch (_: Exception) { false }
    fun alternate(startUrl: String): String? {
        val image = imageUrl(startUrl) ?: return null
        val encoded = URLEncoder.encode(image, "UTF-8")
        return if (google(startUrl)?.path == "/v3/upload") "https://www.google.com/searchbyimage?image_url=$encoded"
            else "https://lens.google.com/v3/upload?url=$encoded"
    }
}

/** One automatic alternate per explicit source load/retry, never per redirect or page callback. */
internal class GoogleImageRecovery {
    private var attempted = false
    fun reset() { attempted = false }
    fun fallback(startUrl: String, failedUrl: String?, method: String, code: Int): String? {
        if (attempted || !GoogleImageRoute.isImageFailure(startUrl, failedUrl, method, code)) return null
        val alternate = GoogleImageRoute.alternate(startUrl) ?: return null
        attempted = true
        return alternate
    }
}
