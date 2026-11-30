package com.plasticbuild.ripple

import android.accessibilityservice.AccessibilityService
import android.os.Handler

/** Do not inject a tap: vendor input routing can send it to the app underneath.
 * Kept for old diagnostic fixtures only. Production captures while its original
 * activation window retains the held touch and uses a nonfocusable visual preview
 * in the mandatory nav band; it never calls this legacy handoff.
 */
internal class ActivationHoldHandoff(@Suppress("UNUSED_PARAMETER") service: AccessibilityService,
    @Suppress("UNUSED_PARAMETER") handler: Handler) {
    fun finishHeldTouch(completed: (Boolean) -> Unit) = completed(false)
    fun close() = Unit
}
