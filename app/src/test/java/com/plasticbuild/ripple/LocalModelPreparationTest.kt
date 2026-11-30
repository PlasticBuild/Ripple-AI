package com.plasticbuild.ripple

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class LocalModelPreparationTest {
    private fun LocalModelPreparation.start(profile: String, load: suspend () -> Long) =
        start(profile, { LocalAiPreparationAdmission { it() } }, load)

    @Test fun automaticFusionAndMissingPacksNeverAdmitSelectionLoading() {
        for (automatic in listOf(false, true)) for (fusion in listOf(false, true)) for (installed in listOf(false, true))
            assertEquals(!automatic && !fusion && installed, LocalModelPreparation.eligible(automatic, fusion, installed))
    }

    @Test fun stopBeforeDispatchPreventsLoadAndReadyPublication() = runBlocking {
        val queue = java.util.ArrayDeque<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queue.add(block) }
        }
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val preparation = LocalModelPreparation(scope)
        var loads = 0
        val job = preparation.start("balanced") { loads++; 1L }
        preparation.interrupt(clearReady = true)
        while (queue.isNotEmpty()) queue.removeFirst().run()
        job.join()
        assertEquals(0, loads)
        assertEquals(LocalModelPreparationPhase.IDLE, preparation.state.value.phase)
        scope.cancel()
    }

    @Test fun foregroundCancellationJoinsNativeBeforeTheNextOwnerUsesItsMutex() = runBlocking {
        val preparation = LocalModelPreparation(this)
        val native = Mutex()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val first = preparation.start("balanced") {
            native.withLock {
                entered.complete(Unit)
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { release.await(); events += "joined" } }
            }
            1L
        }
        entered.await()
        preparation.interrupt()
        val answer = launch { native.withLock { events += "answer" } }
        yield()
        assertTrue(events.isEmpty())
        release.complete(Unit)
        joinAll(first, answer)
        assertEquals(listOf("joined", "answer"), events)
        assertEquals(LocalModelPreparationPhase.IDLE, preparation.state.value.phase)
    }

    @Test fun aLateCanceledLoadCannotOverwriteTheNewSelectionOrItsReadyOwner() = runBlocking {
        val preparation = LocalModelPreparation(this)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = preparation.start("balanced") {
            withContext(NonCancellable) { entered.complete(Unit); release.await() }
            1L
        }
        entered.await()
        val second = preparation.start("qwen35_text") { 2L }
        second.join(); release.complete(Unit); first.join()
        assertEquals("qwen35_text", preparation.state.value.profileId)
        assertEquals(LocalModelPreparationPhase.READY, preparation.state.value.phase)
        preparation.retired(1L)
        assertEquals(2L, preparation.state.value.request)
        preparation.retired(2L)
        assertEquals(LocalModelPreparationPhase.IDLE, preparation.state.value.phase)
    }

    @Test fun loadErrorsExposeOnlyAFixedMessageAndNoReadyState() = runBlocking {
        val preparation = LocalModelPreparation(this)
        preparation.start("balanced") { error("private path /example") }.join()
        assertEquals(LocalModelPreparationPhase.ERROR, preparation.state.value.phase)
        assertFalse(preparation.state.value.label!!.contains("/example"))
        assertNull(preparation.state.value.request)
        preparation.interrupt(clearReady = true)
        assertEquals(LocalModelPreparationPhase.IDLE, preparation.state.value.phase)
    }
}
