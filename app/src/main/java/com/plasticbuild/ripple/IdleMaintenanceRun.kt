package com.plasticbuild.ripple

import kotlinx.coroutines.*
import java.io.Closeable

/**
 * One periodic JobService invocation at a time. Start, stop and completion all
 * serialize on the main thread. Android owns completion after onStopJob, but a
 * worker that yields itself to a foreground request still needs an acknowledgement.
 */
internal class IdleMaintenanceRun(
    worker: CoroutineDispatcher = Dispatchers.IO,
    private val main: CoroutineDispatcher = Dispatchers.Main
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private var active: Job? = null

    fun start(work: suspend () -> Unit, finished: (Boolean) -> Unit) {
        stop()
        val next = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext().job
            var retry = false
            try { work() }
            catch (_: Exception) { retry = true }
            withContext(NonCancellable + main) {
                if (active !== owner) return@withContext
                active = null
                finished(retry)
            }
        }
        active = next
        next.start()
    }

    fun stop() {
        val previous = active
        active = null
        previous?.cancel()
    }

    override fun close() {
        stop()
        scope.cancel()
    }
}
