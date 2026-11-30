package com.plasticbuild.ripple

import android.webkit.WebViewClient

/** Explain a main-document failure without leaking a search or replacing a CAPTCHA. */
internal object BrowserFailure {
    fun httpMessage(code: Int): String = when (code) {
        404, 410 -> "The search page is no longer available. Retry to reopen it."
        429 -> "This site is receiving too many requests. Try again in a moment."
        in 500..599 -> "This site is temporarily unavailable (HTTP $code). Please retry."
        else -> "This page could not be loaded (HTTP $code). Please retry."
    }
    fun message(code: Int): String = when (code) {
        WebViewClient.ERROR_HOST_LOOKUP -> "This site's address couldn't be found. Check your connection or DNS settings, then retry."
        WebViewClient.ERROR_TIMEOUT -> "This site took too long to respond. Please retry."
        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "This site's secure connection couldn't be verified."
        WebViewClient.ERROR_REDIRECT_LOOP -> "This site kept redirecting. Try reloading or opening it in your default browser."
        WebViewClient.ERROR_TOO_MANY_REQUESTS -> "This site is receiving too many requests. Try again in a moment."
        else -> "This page couldn't connect. Retry or open it in your default browser."
    }
}
