package com.plasticbuild.ripple

import java.io.IOException
import java.net.URL

/** No full URL, query, body, key or cookie is included in a blocking error. */
internal object OnlineRequestGuard {
    const val BLOCKED_MESSAGE = "This endpoint was blocked by known telemetry protection."
    fun requireAllowed(url: String) {
        if (OnlineTelemetryPolicy.blocked(url, OnlinePrivacySettings.enabled())) throw IOException(BLOCKED_MESSAGE)
    }
    fun <T> connect(url: URL, connector: (URL) -> T): T {
        requireAllowed(url.toExternalForm())
        return connector(url)
    }
}
