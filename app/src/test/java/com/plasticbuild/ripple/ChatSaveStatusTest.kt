package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class ChatSaveStatusTest {
    @Test fun otherChatSuccessCannotHideAnUnsavedConversation() {
        val status = ChatSaveStatus()
        status.complete("current", 20, "Storage full")
        status.complete("previous", 30)
        assertEquals("Storage full", status.error("current"))
        assertNull(status.error("previous"))
    }
    @Test fun olderSuccessfulWriteCannotClearNewerFailedDraft() {
        val status = ChatSaveStatus()
        status.complete("chat", 20, "New draft was not saved")
        status.complete("chat", 10)
        assertEquals("New draft was not saved", status.error("chat"))
        status.complete("chat", 21)
        assertNull(status.error("chat"))
    }
    @Test fun lateOldFailureCannotInvalidateNewerSuccessfulSave() {
        val status = ChatSaveStatus()
        status.complete("chat", 30)
        status.complete("chat", 29, "Old draft failed")
        assertNull(status.error("chat"))
    }
}
