package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class InlineDocumentOffscreenDisplayTest {
    private class Backend(private val postFailure: (() -> Unit) -> Unit = { it() }) : InlineDocumentOffscreenDisplay.Backend {
        val events = mutableListOf<String>()
        val consumer = CompletableDeferred<Unit>()
        var callback: () -> Unit = {}
        var duringAttach: () -> Unit = {}
        var attachThrows = false
        var detachThrows = false
        private var relay: InlineDocumentFailureRelay? = null
        override fun attach(onFailure: () -> Unit) {
            events += "attach"
            val delivery = InlineDocumentFailureRelay(postFailure, onFailure).also { relay = it }
            callback = delivery::signal
            duringAttach()
            if (attachThrows) throw IOException("private engine detail")
        }
        override fun detach() { relay?.close(); relay = null; events += "detach"; if (detachThrows) error("fixed failure") }
        override fun closeConsumer(): CompletableDeferred<Unit> { events += "consumer-close"; return consumer }
    }

    @Test fun unavailableOwnerNeverAllocatesAndClosedTargetCannotReopen() = runBlocking<Unit> {
        val backend = Backend()
        val display = InlineDocumentOffscreenDisplay(backend, { false }, { fail("stale owner") })
        assertFalse(display.attach())
        assertTrue(backend.events.isEmpty())
        val cleanup = display.close()
        assertSame(cleanup, display.close())
        assertEquals(listOf("detach", "consumer-close"), backend.events)
        backend.consumer.complete(Unit)
        cleanup.await()
        try { display.attach(); fail("closed display reopened") } catch (_: IllegalStateException) { }
    }

    @Test fun attachmentFailureStillDetachesAndClosesPartialAllocation() = runBlocking<Unit> {
        val backend = Backend().apply { attachThrows = true }
        var failures = 0
        val display = InlineDocumentOffscreenDisplay(backend, { true }, { failures++ })
        try { display.attach(); fail("expected fixed failure") }
        catch (failure: IOException) { assertEquals("Document drawing target could not start", failure.message) }
        assertEquals(1, failures)
        assertEquals(listOf("attach", "detach", "consumer-close"), backend.events)
        backend.consumer.complete(Unit)
        display.close().await()
    }

    @Test fun ownerRetiredDuringAttachmentClosesWithoutPublishingOrReallocating() = runBlocking<Unit> {
        var available = true
        val backend = Backend().apply { duringAttach = { available = false } }
        val display = InlineDocumentOffscreenDisplay(backend, { available }, { fail("retired owner") })
        assertFalse(display.attach())
        assertEquals(listOf("attach", "detach", "consumer-close"), backend.events)
        backend.callback()
        backend.consumer.complete(Unit)
        display.close().await()
    }

    @Test fun liveSurfaceFailureCancelsOnceAndRetiredCallbacksCannotCancelAgain() = runBlocking<Unit> {
        val backend = Backend()
        var failures = 0
        val display = InlineDocumentOffscreenDisplay(backend, { true }, { failures++ })
        assertTrue(display.attach())
        backend.callback(); backend.callback()
        assertEquals(1, failures)
        val cleanup = display.close()
        backend.callback()
        assertEquals(1, failures)
        assertEquals(listOf("attach", "detach", "consumer-close"), backend.events)
        backend.consumer.complete(Unit)
        cleanup.await()
    }

    @Test fun closeWaitsForRealAsynchronousConsumerCompletionAndIsIdempotent() = runBlocking<Unit> {
        val backend = Backend()
        val display = InlineDocumentOffscreenDisplay(backend, { true }, { fail("unexpected failure") })
        assertTrue(display.attach())
        val cleanup = display.close()
        assertFalse(cleanup.isCompleted)
        assertFalse(backend.consumer.isCancelled)
        assertSame(cleanup, display.close())
        assertEquals(listOf("attach", "detach", "consumer-close"), backend.events)
        backend.consumer.complete(Unit)
        withTimeout(2_000) { cleanup.await() }
    }

    @Test fun frameFailureChecksOwnerOnlyWhenTheQueuedMainCallbackRuns() = runBlocking<Unit> {
        val main = Thread.currentThread()
        val queue = mutableListOf<() -> Unit>()
        val backend = Backend { queue += it }
        var available = true
        var failures = 0
        val display = InlineDocumentOffscreenDisplay(backend, {
            assertSame("owner predicate must run on Main", main, Thread.currentThread())
            available
        }, { failures++ })
        assertTrue(display.attach())
        val frames = Thread { backend.callback(); backend.callback() }
        frames.start(); frames.join(1_000)
        assertFalse("finite fake frame callback did not finish", frames.isAlive)
        assertEquals(0, failures)
        assertEquals(1, queue.size)
        available = false
        queue.single().invoke()
        assertEquals(0, failures)
        val cleanup = display.close()
        backend.consumer.complete(Unit)
        cleanup.await()
    }

    @Test fun closingBeforeQueuedFailureDeliverySeversTheRetiredOwnerCallback() = runBlocking<Unit> {
        val queue = mutableListOf<() -> Unit>()
        val backend = Backend { queue += it }
        var ownerChecks = 0
        var failures = 0
        val display = InlineDocumentOffscreenDisplay(backend, { ownerChecks++; true }, { failures++ })
        assertTrue(display.attach())
        backend.callback(); backend.callback()
        assertEquals(1, queue.size)
        val cleanup = display.close()
        val checksAtClose = ownerChecks
        queue.single().invoke()
        backend.callback()
        assertEquals(checksAtClose, ownerChecks)
        assertEquals(0, failures)
        assertEquals(1, queue.size)
        backend.consumer.complete(Unit)
        cleanup.await()
    }

    @Test fun retiredFailureRelayKeepsDrainingWhileProducerDetachCanStillWaitForQueueSpace() = runBlocking<Unit> {
        val queued = mutableListOf<() -> Unit>()
        var drained = 0
        val relay = InlineDocumentFailureRelay({ queued += it }, { fail("retired owner notified") })
        relay.close() // The actual Backend retires this before synchronous surfaceDestroyed.
        relay.drain { drained++ }
        relay.drain { drained++; throw IOException("retired consumer detail") }
        assertEquals(2, drained)
        assertTrue(queued.isEmpty())
    }

    @Test fun detachFailureStillAttemptsConsumerCleanupAndCannotBecomeSuccess() = runBlocking<Unit> {
        val backend = Backend().apply { detachThrows = true }
        val display = InlineDocumentOffscreenDisplay(backend, { true }, {})
        assertTrue(display.attach())
        val cleanup = display.close()
        assertEquals(listOf("attach", "detach", "consumer-close"), backend.events)
        assertFalse(cleanup.isCompleted)
        backend.consumer.complete(Unit)
        try { cleanup.await(); fail("failed detach became success") } catch (_: IOException) { }
    }

    @Test fun combinedBarrierWaitsForBothCallbacksEvenWhenStorageFailsFirst() = runBlocking<Unit> {
        val storage = CompletableDeferred<Unit>()
        val consumer = CompletableDeferred<Unit>()
        val cleanup = InlineDocumentOffscreenDisplay.awaitCleanup(storage, consumer)
        storage.completeExceptionally(IOException("fixed failure"))
        assertFalse(cleanup.isCompleted)
        assertFalse(consumer.isCancelled)
        consumer.complete(Unit)
        try { cleanup.await(); fail("failed storage became success") } catch (_: IOException) { }
    }

    @Test fun acknowledgedStorageAloneCannotReleaseLeaseWhileFrameThreadIsStillClosing() = runBlocking<Unit> {
        val backend = Backend()
        val display = InlineDocumentOffscreenDisplay(backend, { true }, {})
        val runtime = InlineDocumentRuntimeOwner()
        var cleanup: kotlinx.coroutines.Deferred<Unit>? = null
        val resources = object : InlineDocumentCoordinator.Resources {
            override fun revokeNetwork() { backend.events += "revoke" }
            override fun closeRenderer() { cleanup = display.close { backend.events += "session-close" } }
            override fun closeTransport() { backend.events += "transport-close" }
            override fun clearStorage() = InlineDocumentOffscreenDisplay.awaitCleanup(
                CompletableDeferred(Unit), requireNotNull(cleanup))
        }
        val coordinator = InlineDocumentCoordinator(RETURN, requireNotNull(runtime.acquire()), resources,
            { true }, executionTimeoutMs = 2_000, cleanupTimeoutMs = 30)
        val outcome = withTimeout(2_000) { coordinator.run {
            assertTrue(display.attach())
            it.terminalAcknowledged(InlineDocumentCoordinator.Terminal.SUCCESS)
            it.ownedReturn(RETURN)
        } }
        assertEquals(InlineDocumentCoordinator.Outcome.CleanupBlocked, outcome)
        assertEquals(listOf("attach", "revoke", "detach", "session-close", "consumer-close", "transport-close"), backend.events)
        assertTrue(runtime.occupied)
        assertNull(runtime.acquire())
        assertFalse(backend.consumer.isCancelled)
        // A late actual termination after its budget is a failure, never a reusable runtime.
        backend.consumer.completeExceptionally(IOException("thread closed after its budget"))
        assertFalse(runtime.occupied)
        assertTrue(runtime.unavailable)
        assertNull(runtime.acquire())
    }

    @Test fun canceledPublicationWaiterCannotCancelEitherIndependentCleanupCallback() = runBlocking<Unit> {
        val storage = CompletableDeferred<Unit>()
        val consumer = CompletableDeferred<Unit>()
        val cleanup = InlineDocumentOffscreenDisplay.awaitCleanup(storage, consumer)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { cleanup.await() }
        waiter.cancel()
        yield()
        assertFalse(storage.isCancelled)
        assertFalse(consumer.isCancelled)
        assertFalse(cleanup.isCancelled)
        storage.complete(Unit)
        assertFalse(cleanup.isCompleted)
        consumer.complete(Unit)
        cleanup.await()
    }

    @Test fun unacknowledgedProducerDetachKeepsCleanupAndRuntimeLeaseOccupied() = runBlocking<Unit> {
        val backend = Backend().apply { detachThrows = true }
        val display = InlineDocumentOffscreenDisplay(backend, { true }, {})
        val runtime = InlineDocumentRuntimeOwner()
        val resources = object : InlineDocumentCoordinator.Resources {
            lateinit var drawing: kotlinx.coroutines.Deferred<Unit>
            override fun revokeNetwork() {}
            override fun closeRenderer() { drawing = display.close() }
            override fun closeTransport() {}
            override fun clearStorage() = InlineDocumentOffscreenDisplay.awaitCleanup(CompletableDeferred(Unit), drawing)
        }
        val coordinator = InlineDocumentCoordinator(RETURN, requireNotNull(runtime.acquire()), resources,
            { true }, executionTimeoutMs = 2_000, cleanupTimeoutMs = 30)
        assertEquals(InlineDocumentCoordinator.Outcome.CleanupBlocked, withTimeout(2_000) { coordinator.run {
            assertTrue(display.attach())
            it.cancel(InlineDocumentCoordinator.Cancellation.USER)
        } })
        assertTrue(runtime.occupied)
        assertNull(runtime.acquire())
        assertFalse(backend.consumer.isCompleted)
    }

    companion object { private const val RETURN = "ripplejob0123456789abcdef0123456789abcdef://result?nonce=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" }
}
