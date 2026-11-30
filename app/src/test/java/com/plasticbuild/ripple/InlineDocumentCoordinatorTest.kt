package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class InlineDocumentCoordinatorTest {
    private class Resources(val clear: CompletableDeferred<Unit> = CompletableDeferred(Unit)) : InlineDocumentCoordinator.Resources {
        val events = mutableListOf<String>()
        var revokeThrows = false
        var clearThrows = false
        var onRendererClose: () -> Unit = {}
        override fun revokeNetwork() { events += "revoke"; if (revokeThrows) error("fixed failure") }
        override fun closeRenderer() { events += "renderer"; onRendererClose() }
        override fun closeTransport() { events += "transport" }
        override fun clearStorage(): CompletableDeferred<Unit> {
            events += "clear"
            if (clearThrows) error("fixed failure")
            return clear
        }
    }

    private class Fixture(
        val resources: Resources = Resources(),
        owner: () -> Boolean = { true },
        executionTimeoutMs: Long = 5_000,
        cleanupTimeoutMs: Long = 5_000,
    ) {
        val runtime = InlineDocumentRuntimeOwner()
        val coordinator = InlineDocumentCoordinator(RETURN_URL, requireNotNull(runtime.acquire()), resources,
            owner, executionTimeoutMs, cleanupTimeoutMs)
    }

    @Test fun successfulReturnWaitsForOrderedRevocationAndAcknowledgedStorageClear() = runBlocking {
        val resources = Resources(CompletableDeferred())
        val fixture = Fixture(resources)
        val result = async(start = CoroutineStart.UNDISPATCHED) { fixture.coordinator.run(::complete) }
        assertEquals(listOf("revoke", "renderer", "transport", "clear"), resources.events)
        assertFalse(result.isCompleted)
        assertTrue(fixture.runtime.occupied)
        assertFalse(fixture.coordinator.mayLoad())
        resources.clear.complete(Unit)
        assertEquals(InlineDocumentCoordinator.Outcome.Success, withTimeout(2_000) { result.await() })
        assertFalse(fixture.runtime.occupied)
    }

    @Test fun ownedReturnBeforeScheduledTerminalAcknowledgmentWaitsForBothFacts() = runBlocking {
        val fixture = Fixture()
        val result = async(start = CoroutineStart.UNDISPATCHED) { fixture.coordinator.run { it.ownedReturn(RETURN_URL) } }
        assertFalse(result.isCompleted)
        assertTrue(fixture.resources.events.isEmpty())
        assertTrue(fixture.runtime.occupied)
        fixture.coordinator.terminalAcknowledged(InlineDocumentCoordinator.Terminal.SUCCESS)
        assertEquals(InlineDocumentCoordinator.Outcome.Success, withTimeout(2_000) { result.await() })
    }

    @Test fun wrongNonceCannotPublishAcknowledgedOutputs() = runBlocking {
        val fixture = Fixture()
        val result = fixture.coordinator.run {
            it.terminalAcknowledged(InlineDocumentCoordinator.Terminal.SUCCESS)
            it.ownedReturn(RETURN_URL.dropLast(1) + "f")
        }
        assertEquals(canceled(InlineDocumentCoordinator.Cancellation.PROTOCOL), result)
    }

    @Test fun acknowledgedWebCancelDoesNotDependOnReturnOrBecomeEngineFailure() = runBlocking {
        val fixture = Fixture()
        val result = fixture.coordinator.run {
            it.terminalAcknowledged(InlineDocumentCoordinator.Terminal.USER_CANCELLED)
            it.rendererFailed()
            it.rendererClosed()
        }
        assertEquals(canceled(InlineDocumentCoordinator.Cancellation.USER), result)
    }

    @Test fun acknowledgedEngineFailureWithOwnedReturnRemainsDistinctFromCancel() = runBlocking {
        val fixture = Fixture()
        val result = fixture.coordinator.run {
            it.terminalAcknowledged(InlineDocumentCoordinator.Terminal.ENGINE_FAILURE)
            it.ownedReturn(RETURN_URL)
        }
        assertEquals(InlineDocumentCoordinator.Outcome.EngineFailure, result)
    }

    @Test fun userCancelWhileStorageCleanupIsPendingPreventsPublication() = runBlocking {
        val resources = Resources(CompletableDeferred())
        val fixture = Fixture(resources)
        val result = async(start = CoroutineStart.UNDISPATCHED) { fixture.coordinator.run(::complete) }
        fixture.coordinator.cancel()
        resources.clear.complete(Unit)
        assertEquals(canceled(InlineDocumentCoordinator.Cancellation.USER), withTimeout(2_000) { result.await() })
    }

    @Test fun immutableOwnerRetiredDuringStorageCleanupCannotPublish() = runBlocking {
        var available = true
        val resources = Resources(CompletableDeferred())
        val fixture = Fixture(resources, owner = { available })
        val result = async(start = CoroutineStart.UNDISPATCHED) { fixture.coordinator.run(::complete) }
        available = false
        resources.clear.complete(Unit)
        assertEquals(canceled(InlineDocumentCoordinator.Cancellation.OWNER_RETIRED), withTimeout(2_000) { result.await() })
    }

    @Test fun cleanupDeadlineKeepsLeaseUntilActualClearCompletesAndNeverRevivesOldJob() = runBlocking {
        val resources = Resources(CompletableDeferred())
        val fixture = Fixture(resources, cleanupTimeoutMs = 30)
        assertEquals(InlineDocumentCoordinator.Outcome.CleanupBlocked,
            withTimeout(2_000) { fixture.coordinator.run(::complete) })
        assertFalse(resources.clear.isCancelled)
        assertTrue(fixture.runtime.occupied)
        assertNull(fixture.runtime.acquire())
        resources.clear.complete(Unit)
        assertFalse(fixture.runtime.occupied)
        assertNotNull(fixture.runtime.acquire())
        fixture.coordinator.terminalAcknowledged(InlineDocumentCoordinator.Terminal.SUCCESS)
        fixture.coordinator.ownedReturn(RETURN_URL)
        assertFalse(fixture.coordinator.mayLoad())
    }

    @Test fun failedClearQuarantinesDedicatedRuntime() = runBlocking {
        val clear = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("fixed failure")) }
        val fixture = Fixture(Resources(clear))
        assertEquals(InlineDocumentCoordinator.Outcome.CleanupBlocked, fixture.coordinator.run(::complete))
        assertTrue(fixture.runtime.unavailable)
        assertNull(fixture.runtime.acquire())
    }

    @Test fun revokeFailureStillClosesRendererAndTransportAndQuarantinesRuntime() = runBlocking {
        val resources = Resources().apply { revokeThrows = true }
        val fixture = Fixture(resources)
        assertEquals(InlineDocumentCoordinator.Outcome.CleanupBlocked, fixture.coordinator.run(::complete))
        assertEquals(listOf("revoke", "renderer", "transport", "clear"), resources.events)
        assertTrue(fixture.runtime.unavailable)
        assertNull(fixture.runtime.acquire())
    }

    @Test fun clearRequestFailureCannotReleaseAnUnclearedRuntime() = runBlocking {
        val fixture = Fixture(Resources().apply { clearThrows = true })
        assertEquals(InlineDocumentCoordinator.Outcome.CleanupBlocked, fixture.coordinator.run(::complete))
        assertTrue(fixture.runtime.occupied)
        assertTrue(fixture.runtime.unavailable)
        assertNull(fixture.runtime.acquire())
    }

    @Test fun parentCancellationStillCleansAndHoldsLeaseUntilActualCompletion() = runBlocking {
        val resources = Resources(CompletableDeferred())
        val fixture = Fixture(resources)
        val entered = CompletableDeferred<Unit>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.coordinator.run { entered.complete(Unit); awaitCancellation() }
        }
        entered.await()
        result.cancel()
        yield()
        assertEquals(listOf("revoke", "renderer", "transport", "clear"), resources.events)
        assertFalse(resources.clear.isCancelled)
        assertTrue(fixture.runtime.occupied)
        assertFalse(result.isCompleted)
        resources.clear.complete(Unit)
        withTimeout(2_000) { result.join() }
        assertTrue(result.isCancelled)
        assertFalse(fixture.runtime.occupied)
    }

    @Test fun executionDeadlineIsCancellationAndCannotOfferConversionFallback() = runBlocking {
        val fixture = Fixture(executionTimeoutMs = 30)
        val result = withTimeout(2_000) { fixture.coordinator.run { it.ownedReturn(RETURN_URL) /* No terminal ACK. */ } }
        assertEquals(canceled(InlineDocumentCoordinator.Cancellation.DEADLINE), result)
        assertEquals(listOf("revoke", "renderer", "transport", "clear"), fixture.resources.events)
    }

    @Test fun parentCanceledAfterSuccessWhileClearingCannotContinueIntoPublication() = runBlocking {
        val resources = Resources(CompletableDeferred())
        val fixture = Fixture(resources)
        var published = false
        val task = async(start = CoroutineStart.UNDISPATCHED) {
            val outcome = fixture.coordinator.run(::complete)
            published = outcome == InlineDocumentCoordinator.Outcome.Success
        }
        assertEquals(listOf("revoke", "renderer", "transport", "clear"), resources.events)
        task.cancel()
        resources.clear.complete(Unit)
        withTimeout(2_000) { task.join() }
        assertFalse(published)
        assertFalse(fixture.runtime.occupied)
    }

    @Test fun sameRuntimeCannotAcquireConcurrentDocumentOwners() {
        val runtime = InlineDocumentRuntimeOwner()
        assertNotNull(runtime.acquire())
        assertNull(runtime.acquire())
    }

    @Test fun unavailableOwnerNeverStartsRendererButStillRetiresResources() = runBlocking {
        val fixture = Fixture(owner = { false })
        var loads = 0
        val result = fixture.coordinator.run { loads++ }
        assertEquals(0, loads)
        assertEquals(canceled(InlineDocumentCoordinator.Cancellation.OWNER_RETIRED), result)
        assertEquals(listOf("revoke", "renderer", "transport", "clear"), fixture.resources.events)
    }

    @Test fun duplicateCallbacksAndOwnedCloseDoNotReenterCleanupOrCancelSuccess() = runBlocking {
        val fixture = Fixture()
        fixture.resources.onRendererClose = { fixture.coordinator.rendererClosed() }
        assertEquals(InlineDocumentCoordinator.Outcome.Success, fixture.coordinator.run {
            complete(it)
            complete(it)
        })
        fixture.coordinator.cancel()
        fixture.coordinator.rendererClosed()
        fixture.coordinator.rendererFailed()
        assertEquals(listOf("revoke", "renderer", "transport", "clear"), fixture.resources.events)
    }

    @Test fun unexpectedRendererCloseCannotBeMistakenForEngineFailure() = runBlocking {
        val fixture = Fixture()
        assertEquals(canceled(InlineDocumentCoordinator.Cancellation.RENDERER_CLOSED),
            fixture.coordinator.run { it.rendererClosed() })
    }

    @Test fun actualRendererFailureHasItsOwnTypedOutcome() = runBlocking {
        val fixture = Fixture()
        assertEquals(InlineDocumentCoordinator.Outcome.EngineFailure, fixture.coordinator.run { it.rendererFailed() })
    }

    @Test fun canceledStorageCallbackQuarantinesRuntimeInsteadOfCancelingItsCaller() = runBlocking {
        val fixture = Fixture(Resources(CompletableDeferred<Unit>().apply { cancel() }))
        assertEquals(InlineDocumentCoordinator.Outcome.CleanupBlocked, fixture.coordinator.run(::complete))
        assertTrue(fixture.runtime.unavailable)
        assertNull(fixture.runtime.acquire())
    }

    @Test fun explicitCancelDuringGateHandshakePreventsLatePageLoad() = runBlocking {
        val fixture = Fixture()
        val result = fixture.coordinator.run {
            assertTrue(it.mayLoad())
            it.cancel()
            assertFalse(it.mayLoad())
        }
        assertEquals(canceled(InlineDocumentCoordinator.Cancellation.USER), result)
    }

    companion object {
        private val RETURN_URL = "ripplejob${"a".repeat(32)}://result?nonce=${"b".repeat(64)}"
        private fun complete(coordinator: InlineDocumentCoordinator) {
            coordinator.terminalAcknowledged(InlineDocumentCoordinator.Terminal.SUCCESS)
            coordinator.ownedReturn(RETURN_URL)
        }
        private fun canceled(reason: InlineDocumentCoordinator.Cancellation) = InlineDocumentCoordinator.Outcome.Canceled(reason)
    }
}
