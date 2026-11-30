package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class InlineDocumentStartupTest {
    @Test fun opensOwnedBlankBeforeAwaitingArmAndDoesNotLoadOrPublishBeforeItsAck() = runBlocking<Unit> {
        val events = mutableListOf<String>()
        val ack = CompletableDeferred<Boolean>()
        val start = async(start = CoroutineStart.UNDISPATCHED) {
            InlineDocumentStartup.start({ true }, { events += "owned-blank-open" },
                { events += "arm"; ack.await() }, { events += "publish-and-load" })
        }
        assertEquals(listOf("owned-blank-open", "arm"), events)
        assertFalse(start.isCompleted)
        ack.complete(true)
        assertTrue(start.await())
        assertEquals(listOf("owned-blank-open", "arm", "publish-and-load"), events)
    }

    @Test fun rejectedArmNeverNavigatesOrPublishesThePrivateBlankSession() = runBlocking<Unit> {
        val events = mutableListOf<String>()
        assertFalse(InlineDocumentStartup.start({ true }, { events += "open" },
            { events += "arm"; false }, { events += "load" }))
        assertEquals(listOf("open", "arm"), events)
    }

    @Test fun staleOwnerDoesNotOpenAndRetirementDuringOpenDoesNotArm() = runBlocking<Unit> {
        val events = mutableListOf<String>()
        assertFalse(InlineDocumentStartup.start({ false }, { events += "open" }, { true }, { events += "load" }))
        assertTrue(events.isEmpty())
        var available = true
        assertFalse(InlineDocumentStartup.start({ available }, { events += "open"; available = false },
            { events += "arm"; true }, { events += "load" }))
        assertEquals(listOf("open"), events)
    }

    @Test fun ownerRetiredDuringArmCannotLoadEvenWhenAnAckArrivesLate() = runBlocking<Unit> {
        var available = true
        val ack = CompletableDeferred<Boolean>()
        var loaded = false
        val start = async(start = CoroutineStart.UNDISPATCHED) {
            InlineDocumentStartup.start({ available }, {}, { ack.await() }, { loaded = true })
        }
        available = false
        ack.complete(true)
        assertFalse(start.await())
        assertFalse(loaded)
    }

    @Test fun cancellationDuringNonCancellableArmStillClosesTheOwnedBlankWithoutLoading() = runBlocking<Unit> {
        val events = mutableListOf<String>()
        val releaseArm = CompletableDeferred<Boolean>()
        val owner = InlineDocumentRuntimeOwner()
        val resources = object : InlineDocumentCoordinator.Resources {
            override fun revokeNetwork() { events += "revoke" }
            override fun closeRenderer() { events += "renderer-close" }
            override fun closeTransport() { events += "transport-close" }
            override fun clearStorage() = CompletableDeferred(Unit).also { events += "clear" }
        }
        val coordinator = InlineDocumentCoordinator(RETURN_URL, requireNotNull(owner.acquire()), resources, { true })
        val start = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.run {
                InlineDocumentStartup.start(it::mayLoad, { events += "owned-blank-open" },
                    { withContext(NonCancellable) { releaseArm.await() } }, { events += "load" })
            }
        }
        assertEquals(listOf("owned-blank-open"), events)
        start.cancel()
        releaseArm.complete(true)
        assertTrue(runCatching { start.await() }.exceptionOrNull() is CancellationException)
        assertEquals(listOf("owned-blank-open", "revoke", "renderer-close", "transport-close", "clear"), events)
        assertFalse(owner.occupied)
    }

    @Test fun openFailureDoesNotRunArmOrLoadAndCoordinatorClosesAlreadyOwnedResources() = runBlocking<Unit> {
        val events = mutableListOf<String>()
        val owner = InlineDocumentRuntimeOwner()
        val resources = object : InlineDocumentCoordinator.Resources {
            override fun revokeNetwork() { events += "revoke" }
            override fun closeRenderer() { events += "renderer-close" }
            override fun closeTransport() { events += "transport-close" }
            override fun clearStorage() = CompletableDeferred(Unit).also { events += "clear" }
        }
        val coordinator = InlineDocumentCoordinator(RETURN_URL, requireNotNull(owner.acquire()), resources, { true })
        val result = coordinator.run {
            InlineDocumentStartup.start(it::mayLoad, { events += "owned-blank-open"; error("fixed startup failure") },
                { events += "arm"; true }, { events += "load" })
        }
        assertEquals(InlineDocumentCoordinator.Outcome.EngineFailure, result)
        assertEquals(listOf("owned-blank-open", "revoke", "renderer-close", "transport-close", "clear"), events)
        assertFalse(owner.occupied)
    }

    companion object {
        private val RETURN_URL = "ripplejob" + "a".repeat(32) + "://result?nonce=" + "b".repeat(64)
    }
}
