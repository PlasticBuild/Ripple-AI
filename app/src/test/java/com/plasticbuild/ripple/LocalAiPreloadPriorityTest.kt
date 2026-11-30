package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LocalAiPreloadPriorityTest {
    @Test fun explicitWorkCancelsPreparationAndDoesNotWaitForIt() = runBlocking {
        val priority = LocalAiPreloadPriority()
        var passiveEnded = false
        val passive = launch(start = CoroutineStart.UNDISPATCHED) {
            try { priority.preload("crop-1") { awaitCancellation() } }
            finally { passiveEnded = true }
        }
        assertEquals("reply", priority.foreground { "reply" })
        passive.join()
        assertTrue(passive.isCancelled)
        assertTrue(passiveEnded)
    }

    @Test fun preparationNeverQueuesBehindAnExistingForegroundOperation() = runBlocking {
        val priority = LocalAiPreloadPriority()
        val foreground = launch(start = CoroutineStart.UNDISPATCHED) { priority.foreground { awaitCancellation() } }
        var ran = false
        val passive = launch { priority.preload("crop") { ran = true } }
        passive.join()
        assertTrue(passive.isCancelled)
        assertFalse(ran)
        foreground.cancelAndJoin()
        assertEquals(4, priority.preload("next") { 4 })
    }

    @Test fun promotionKeepsTheOriginalRequestAndPreventsASecondPassiveLoad() = runBlocking {
        val priority = LocalAiPreloadPriority()
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        val prepared = launch(start = CoroutineStart.UNDISPATCHED) {
            priority.preload("crop") { calls++; finish.await() }
        }
        priority.promote("crop")
        priority.foreground { }
        assertTrue(prepared.isActive)
        val duplicate = launch { priority.preload("other") { fail("Another preload must not start") } }
        duplicate.join()
        assertTrue(duplicate.isCancelled)
        finish.complete(Unit); prepared.join()
        assertEquals(1, calls)
        assertEquals("next", priority.preload("next") { "next" })
    }

    @Test fun WrongCropCannotPromotePendingWork() = runBlocking {
        val priority = LocalAiPreloadPriority()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { priority.preload("old") { awaitCancellation() } }
        priority.promote("new")
        priority.foreground { }
        first.join()
        assertTrue(first.isCancelled)
    }

    @Test fun nestedCallsKeepThePassiveTicketAndCannotClearStop() = runBlocking {
        val priority = LocalAiPreloadPriority()
        val runtime = LocalAiRequestGate()
        val resume = CompletableDeferred<Unit>()
        var rejected = false
        val task = launch(start = CoroutineStart.UNDISPATCHED) {
            priority.preload("crop") { runtime.operation {
                withContext(NonCancellable) {
                    resume.await()
                    try { priority.foreground { runtime.operation(explicitUser = true) { fail("Stopped preload restarted") } } }
                    catch (_: CancellationException) { rejected = true }
                }
            } }
        }
        runtime.stop(); resume.complete(Unit); task.join()
        assertTrue(rejected)
        assertTrue(runCatching { runtime.operation { "must stay stopped" } }.exceptionOrNull() is CancellationException)
    }

    @Test fun leavingTheCaptureCancelsItsPreparationAndReleasesPriorityOwner() = runBlocking {
        val priority = LocalAiPreloadPriority()
        val runtime = LocalAiRequestGate()
        val task = launch(start = CoroutineStart.UNDISPATCHED) {
            priority.preload("crop") { runtime.operation { awaitCancellation() } }
        }
        runtime.leaveForeground(); task.join()
        assertTrue(task.isCancelled)
        assertEquals("fresh", priority.preload("new") { runtime.operation { "fresh" } })
    }
}
