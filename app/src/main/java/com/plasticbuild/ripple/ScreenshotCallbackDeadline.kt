package com.plasticbuild.ripple

import android.os.Handler

/** Releases a capture request if Android never delivers its screenshot callback. */
internal class ScreenshotCallbackDeadline(private val handler: Handler, private val timeoutMs: Long = 3_000L) {
    private var pending: Runnable? = null
    private var request: Long? = null

    fun start(id: Long, expired: () -> Unit) {
        cancel()
        request = id
        val callback = Runnable {
            if (request == id) {
                pending = null
                request = null
                expired()
            }
        }
        pending = callback
        handler.postDelayed(callback, timeoutMs)
    }

    fun complete(id: Long) { if (request == id) cancel() }

    fun cancel() {
        pending?.let(handler::removeCallbacks)
        pending = null
        request = null
    }
}
