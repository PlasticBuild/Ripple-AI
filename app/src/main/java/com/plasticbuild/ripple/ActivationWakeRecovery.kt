package com.plasticbuild.ripple

import android.os.Handler
import android.os.SystemClock

/** Short wake recovery only: an OEM can report keyguard/service readiness after USER_PRESENT. */
internal class ActivationWakeRecovery(
    private val handler: Handler,
    private val ready: () -> Boolean,
    private val restore: () -> Boolean,
) {
    private var generation = 0L
    private var scheduled: Runnable? = null
    internal val hasPendingRetry get() = scheduled != null

    fun request() {
        cancel()
        attempt(generation, SystemClock.uptimeMillis(), 0)
    }

    fun cancel() {
        generation++
        scheduled?.let(handler::removeCallbacks)
        scheduled = null
    }

    private fun attempt(owner: Long, startedAt: Long, next: Int) {
        if (owner != generation) return
        scheduled = null
        if (ready() && restore()) return
        if (owner != generation || next >= RETRY_AT_MS.size) return
        val task = Runnable { attempt(owner, startedAt, next + 1) }
        scheduled = task
        handler.postDelayed(task, (startedAt + RETRY_AT_MS[next] - SystemClock.uptimeMillis()).coerceAtLeast(0))
    }

    private companion object {
        val RETRY_AT_MS = listOf(120L, 400L, 900L, 1_800L, 3_000L)
    }
}
