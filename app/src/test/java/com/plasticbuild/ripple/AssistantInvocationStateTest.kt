package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class AssistantInvocationStateTest {
    private fun resolve(incoming: String?, saved: String?, chat: String?, active: String, exists: Boolean = true) =
        AssistantInvocationState.resolve(incoming, saved, chat, { it == active }, { exists })

    @Test fun genuineRecreationRestoresOnlyTheSameInvocationChat() {
        val result = resolve("first", "first", "chat-one", "first")
        assertTrue(result.restoring)
        assertEquals("chat-one", result.chat)
    }

    @Test fun newPowerInvocationNeverRestoresThePriorSavedConversation() {
        val result = resolve("second", "first", "chat-one", "second")
        assertEquals("second", result.trustedId)
        assertFalse(result.restoring)
        assertNull(result.chat)
    }

    @Test fun closedOrProcessDeadInvocationCannotResurrectAChat() {
        val result = resolve("first", "first", "chat-one", "")
        assertNull(result.trustedId)
        assertFalse(result.restoring)
        assertNull(result.chat)
    }

    @Test fun pendingCaptureRestorationDoesNotRestartAutomaticListening() {
        val result = resolve("first", "first", null, "first")
        assertTrue(result.restoring)
        assertNull(result.chat)
    }

    @Test fun deletedLiveConversationIsNotRestoredFromItsOldUrl() {
        val result = resolve("first", "first", "missing", "first", exists = false)
        assertTrue(result.restoring)
        assertNull(result.chat)
    }
}
