package com.plasticbuild.ripple

import android.os.Handler
import android.os.SystemClock

internal enum class CaptureTriggerStatus { WAITING_FOR_SERVICE, STARTED, BUSY, UNAVAILABLE }
internal enum class CaptureTriggerOutcome { OPENED, FAILED, BUSY, UNAVAILABLE }

/** One foreground tile invocation. Readiness may arrive after the shade has closed. */
internal class CaptureTriggerRequest(
    private val handler: Handler,
    private val foreground: () -> Boolean,
    private val attempt: (Any, (CaptureTriggerOutcome) -> Unit) -> CaptureTriggerStatus,
    private val cancelCapture: (Any) -> Unit,
    private val completed: (CaptureTriggerOutcome) -> Unit,
) : java.io.Closeable {
    private val owner = Any()
    private var startedAt: Long? = null
    private var scheduled: Runnable? = null
    private var finished = false
    private var submitted = false

    fun start() {
        if (finished || startedAt != null) return
        startedAt = SystemClock.uptimeMillis()
        schedule(SHADE_SETTLE_MS)
    }

    private fun schedule(delay: Long) {
        scheduled = Runnable { scheduled = null; checkReadiness() }.also { handler.postDelayed(it, delay) }
    }

    private fun checkReadiness() {
        if (finished || submitted) return
        val elapsed = SystemClock.uptimeMillis() - requireNotNull(startedAt)
        if (elapsed >= READINESS_TIMEOUT_MS) { finish(CaptureTriggerOutcome.UNAVAILABLE); return }
        val status = if (foreground()) attempt(owner, ::finish) else CaptureTriggerStatus.WAITING_FOR_SERVICE
        if (finished) return // A callback is allowed to complete synchronously.
        when (status) {
            CaptureTriggerStatus.STARTED -> submitted = true
            CaptureTriggerStatus.BUSY -> finish(CaptureTriggerOutcome.BUSY)
            CaptureTriggerStatus.UNAVAILABLE -> finish(CaptureTriggerOutcome.UNAVAILABLE)
            CaptureTriggerStatus.WAITING_FOR_SERVICE -> schedule(minOf(RETRY_MS, READINESS_TIMEOUT_MS - elapsed))
        }
    }

    private fun finish(outcome: CaptureTriggerOutcome) {
        if (finished) return
        finished = true
        scheduled?.let(handler::removeCallbacks); scheduled = null
        completed(outcome)
    }

    override fun close() {
        if (finished) return
        finished = true
        scheduled?.let(handler::removeCallbacks); scheduled = null
        cancelCapture(owner)
    }

    companion object {
        internal const val SHADE_SETTLE_MS = 500L
        internal const val READINESS_TIMEOUT_MS = 5_000L
        internal const val RETRY_MS = 100L
    }
}
