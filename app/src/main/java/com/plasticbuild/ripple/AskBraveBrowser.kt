package com.plasticbuild.ripple

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/** Public website navigation only. No API, account credentials or answer scraping. */
internal object AskBraveBrowser {
    const val NAME = "Brave AI"
    const val LEGACY_NAME = "Ask Brave"
    const val LANDING_URL = "https://search.brave.com/ask"

    /** q is public website navigation; the actual web UI owns submission and research. */
    @JvmStatic fun textUrl(text: String): String = LANDING_URL + "?q=" + URLEncoder.encode(text, "UTF-8")

    /** A selected crop belongs only to the observed Ask page, never a linked result or redirect. */
    fun uploadPage(pageUrl: String?): Boolean = try {
        val uri = URI(pageUrl ?: "")
        uri.scheme == "https" && uri.host?.lowercase(Locale.ROOT) == "search.brave.com" &&
            uri.rawUserInfo == null && uri.port in setOf(-1, 443) && uri.rawPath in setOf("/ask", "/ask/")
    } catch (_: Exception) { false }
}
