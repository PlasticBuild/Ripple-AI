package com.plasticbuild.ripple

import android.view.GestureDetector
import android.view.MotionEvent
import com.plasticbuild.ripple.data.ActionType
import com.plasticbuild.ripple.data.GestureType
import java.util.ArrayDeque

/** Only an assigned multi-tap action needs Android's double-tap confirmation delay. */
internal class ActivationSingleTap(
    gestures: Map<GestureType, ActionType>,
    private val forward: (MotionEvent) -> Unit
) {
    private val configuredMultiTap = listOf(GestureType.DOUBLE_TAP, GestureType.TRIPLE_TAP)
        .any { (gestures[it] ?: ActionType.NONE) != ActionType.NONE }
    private var nativeNavigation = false
    private val forwardedDownTimes = ArrayDeque<Long>()

    fun down(nativeNavigation: Boolean, detector: GestureDetector, listener: GestureDetector.OnDoubleTapListener) {
        this.nativeNavigation = nativeNavigation
        // ActivationCaptureGate owns the configurable hold deadline. Android's
        // shorter built-in long press must not swallow an earlier release.
        detector.setIsLongpressEnabled(false)
        // A physical navigation button keeps its ordinary short-tap behavior.
        // Multi-tap assignments still work on the rest of the activation area.
        detector.setOnDoubleTapListener(listener.takeIf { configuredMultiTap && !nativeNavigation })
    }

    fun up(event: MotionEvent): Boolean {
        if (!configuredMultiTap || nativeNavigation) send(event)
        return true
    }

    fun confirmed(event: MotionEvent): Boolean {
        send(event)
        return true
    }

    private fun send(event: MotionEvent) {
        // Deduplicate by touch-stream identity, so a newer DOWN cannot reset
        // the identity of a callback already forwarded for an earlier stream.
        if (event.downTime in forwardedDownTimes) return
        forwardedDownTimes.addLast(event.downTime)
        while (forwardedDownTimes.size > 4) forwardedDownTimes.removeFirst()
        forward(event)
    }
}
