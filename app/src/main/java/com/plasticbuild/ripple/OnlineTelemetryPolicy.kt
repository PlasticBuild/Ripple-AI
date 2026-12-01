package com.plasticbuild.ripple

import java.net.URI
import java.util.Locale

/** Bundled endpoint classification, not a general URL validator or a firewall. */
internal object OnlineTelemetryPolicy {
    enum class Rule { ANALYTICS_HOST, GOOGLE_GEN204 }
    private val analyticsHosts = setOf(
        "google-analytics.com", "analytics.google.com", "bat.bing.com", "clarity.ms",
        "hotjar.com", "hotjar.io", "fullstory.com", "mouseflow.com", "segment.io",
        "segment.com", "mixpanel.com", "amplitude.com", "scorecardresearch.com", "quantserve.com",
    )
    private val googleHosts = setOf("google.com", "www.google.com")

    // Method-independent: a telemetry endpoint's CORS OPTIONS request is blocked too.
    fun classify(url: String): Rule? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        if (analyticsHosts.any { host == it || host.endsWith(".$it") }) return Rule.ANALYTICS_HOST
        // Chromium's Lens gen204 controller identifies this as latency/interaction logging.
        // No general Google, gstatic, reCAPTCHA, Lens upload or API-host wildcard.
        if (scheme == "https" && host in googleHosts && uri.path == "/gen_204") return Rule.GOOGLE_GEN204
        return null
    }
    fun blocked(url: String, enabled: Boolean): Boolean = enabled && classify(url) != null
}
