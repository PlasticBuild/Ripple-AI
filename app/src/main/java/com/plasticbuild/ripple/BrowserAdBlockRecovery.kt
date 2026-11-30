package com.plasticbuild.ripple

import android.webkit.WebViewClient

/** A failed page may retry once after actual blocking; this does not establish causation. */
internal class BrowserAdBlockRecovery {
    data class Retry internal constructor(val generation: Long, val url: String)
    private var generation = 0L
    private var url: String? = null
    private var blocked = 0
    private var retried = false
    private var bypass = false

    @Synchronized fun begin(target: String?) {
        generation++; url = target; blocked = 0; retried = false; bypass = false
    }
    @Synchronized fun observe(target: String?) { if (target != url) begin(target) }
    @Synchronized fun shouldBlock(): Boolean = !bypass
    @Synchronized fun resourceBlocked() { if (!bypass && url != null) blocked++ }
    @Synchronized fun failed(target: String, errorCode: Int, enabled: Boolean = true): Retry? {
        if (!enabled || target != url || blocked == 0 || retried || errorCode !in eligibleErrors) return null
        return Retry(generation, target)
    }
    @Synchronized fun claim(retry: Retry): Boolean {
        if (retry.generation != generation || retry.url != url || retried || blocked == 0) return false
        retried = true; bypass = true
        return true
    }
    companion object {
        const val NOTICE = "Page failed after resources were blocked. Retrying once without page ad blocking."
        private val eligibleErrors = setOf(WebViewClient.ERROR_HOST_LOOKUP, WebViewClient.ERROR_CONNECT,
            WebViewClient.ERROR_TIMEOUT, WebViewClient.ERROR_IO)
    }
}
