package com.plasticbuild.ripple.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/** Observe after children; scrolling chips, attachment strips and selection keep priority. */
internal fun Modifier.openHistoryOnRightSwipe(enabled: Boolean, onOpen: () -> Unit): Modifier =
    if (!enabled) this else pointerInput(onOpen) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val gesture = HistorySwipe(viewConfiguration.touchSlop * 2f)
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed || event.changes.count { it.pressed } > 1) break
                val decision = gesture.move(change.position.x - down.position.x, change.position.y - down.position.y, change.isConsumed)
                if (decision == HistorySwipe.Result.ABORT) break
                if (decision == HistorySwipe.Result.OPEN) { change.consume(); onOpen(); break }
            }
        }
    }

internal class HistorySwipe(private val threshold: Float) {
    enum class Result { WAIT, OPEN, ABORT }
    private var result = Result.WAIT
    fun move(x: Float, y: Float, consumed: Boolean): Result {
        if (result != Result.WAIT) return result
        result = when {
            consumed || abs(y) > threshold || x < -threshold -> Result.ABORT
            x > threshold && x > abs(y) * 2 -> Result.OPEN
            else -> Result.WAIT
        }
        return result
    }
}
