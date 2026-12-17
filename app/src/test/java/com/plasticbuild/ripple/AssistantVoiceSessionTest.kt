package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class AssistantVoiceSessionTest {
    @Test fun finalSpeechOverlappingReplyIsDeliveredOnce() {
        val session = AssistantVoiceSession(false)
        session.awaitingReply(emptySet())
        assertTrue(session.recognized("search for Niagara Falls"))
        assertFalse(session.recognized("duplicate"))
        assertNull(session.takeSpeech(true, true))
        session.completedReply(false, null, null, emptyList())
        assertEquals("search for Niagara Falls", session.takeSpeech(true, true))
        assertNull(session.takeSpeech(true, true))
        session.awaitingReply(emptySet())
        session.recognized("cancel this")
        session.cancel()
        assertNull(session.takeSpeech(true, true))
    }

    @Test fun freshInvocationListensOnlyOnceAfterReadyAndForeground() {
        val session = AssistantVoiceSession(true)
        assertFalse(session.claimLaunch(false, true))
        assertFalse(session.claimLaunch(true, false))
        assertTrue(session.claimLaunch(true, true))
        assertFalse(session.claimLaunch(true, true))
        assertFalse(AssistantVoiceSession(false).claimLaunch(true, true))
    }

    @Test fun speechWaitsForCaptureAndIsConsumedOnlyOnce() {
        val session = AssistantVoiceSession(false)
        assertTrue(session.recognized("  what is on screen?  "))
        assertFalse(session.recognized("duplicate"))
        assertNull(session.takeSpeech(false, true))
        assertNull(session.takeSpeech(true, false))
        assertEquals("what is on screen?", session.takeSpeech(true, true))
        assertNull(session.takeSpeech(true, true))
    }

    @Test fun pauseDiscardsUnsentSpeechAndAutomaticLaunch() {
        val session = AssistantVoiceSession(true)
        session.recognized("do not replay")
        session.cancel()
        assertNull(session.takeSpeech(true, true))
        assertFalse(session.claimLaunch(true, true))
    }

    @Test fun explicitSubmitPreventsDelayedLaunchWithoutDiscardingItsReply() {
        val session = AssistantVoiceSession(true)
        assertFalse(session.claimLaunch(false, true))
        session.cancelLaunch()
        session.awaitingReply(emptySet())
        assertFalse(session.claimLaunch(true, true))
        val reply = LumoMessage("assistant", "A completed typed answer", id = "typed")
        assertEquals(reply.text, session.completedReply(false, null, reply.id, listOf(reply)))
    }

    @Test fun onlyNewCompletedReplyCanBeSpokenOnce() {
        val old = LumoMessage("assistant", "old", id = "old")
        val user = LumoMessage("user", "question", id = "question")
        val reply = LumoMessage("assistant", "new answer", id = "new")
        val session = AssistantVoiceSession(false)
        session.awaitingReply(setOf(old.id))
        assertNull(session.completedReply(true, null, null, listOf(old, user)))
        assertEquals("new answer", session.completedReply(false, null, "new", listOf(old, user, reply)))
        assertNull(session.completedReply(false, null, "new", listOf(old, user, reply)))
    }

    @Test fun failedStoppedAndHiddenResponsesAreNeverAutomaticallyRead() {
        val reply = LumoMessage("assistant", "partial", id = "new")
        val session = AssistantVoiceSession(false)
        session.awaitingReply(emptySet())
        assertNull(session.completedReply(false, "failure", "new", listOf(reply)))
        session.awaitingReply(emptySet()); session.cancel()
        assertNull(session.completedReply(false, null, "new", listOf(reply)))
        session.awaitingReply(emptySet())
        assertNull(session.completedReply(false, null, "new", listOf(reply.copy(displayText = null))))
        session.awaitingReply(emptySet())
        // Stop can preserve a partial visible message without marking it complete.
        assertNull(session.completedReply(false, null, null, listOf(reply)))
    }
}
