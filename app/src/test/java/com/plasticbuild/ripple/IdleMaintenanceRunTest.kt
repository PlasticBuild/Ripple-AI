package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.CoroutineContext

class IdleMaintenanceRunTest {
    private class Queue : CoroutineDispatcher() {
        private val pending = java.util.ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
        fun drain() { while (pending.isNotEmpty()) pending.removeFirst().run() }
    }

    @Test fun systemStopDoesNotFinishAnAlreadyStoppedOrReplacedRun() {
        val main = Queue()
        val callbacks = mutableListOf<String>()
        IdleMaintenanceRun(Dispatchers.Unconfined, main).use { run ->
            var released = false
            run.start({ try { awaitCancellation() } finally { released = true } }) { callbacks += "old" }
            run.stop()
            assertTrue(released)
            run.start({}) { callbacks += "new $it" }
            main.drain()
            assertEquals(listOf("new false"), callbacks)
        }
    }

    @Test fun replacementAndDestructionInvalidateCompletionsAlreadyInTheQueue() {
        val main = Queue()
        val callbacks = mutableListOf<String>()
        val run = IdleMaintenanceRun(Dispatchers.Unconfined, main)
        run.start({}) { callbacks += "first" }
        run.start({ throw java.io.IOException() }) { callbacks += "second $it" }
        main.drain()
        assertEquals(listOf("second true"), callbacks)
        run.start({}) { callbacks += "destroyed" }
        run.close()
        main.drain()
        assertEquals(listOf("second true"), callbacks)
    }

    @Test fun foregroundYieldStillAcknowledgesExactlyOnce() {
        val main = Queue()
        val callbacks = mutableListOf<Boolean>()
        IdleMaintenanceRun(Dispatchers.Unconfined, main).use { run ->
            run.start({
                currentCoroutineContext().job.cancel()
                currentCoroutineContext().ensureActive()
            }) { callbacks += it }
            main.drain()
            run.stop()
            main.drain()
            assertEquals(listOf(true), callbacks)
        }
    }

    @Test fun stopBeforeWorkerStartsDoesNoWorkAndSendsNoCompletion() {
        val worker = Queue()
        val main = Queue()
        var calls = 0
        IdleMaintenanceRun(worker, main).use { run ->
            run.start({ calls++ }) { calls++ }
            run.stop()
            worker.drain()
            main.drain()
            assertEquals(0, calls)
        }
    }
}
