package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LocalAiRequestGateTest {
    @Test fun activeBackgroundLeaseSurvivesHomeButStopStillRevokesIt() = runBlocking {
        val gate = LocalAiRequestGate()
        val continued = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val owner = launch(BackgroundResponsePermit { true }, start = CoroutineStart.UNDISPATCHED) {
            gate.operation(explicitUser = true) {
                resume.await()
                gate.continueOperation { continued.complete(Unit) }
                awaitCancellation()
            }
        }
        gate.leaveForeground()
        assertTrue(owner.isActive)
        resume.complete(Unit)
        withTimeout(1_000) { continued.await() }
        gate.stop(); owner.join()
        assertTrue(owner.isCancelled)
    }

    @Test fun expiredLeaseCannotStartDelayedHelperAfterHome() = runBlocking {
        val gate = LocalAiRequestGate()
        var active = true
        var rejected = false
        val resume = CompletableDeferred<Unit>()
        val owner = launch(BackgroundResponsePermit { active }, start = CoroutineStart.UNDISPATCHED) {
            gate.operation(explicitUser = true) {
                resume.await()
                try { gate.continueOperation { fail("Expired background lease started a helper") } }
                catch (_: LocalAiForegroundExit) { rejected = true }
            }
        }
        gate.leaveForeground(); active = false; resume.complete(Unit); owner.join()
        assertTrue(rejected)
    }

    @Test fun memoryPressureRevokesEvenAnActiveBackgroundLease() = runBlocking {
        val gate = LocalAiRequestGate()
        val owner = launch(BackgroundResponsePermit { true }, start = CoroutineStart.UNDISPATCHED) {
            gate.operation(explicitUser = true) { awaitCancellation() }
        }
        gate.cancelForMemoryPressure(); owner.join()
        assertTrue(owner.isCancelled)
    }
    @Test fun helperCannotStartWithoutAnOriginalUserOperation() = runBlocking {
        val gate = LocalAiRequestGate()
        assertTrue(runCatching { gate.continueOperation { "unexpected" } }.exceptionOrNull() is CancellationException)
        assertEquals("owned helper", gate.operation(explicitUser = true) { gate.continueOperation { "owned helper" } })
    }

    @Test fun delayedHelperCannotAcquireNewLifetimeAfterLeavingApp() = runBlocking {
        val gate = LocalAiRequestGate()
        val resume = CompletableDeferred<Unit>()
        var rejected = false
        val primary = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(explicitUser = true) {
            withContext(NonCancellable) {
                resume.await()
                try { gate.continueOperation { fail("A late helper started after Home") } }
                catch (_: CancellationException) { rejected = true }
            }
        } }
        gate.leaveForeground()
        gate.operation(explicitUser = true) { }
        resume.complete(Unit); primary.join()
        assertTrue(rejected)
    }
    @Test fun stopCancelsPreparationAndQueuedRequestsWithoutTouchingOnlineWork() = runBlocking {
        val gate = LocalAiRequestGate()
        var nativeCancelCalled = false
        val active = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(explicitUser = true) {
            suspendCancellableCoroutine<Unit> { it.invokeOnCancellation { nativeCancelCalled = true } }
        } }
        val preparing = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(explicitUser = true) { awaitCancellation() } }
        val queued = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation { awaitCancellation() } }
        val online = launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
        gate.stop()
        joinAll(active, preparing, queued)
        assertTrue(nativeCancelCalled)
        assertTrue(active.isCancelled && preparing.isCancelled && queued.isCancelled)
        assertTrue(online.isActive)
        online.cancelAndJoin()
    }

    @Test fun stopSuppressesAutomaticAndImplicitRequestsUntilExplicitUserAction() = runBlocking {
        val gate = LocalAiRequestGate()
        gate.stop()
        for (automatic in listOf(false, true)) {
            try { gate.operation(automatic = automatic) { fail("Stopped model cannot reload") } }
            catch (_: CancellationException) { }
        }
        assertEquals("new request", gate.operation(explicitUser = true) { "new request" })
        assertEquals("allowed maintenance", gate.operation(automatic = true) { "allowed maintenance" })
    }

    @Test fun staleTicketCannotResumeAfterANewerRequestClearsStop() = runBlocking {
        val gate = LocalAiRequestGate()
        val resume = CompletableDeferred<Unit>()
        var staleRejected = false
        val stale = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(explicitUser = true) {
            withContext(NonCancellable) {
                resume.await() // Represents slow preparation finishing after cancellation.
                try { gate.operation(explicitUser = true) { fail("Old request reloaded the model") } }
                catch (_: CancellationException) { staleRejected = true }
            }
        } }
        gate.stop()
        gate.operation(explicitUser = true) { }
        resume.complete(Unit)
        stale.join()
        assertTrue(staleRejected)
    }

    @Test fun appExitCancelsUserPreparationButKeepsTheOptedInIdleException() = runBlocking {
        val gate = LocalAiRequestGate()
        val user = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(explicitUser = true) { awaitCancellation() } }
        val maintenance = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(automatic = true) { awaitCancellation() } }
        gate.leaveForeground()
        user.join()
        assertTrue(user.isCancelled)
        assertTrue(maintenance.isActive)
        gate.stop()
        maintenance.join()
        assertTrue(maintenance.isCancelled)
    }

    @Test fun memoryPressureCancelsEveryOwnerButDoesNotRequireAReset() = runBlocking {
        val gate = LocalAiRequestGate()
        val user = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation { awaitCancellation() } }
        val maintenance = launch(start = CoroutineStart.UNDISPATCHED) { gate.operation(automatic = true) { awaitCancellation() } }
        gate.cancelForMemoryPressure()
        joinAll(user, maintenance)
        assertTrue(user.isCancelled && maintenance.isCancelled)
        assertEquals(7, gate.operation(explicitUser = true) { 7 })
    }

    @Test fun completedOperationsDoNotRemainOwnersAndNestedCallsKeepTheirTicket() = runBlocking {
        val gate = LocalAiRequestGate()
        assertEquals(42, gate.operation(explicitUser = true) { gate.operation { 42 } })
        gate.stop()
        assertTrue(currentCoroutineContext().isActive)
    }

    @Test fun queuedSelectionCannotClearANewerStopAndCannotReuseItsAdmission() = runBlocking {
        var paused = false
        val gate = LocalAiRequestGate { paused = it }
        gate.stop()
        val reserved = gate.reserveExplicitPreparation()
        assertFalse(paused)
        gate.stop()
        assertTrue(runCatching { reserved.run { fail("Queued preparation cleared a newer Stop") } }.exceptionOrNull() is CancellationException)
        assertTrue(paused)
        val fresh = gate.reserveExplicitPreparation()
        var calls = 0
        fresh.run { calls++ }
        assertEquals(1, calls)
        assertTrue(runCatching { fresh.run { calls++ } }.exceptionOrNull() is IllegalStateException)
        assertEquals(1, calls)
    }

    @Test fun queuedAndActiveSelectionRespectHomeAndMemoryRevocation() = runBlocking {
        for (memory in listOf(false, true)) {
            val gate = LocalAiRequestGate()
            val queued = gate.reserveExplicitPreparation()
            if (memory) gate.cancelForMemoryPressure() else gate.leaveForeground()
            assertTrue(runCatching { queued.run { fail("Revoked queued selection entered load") } }.exceptionOrNull() is CancellationException)
            val started = CompletableDeferred<Unit>()
            val active = gate.reserveExplicitPreparation()
            val job = launch(start = CoroutineStart.UNDISPATCHED) { active.run { started.complete(Unit); awaitCancellation() } }
            started.await()
            if (memory) gate.cancelForMemoryPressure() else gate.leaveForeground()
            job.join()
            assertTrue(job.isCancelled)
        }
    }

    @Test fun delayedFilePreparationCannotClearStopOrStealANewerExplicitRequest() = runBlocking {
        for (newRequest in listOf(false, true)) {
            var paused = false
            val gate = LocalAiRequestGate { paused = it }
            val stamp = gate.capturePreparationStamp()
            gate.stop()
            if (newRequest) gate.operation(explicitUser = true) { }
            val before = paused
            val result = runCatching { gate.reserveExplicitPreparation(stamp).run { fail("Stale conversion started LOAD") } }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertEquals(before, paused)
        }
    }

    @Test fun delayedFilePreparationStampIsOneUseAndNewSelectionOrHomeRevokesIt() = runBlocking {
        val gate = LocalAiRequestGate()
        val first = gate.capturePreparationStamp()
        val fresh = gate.capturePreparationStamp()
        assertTrue(runCatching { gate.reserveExplicitPreparation(first).run { fail() } }.exceptionOrNull() is CancellationException)
        var loads = 0
        gate.reserveExplicitPreparation(fresh).run { loads++ }
        assertTrue(runCatching { gate.reserveExplicitPreparation(fresh).run { fail() } }.exceptionOrNull() is CancellationException)
        assertEquals(1, loads)
        val departed = gate.capturePreparationStamp(); gate.leaveForeground()
        assertTrue(runCatching { gate.reserveExplicitPreparation(departed).run { fail() } }.exceptionOrNull() is CancellationException)
        val overtaken = gate.capturePreparationStamp(); gate.operation(explicitUser = true) { }
        assertTrue(runCatching { gate.reserveExplicitPreparation(overtaken).run { fail() } }.exceptionOrNull() is CancellationException)
    }

    @Test fun admissionReservedAfterConversionCannotStartAfterANewerExplicitRequest() = runBlocking {
        val gate = LocalAiRequestGate()
        val admission = gate.reserveExplicitPreparation(gate.capturePreparationStamp())
        gate.operation(explicitUser = true) { }
        assertTrue(runCatching { admission.run { fail("Late conversion admission started LOAD") } }.exceptionOrNull() is CancellationException)
    }
    @Test fun newerExplicitRequestCancelsAlreadyEnteredDelayedPreparationOwner() = runBlocking {
        val gate = LocalAiRequestGate()
        val admission = gate.reserveExplicitPreparation(gate.capturePreparationStamp())
        val entered = CompletableDeferred<Unit>()
        val loading = launch(start = CoroutineStart.UNDISPATCHED) { admission.run { entered.complete(Unit); awaitCancellation() } }
        entered.await()
        assertEquals(7, gate.operation(explicitUser = true) { 7 })
        loading.join(); assertTrue(loading.isCancelled)
    }

    @Test fun aNewSelectionCancelsAnAlreadyEnteredDelayedPreparation() = runBlocking {
        val gate = LocalAiRequestGate()
        val admitted = gate.reserveExplicitPreparation(gate.capturePreparationStamp())
        val entered = CompletableDeferred<Unit>()
        val prior = launch(start = CoroutineStart.UNDISPATCHED) { admitted.run { entered.complete(Unit); awaitCancellation() } }
        entered.await(); gate.capturePreparationStamp(); prior.join(); assertTrue(prior.isCancelled)
    }

}
