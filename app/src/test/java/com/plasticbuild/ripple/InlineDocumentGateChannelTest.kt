package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class InlineDocumentGateChannelTest {
    private class Port {
        var listening = false
        var publicDisconnects = 0
        fun disconnect() {
            publicDisconnects++
            check(!listening) { "Accepted port would race its queued native disconnect" }
        }
    }

    @Test fun replacementRejectsOnlyTheNeverAcceptedPort() {
        val owner = InlineDocumentGateChannel<Port> { it.disconnect() }
        val accepted = Port()
        assertTrue(owner.accept(accepted))
        accepted.listening = true
        val replacement = Port()
        assertFalse(owner.accept(replacement))
        assertSame(accepted, owner.current)
        assertEquals(0, accepted.publicDisconnects)
        assertEquals(1, replacement.publicDisconnects)
        // Deliver the accepted port's already-queued extension disconnect normally.
        assertTrue(owner.disconnected(accepted))
        assertNull(owner.current)
        assertEquals(0, accepted.publicDisconnects)
    }

    @Test fun repeatedAcceptedPortDoesNotDisposeOrReplaceItsListeners() {
        val owner = InlineDocumentGateChannel<Port> { it.disconnect() }
        val accepted = Port()
        assertTrue(owner.accept(accepted))
        accepted.listening = true
        repeat(3) { assertTrue(owner.accept(accepted)) }
        assertSame(accepted, owner.current)
        assertEquals(0, accepted.publicDisconnects)
    }

    @Test fun staleDisconnectCannotRetireTheSuccessor() {
        val owner = InlineDocumentGateChannel<Port> { it.disconnect() }
        val first = Port()
        val neverAccepted = Port()
        assertTrue(owner.accept(first))
        first.listening = true
        assertFalse(owner.accept(neverAccepted))
        assertFalse(owner.disconnected(neverAccepted))
        assertSame(first, owner.current)
        assertTrue(owner.disconnected(first))
        val successor = Port()
        assertTrue(owner.accept(successor))
        successor.listening = true
        assertFalse(owner.disconnected(first))
        assertSame(successor, owner.current)
        assertEquals(0, successor.publicDisconnects)
    }

    @Test fun failedDuplicateRejectionCannotReplaceTheAcceptedChannel() {
        val accepted = Port()
        val owner = InlineDocumentGateChannel<Port> { throw IllegalStateException("reject failed") }
        assertTrue(owner.accept(accepted))
        accepted.listening = true
        try {
            owner.accept(Port())
            fail("Expected rejection failure")
        } catch (_: IllegalStateException) {}
        assertSame(accepted, owner.current)
        assertEquals(0, accepted.publicDisconnects)
        assertTrue(owner.disconnected(accepted))
    }
}
