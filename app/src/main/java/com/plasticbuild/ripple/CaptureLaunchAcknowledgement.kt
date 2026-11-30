package com.plasticbuild.ripple

import android.os.Handler

/** Android can silently reject startActivity; only the matching Activity claims this launch. */
internal class CaptureLaunchAcknowledgement(
    private val handler: Handler,
    private val timeoutMs: Long = 10_000L,
) {
    private var token: String? = null
    private var claimed = false
    private var timeout: Runnable? = null
    private var onClaimed: (() -> Unit)? = null
    internal val awaitingAcknowledgement get() = token != null && !claimed

    fun begin(id: String, acknowledged: () -> Unit, expired: () -> Unit) {
        cancel()
        token = id
        onClaimed = acknowledged
        timeout = Runnable {
            if (token == id && !claimed) {
                // Retire first: an expiry callback may synchronously start a new owner.
                cancel(id)
                expired()
            }
        }.also { handler.postDelayed(it, timeoutMs) }
    }

    fun acknowledge(id: String): Boolean {
        if (token != id) return false
        if (!claimed) {
            claimed = true
            timeout?.let(handler::removeCallbacks); timeout = null
            val callback = onClaimed
            onClaimed = null
            callback?.invoke()
        }
        return true // The same live capture may recreate its Activity.
    }

    fun owns(id: String): Boolean = token == id

    fun cancel(id: String? = null): Boolean {
        if (id != null && token != id) return false
        timeout?.let(handler::removeCallbacks); timeout = null
        token = null
        claimed = false
        onClaimed = null
        return true
    }

    companion object { internal const val EXTRA_TOKEN = "ripple_capture_launch_token" }
}
