package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LocalAiExperimentGateTest {
    @Test fun reservationBlocksThirdUserAutomaticHelperAndQueuedPreparationUntilRetired() = runBlocking {
        val gate = LocalAiRequestGate()
        val queued = gate.reserveExplicitPreparation()
        val held = CompletableDeferred<LocalAiExperimentAdmission>()
        val finish = CompletableDeferred<Unit>()
        val owner = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(explicitUser = true) {
            val admission = requireNotNull(gate.reserveExperiment()); held.complete(admission)
            gate.continueOperation { admission.ensureCurrent() }
            finish.await(); admission.confirmRetired()
        } }
        held.await()
        for (automatic in listOf(false, true))
            assertTrue(runCatching { gate.operation(explicitUser = !automatic, automatic = automatic) { fail("Third owner entered") } }
                .exceptionOrNull() is CancellationException)
        assertTrue(runCatching { queued.run { fail("Queued selection entered") } }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { gate.reserveExplicitPreparation().run { fail("New preparation entered") } }.exceptionOrNull() is CancellationException)
        finish.complete(Unit); owner.join()
        assertEquals(7, gate.operation(explicitUser = true) { 7 })
    }

    @Test fun foreignQueuedOwnerRefusesUpgradeBeforeEitherExperimentalEndpointExists() = runBlocking {
        val gate = LocalAiRequestGate()
        val foreign = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(automatic = true) { awaitCancellation() } }
        gate.operation(explicitUser = true) { assertNull(gate.reserveExperiment()) }
        foreign.cancelAndJoin()
        gate.operation(explicitUser = true) { requireNotNull(gate.reserveExperiment()).confirmRetired() }
    }

    @Test fun homeRevokesExperimentEvenWithAnActiveBackgroundPermit() = runBlocking {
        val gate = LocalAiRequestGate()
        val held = CompletableDeferred<LocalAiExperimentAdmission>()
        val owner = launch(BackgroundResponsePermit { true }, start = CoroutineStart.UNDISPATCHED) {
            gate.operation(explicitUser = true) { held.complete(requireNotNull(gate.reserveExperiment())); awaitCancellation() }
        }
        val admission = held.await(); gate.leaveForeground(); owner.join()
        assertTrue(owner.isCancelled)
        assertTrue(runCatching { admission.ensureCurrent() }.exceptionOrNull() is LocalAiForegroundExit)
        admission.confirmRetired()
    }

    @Test fun unknownRetirementBlocksEvenNewExplicitSendUntilExactCleanupConfirms() = runBlocking {
        val gate = LocalAiRequestGate()
        lateinit var admission: LocalAiExperimentAdmission
        gate.operation(explicitUser = true) { admission = requireNotNull(gate.reserveExperiment()) }
        gate.stop()
        assertTrue(runCatching { gate.operation(explicitUser = true) { fail("Stop cleared uncertain pair") } }
            .exceptionOrNull() is CancellationException)
        admission.confirmRetired()
        assertEquals("new", gate.operation(explicitUser = true) { "new" })
    }

    @Test fun memoryRevocationInvalidatesTheReservedTicketAndDefaultSequentialPathStillWorks() = runBlocking {
        val gate = LocalAiRequestGate()
        lateinit var admission: LocalAiExperimentAdmission
        gate.operation(explicitUser = true) { admission = requireNotNull(gate.reserveExperiment()) }
        gate.cancelForMemoryPressure()
        assertTrue(runCatching { admission.ensureCurrent() }.exceptionOrNull() is CancellationException)
        admission.confirmRetired()
        assertEquals(3, gate.operation(explicitUser = true) { gate.continueOperation { 3 } })
    }
}
