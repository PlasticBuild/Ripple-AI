package com.plasticbuild.ripple

/** A resumed transparent Activity is not evidence that SystemUI has released its window. */
internal class TileCaptureWindowHandoff(private val now: () -> Long) {
    private var focusedAt: Long? = null

    fun onFocus(hasFocus: Boolean) {
        if (!hasFocus) reset() else if (focusedAt == null) focusedAt = now()
    }

    fun ready(hasFocus: Boolean): Boolean {
        // Read the real decor focus again at dispatch; callbacks alone may be stale.
        if (!hasFocus) { reset(); return false }
        val time = now()
        val began = focusedAt ?: run { focusedAt = time; return false }
        return time - began >= CaptureTriggerRequest.SHADE_SETTLE_MS
    }

    fun reset() { focusedAt = null }
}
