package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LocalAiForegroundExitTest {
    private suspend fun capture(gate: LocalAiRequestGate, cancel: () -> Unit): CancellationException = coroutineScope {
        val failure = CompletableDeferred<CancellationException>()
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            try { gate.operation(explicitUser = true) { gate.operation { awaitCancellation() } } }
            catch (cancelled: CancellationException) { failure.complete(cancelled); throw cancelled }
        }
        cancel(); owner.join(); failure.await()
    }

    @Test fun foregroundExitHasTypedReasonAcrossNestedOwnership() = runBlocking {
        val gate = LocalAiRequestGate()
        val reason = capture(gate, gate::leaveForeground)
        assertTrue(LocalAiForegroundExit.canOfferRetry(reason))
        val wrapper = CancellationException("Coroutine wrapper").apply { initCause(reason) }
        assertTrue(LocalAiForegroundExit.canOfferRetry(wrapper))
    }

    @Test fun ordinaryCancellationCannotImpersonateForegroundExitByMessage() {
        assertFalse(LocalAiForegroundExit.canOfferRetry(CancellationException("Local AI paused while the app is not in use")))
        assertFalse(LocalAiForegroundExit.canOfferRetry(CancellationException("Assistant help settings changed")))
    }

    @Test fun stopAndMemoryPressureAreNotBackgroundPauses() = runBlocking {
        val gate = LocalAiRequestGate()
        assertFalse(LocalAiForegroundExit.canOfferRetry(capture(gate, gate::stop)))
        assertFalse(LocalAiForegroundExit.canOfferRetry(capture(gate, gate::cancelForMemoryPressure)))
    }

    @Test fun laterStopRevokesPendingPauseEvenAfterAnotherExplicitRequest() = runBlocking {
        val gate = LocalAiRequestGate()
        val reason = capture(gate, gate::leaveForeground)
        gate.stop()
        assertFalse(LocalAiForegroundExit.canOfferRetry(reason))
        gate.operation(explicitUser = true) { }
        assertFalse(LocalAiForegroundExit.canOfferRetry(reason))
    }

    @Test fun laterMemoryPressureRevokesPendingPause() = runBlocking {
        val gate = LocalAiRequestGate()
        val reason = capture(gate, gate::leaveForeground)
        val signal = requireNotNull(LocalAiForegroundExit.currentReason(reason)).revisions
        val before = signal.value
        gate.cancelForMemoryPressure()
        assertFalse(LocalAiForegroundExit.canOfferRetry(reason))
        assertTrue("Settled UI has an observable revocation without another callback", signal.value > before)
    }

    @Test fun duplicateLifecycleExitDoesNotErasePauseReasonOrCancelIdleMaintenance() = runBlocking {
        val gate = LocalAiRequestGate()
        val maintenance = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(automatic = true) { awaitCancellation() } }
        try {
            val reason = capture(gate, gate::leaveForeground)
            gate.leaveForeground()
            assertTrue(LocalAiForegroundExit.canOfferRetry(reason))
            assertTrue(maintenance.isActive)
        } finally { maintenance.cancelAndJoin() }
    }
}
