package com.plasticbuild.ripple

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Uses the detector's existing queue, never the independent chat/vision compute gate. */
internal class DetectorInputQueue(private val mutex: Mutex) {
    /** Allocate only after admission; queued cancellation owns no decoded photo. */
    suspend fun <Input, Output> run(create: () -> Input, release: (Input) -> Unit,
        work: (Input) -> Output): Output = mutex.withLock {
        currentCoroutineContext().ensureActive()
        runInterruptible(Dispatchers.IO) {
            interrupted()
            val input = create()
            try {
                interrupted()
                work(input).also { interrupted() }
            } finally { release(input) }
        }
    }.also { currentCoroutineContext().ensureActive() }

    private fun interrupted() { if (Thread.currentThread().isInterrupted) throw InterruptedException() }
}
