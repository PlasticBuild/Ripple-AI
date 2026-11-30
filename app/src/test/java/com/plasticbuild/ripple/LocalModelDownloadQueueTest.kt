package com.plasticbuild.ripple

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class LocalModelDownloadQueueTest {
    private class Pack(val id: String, var ready: Boolean = false) {
        var bytes = if (ready) 100L else 0L
        var calls = 0
        var fail = false
        fun target(before: suspend () -> Unit = {}) = LocalModelDownloadTarget(id, 100L, { ready }, { bytes }) { progress ->
            calls++; before(); bytes = 50; progress(LocalModelPhase.DOWNLOADING, bytes)
            if (fail) throw IOException("Synthetic transfer failed")
            bytes = 100; progress(LocalModelPhase.VERIFYING, bytes); ready = true
        }
    }
    private val initial = LocalModelDownloadPlan(LocalModelDownloadPhase.DOWNLOADING, total = 3, totalBytes = 300)

    @Test fun skipsInstalledAndDownloadsMissingPacksInOrderWithoutOverlap() = runBlocking {
        val fast = Pack("fast", true); val balanced = Pack("balanced"); val quality = Pack("quality")
        val order = mutableListOf<String>(); var running = 0; var maximum = 0
        val targets = listOf(fast, balanced, quality).map { pack -> pack.target {
            running++; maximum = maxOf(maximum, running); order += pack.id; yield(); running--
        } }
        val controller = LocalModelDownloadController()
        controller.start(this, initial) { LocalModelDownloadRunner.run(targets, it) }.join()
        assertEquals(listOf("balanced", "quality"), order)
        assertEquals(1, maximum); assertEquals(0, fast.calls)
        assertEquals(LocalModelDownloadPhase.COMPLETE, controller.state.value.phase)
        assertEquals(3, controller.state.value.completed)
        assertEquals(300L, controller.state.value.downloadedBytes)
    }

    @Test fun failureStopsQueueAndResumeKeepsVerifiedEarlierPacks() = runBlocking {
        val fast = Pack("fast"); val balanced = Pack("balanced").apply { fail = true }; val quality = Pack("quality")
        val targets = listOf(fast, balanced, quality).map { it.target() }
        val controller = LocalModelDownloadController()
        controller.start(this, initial) { LocalModelDownloadRunner.run(targets, it) }.join()
        assertEquals(LocalModelDownloadPhase.ERROR, controller.state.value.phase)
        assertEquals("balanced", controller.state.value.currentProfileId)
        assertEquals(1, controller.state.value.completed)
        assertEquals(0, quality.calls)
        balanced.fail = false
        controller.start(this, initial) { LocalModelDownloadRunner.run(targets, it) }.join()
        assertEquals(1, fast.calls); assertEquals(2, balanced.calls); assertEquals(1, quality.calls)
        assertEquals(LocalModelDownloadPhase.COMPLETE, controller.state.value.phase)
    }

    @Test fun repeatedStartReturnsSameOwnerRatherThanStartingAnotherQueue() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val controller = LocalModelDownloadController(); var starts = 0
        val first = controller.start(this, initial) { update ->
            starts++; entered.complete(Unit); release.await(); update(initial.copy(phase = LocalModelDownloadPhase.COMPLETE))
        }
        entered.await()
        val second = controller.start(this, initial) { starts++ }
        assertSame(first, second); assertEquals(1, starts)
        release.complete(Unit); first.join()
    }

    @Test fun pauseRejectsLateCallbacksAndOldCancellationCannotOverwriteRestart() = runBlocking {
        val controller = LocalModelDownloadController()
        val entered = CompletableDeferred<Unit>(); val never = CompletableDeferred<Unit>()
        lateinit var stale: (LocalModelDownloadPlan) -> Unit
        val first = controller.start(this, initial) { update -> stale = update; entered.complete(Unit); never.await() }
        entered.await(); controller.pause()
        stale(initial.copy(phase = LocalModelDownloadPhase.VERIFYING, currentProfileId = "stale"))
        assertEquals(LocalModelDownloadPhase.PAUSED, controller.state.value.phase)
        val nextEntered = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        val next = controller.start(this, initial.copy(currentProfileId = "balanced")) { update ->
            nextEntered.complete(Unit); finish.await(); update(initial.copy(phase = LocalModelDownloadPhase.COMPLETE))
        }
        nextEntered.await(); first.join()
        stale(initial.copy(phase = LocalModelDownloadPhase.ERROR, currentProfileId = "stale"))
        assertEquals("balanced", controller.state.value.currentProfileId)
        finish.complete(Unit); next.join()
        assertEquals(LocalModelDownloadPhase.COMPLETE, controller.state.value.phase)
    }

    @Test fun pauseBetweenPacksCannotStartTheNextDownload() = runBlocking {
        val packs = listOf(Pack("fast"), Pack("balanced"), Pack("quality"))
        val controller = LocalModelDownloadController()
        controller.start(this, initial) { update -> LocalModelDownloadRunner.run(packs.map { it.target() }) { value ->
            update(value)
            if (value.completed == 1) controller.pause()
        } }.join()
        assertTrue(packs[0].ready)
        assertEquals(0, packs[1].calls); assertEquals(0, packs[2].calls)
        assertEquals(LocalModelDownloadPhase.PAUSED, controller.state.value.phase)
    }

    @Test fun waitingForAnExistingTaskDoesNotBeginParallelInstall() = runBlocking {
        val existing = CompletableDeferred<Unit>(); val controller = LocalModelDownloadController()
        val pack = Pack("fast")
        val queued = controller.start(this, initial) {
            existing.await(); LocalModelDownloadRunner.run(listOf(pack.target()), it)
        }
        yield(); assertEquals(0, pack.calls)
        controller.pause(); existing.complete(Unit); queued.join()
        assertEquals(0, pack.calls)
        assertEquals(LocalModelDownloadPhase.PAUSED, controller.state.value.phase)
    }

    @Test fun alreadyCompletePlanNeverInvokesAnInstaller() = runBlocking {
        val packs = listOf(Pack("fast", true), Pack("balanced", true), Pack("quality", true))
        var result = initial
        LocalModelDownloadRunner.run(packs.map { it.target() }) { result = it }
        assertEquals(LocalModelDownloadPhase.COMPLETE, result.phase)
        assertEquals(3, result.completed); assertEquals(1f, result.progress, 0f)
        assertTrue(packs.all { it.calls == 0 })
    }

    @Test fun unverifiedInstallationCannotAdvanceToNextPack() = runBlocking {
        val next = Pack("balanced")
        val bad = LocalModelDownloadTarget("fast", 100, { false }, { 100 }) { }
        val controller = LocalModelDownloadController()
        controller.start(this, initial) { LocalModelDownloadRunner.run(listOf(bad, next.target()), it) }.join()
        assertEquals(LocalModelDownloadPhase.ERROR, controller.state.value.phase)
        assertEquals(0, next.calls)
        assertTrue(controller.state.value.message.orEmpty().contains("verified"))
    }

    @Test fun deletingAPackInvalidatesCompletedPresentationAndOldCallbacks() = runBlocking {
        val controller = LocalModelDownloadController()
        lateinit var oldUpdate: (LocalModelDownloadPlan) -> Unit
        controller.start(this, initial) { update ->
            oldUpdate = update
            update(initial.copy(phase = LocalModelDownloadPhase.COMPLETE, completed = 3, downloadedBytes = 300))
        }.join()
        assertEquals(LocalModelDownloadPhase.COMPLETE, controller.state.value.phase)
        controller.reset()
        oldUpdate(initial.copy(phase = LocalModelDownloadPhase.COMPLETE, completed = 3))
        assertEquals(LocalModelDownloadPlan(), controller.state.value)
    }
}
