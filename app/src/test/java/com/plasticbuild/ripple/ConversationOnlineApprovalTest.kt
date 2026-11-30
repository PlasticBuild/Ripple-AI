package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class ConversationOnlineApprovalTest {
    @Test fun approvalCoversOnlyThisConversationAndActualHelper() {
        val chat = ConversationOnlineApproval()
        assertFalse(chat.allows("lumo", 0))
        chat.grant("lumo", 0)
        assertTrue(chat.allows("lumo", 0)); assertFalse(chat.allows("gemini", 0))
        assertFalse(ConversationOnlineApproval().allows("lumo", 0))
    }
    @Test fun settingsRevocationInvalidatesExistingConversationGrants() {
        val chat = ConversationOnlineApproval()
        chat.grant("lumo", 5)
        assertFalse(chat.allows("lumo", 6))
        chat.grant("lumo", 6); assertTrue(chat.allows("lumo", 6))
        chat.clear(); assertFalse(chat.allows("lumo", 6))
    }
}
