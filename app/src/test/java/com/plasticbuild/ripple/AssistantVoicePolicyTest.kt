package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class AssistantVoicePolicyTest {
    @Test fun inputRemainsEnabledAcrossTurnsUntilMuted() {
        val mic = AssistantMicrophoneState()
        assertFalse(mic.wantsInput)
        mic.enable()
        repeat(3) { assertTrue(mic.wantsInput) }
        mic.toggle(); assertFalse(mic.wantsInput)
        mic.toggle(); assertTrue(mic.wantsInput)
    }

    @Test fun holdingAMutedMicrophoneRemutesOnRelease() {
        val mic = AssistantMicrophoneState()
        assertTrue(mic.hold()); assertTrue(mic.wantsInput); assertTrue(mic.muted)
        assertFalse(mic.hold())
        assertTrue(mic.release()); assertFalse(mic.wantsInput); assertTrue(mic.muted)
        assertFalse(mic.release())
    }

    @Test fun holdingUnmutedMicrophoneDoesNotChangeTapBehavior() {
        val mic = AssistantMicrophoneState(); mic.enable()
        assertFalse(mic.hold()); assertFalse(mic.release()); assertTrue(mic.wantsInput)
    }

    @Test fun pauseCancelsTemporaryAndPersistentInput() {
        val mic = AssistantMicrophoneState(); mic.hold(); mic.pause()
        assertFalse(mic.release()); assertFalse(mic.wantsInput); assertTrue(mic.muted)
        mic.enable(); mic.pause(); assertFalse(mic.wantsInput)
    }

    @Test fun speakerEchoDoesNotInterruptOrBecomeAnotherUserTurn() {
        val reply = "The weather in Istanbul is sunny today."
        assertTrue(AssistantVoicePolicy.isEcho("ISTANBUL is sunny", reply))
        assertFalse(AssistantVoicePolicy.shouldInterrupt("is sunny", reply))
        assertFalse(AssistantVoicePolicy.shouldInterrupt("", reply))
        assertFalse(AssistantVoicePolicy.isEcho("actually tell me tomorrow", reply))
        assertTrue(AssistantVoicePolicy.shouldInterrupt("actually tell me tomorrow", reply))
        assertTrue(AssistantVoicePolicy.shouldInterrupt("stop", reply))
        assertFalse(AssistantVoicePolicy.shouldInterrupt("hmm", reply))
    }

    @Test fun voiceTransportInstructionsApplyOnlyToAssistantMode() {
        val ordinary = "Normal model instructions."
        assertEquals(ordinary, AssistantVoicePolicy.prompt(ordinary, false))
        val voice = AssistantVoicePolicy.prompt(ordinary, true)
        assertTrue(voice.startsWith(ordinary))
        assertTrue(voice.contains("microphone speech as text transcripts"))
        assertTrue(voice.contains("requested words or numbers to speak"))
        assertTrue(voice.contains("Never refuse a spoken answer"))
        assertTrue(voice.contains("spoken replies are enabled"))
        assertTrue(voice.contains("do not invent vocal tone", ignoreCase = true))
    }

    @Test fun mutingDiscardsPendingInputButKeepsAnInFlightReplyReadable() {
        val session = AssistantVoiceSession(false)
        assertTrue(session.recognized("A pending utterance"))
        session.discardPendingSpeech(); assertNull(session.takeSpeech(true, true))
        session.awaitingReply(emptySet())
        session.discardPendingSpeech()
        val reply = LumoMessage("assistant", "Visible reply", id = "reply")
        assertEquals("Visible reply", session.completedReply(false, null, "reply", listOf(reply)))
    }
}
