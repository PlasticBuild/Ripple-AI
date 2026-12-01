package com.plasticbuild.ripple

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex

/** Explicit developer maintenance only. No preference, timer, chat ticket or retained UI result. */
internal object ManualIdleModelRelease {
    enum class Outcome { DISABLED, RETIRED, NO_CHANGE_OR_BUSY_OR_UNCONFIRMED, FAILED }

    /** Available RAM is a whole-device observation, never attributable bytes freed. */
    data class Observation(
        val outcome: Outcome,
        val beforeAvailableBytes: Long? = null,
        val afterAvailableBytes: Long? = null,
        val elapsedMs: Long = 0
    )

    private val controller = Controller()

    suspend fun run(context: Context, enabled: () -> Boolean): Observation {
        val app = context.applicationContext
        return controller.run(enabled,
            readAvailable = { LocalAiRamPreparation.availableBytes(app) },
            retire = { LocalVisionRuntime.releaseIdleWorkerForAdmission() },
            nowMillis = SystemClock::elapsedRealtime)
    }

    /** One process-wide operation in production; the injected boundary remains the real joined hook. */
    internal class Controller {
        private val operation = Mutex()

        suspend fun run(
            enabled: () -> Boolean,
            readAvailable: () -> Long?,
            retire: suspend () -> Boolean,
            nowMillis: () -> Long
        ): Observation {
            currentCoroutineContext().ensureActive()
            if (!enabled()) return Observation(Outcome.DISABLED)
            if (!operation.tryLock()) return Observation(Outcome.NO_CHANGE_OR_BUSY_OR_UNCONFIRMED)
            try {
                currentCoroutineContext().ensureActive()
                if (!enabled()) return Observation(Outcome.DISABLED)
                val started = nowMillis()
                fun elapsed() = (nowMillis() - started).coerceAtLeast(0)
                fun observed(): Long? = try {
                    readAvailable()?.takeIf { it > 0 }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { null }

                val before = observed()
                currentCoroutineContext().ensureActive()
                val retired = try {
                    // The runtime hook refuses active work and joins an idle retirement before returning.
                    retire()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    return Observation(Outcome.FAILED, before, elapsedMs = elapsed())
                }
                currentCoroutineContext().ensureActive()
                if (!retired) return Observation(Outcome.NO_CHANGE_OR_BUSY_OR_UNCONFIRMED,
                    before, elapsedMs = elapsed())
                val after = observed()
                currentCoroutineContext().ensureActive()
                return Observation(Outcome.RETIRED, before, after, elapsed())
            } finally {
                // Cancellation cannot release this gate while the real joined hook is still unwinding.
                operation.unlock()
            }
        }
    }
}
