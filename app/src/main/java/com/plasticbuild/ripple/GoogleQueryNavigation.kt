package com.plasticbuild.ripple

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/** Only an explicit ordinary GET text submission can replace a query owner.
 * Challenges, image sessions, redirects and opaque POST/JS flows are not replayed. */
internal object GoogleQueryNavigation {
    private val imageKeys = setOf("vsrid", "vsint", "lns_vfs", "lns_mode", "gsessionid", "image_url", "imgurl")
    private fun textQuery(raw: String?): String? {
        if (raw == null || raw.length > 65_536 || raw.any(Char::isISOControl)) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", true) || uri.userInfo != null || uri.port !in setOf(-1, 443) ||
            uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') !in setOf("google.com", "www.google.com") || uri.path != "/search") return null
        val pairs = runCatching { uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.map {
            val pair = it.split('=', limit = 2)
            URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
        } }.getOrNull() ?: return null
        if (pairs.any { it.first in imageKeys || it.first == "udm" && it.second == "26" }) return null
        return pairs.filter { it.first == "q" }.singleOrNull()?.second
            ?.takeIf { it.isNotBlank() && it.length <= 16_000 && it.none(Char::isISOControl) }
    }
    fun newTextQuery(current: String?, target: String, mainFrame: Boolean, method: String, gesture: Boolean, redirect: Boolean): String? {
        if (!mainFrame || method != "GET" || !gesture || redirect) return null
        val previous = textQuery(current) ?: return null
        val next = textQuery(target) ?: return null
        // Carry only the explicit query into the fresh profile, not old ei/ved or
        // other opaque provider session parameters from the previous document.
        return if (previous != next) "https://www.google.com/search?q=" + URLEncoder.encode(next, "UTF-8") else null
    }
}
