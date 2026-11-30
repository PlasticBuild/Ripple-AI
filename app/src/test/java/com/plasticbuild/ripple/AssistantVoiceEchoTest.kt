package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class AssistantVoiceEchoTest {
    @Test fun speakerEchoHasABoundedTailThenShortAnswersBecomeValidAgain() {
        val echo = AssistantVoiceEcho()
        val reply = "Yes, say stop or no to continue."
        assertTrue(AssistantVoicePolicy.isEcho("yes", echo.observe(reply, 100)))
        assertTrue(AssistantVoicePolicy.isEcho("stop", echo.observe(null, 200)))
        assertTrue(AssistantVoicePolicy.isEcho("no", echo.observe(null, 1_699)))
        assertEquals("", echo.observe(null, 1_700))
        assertFalse(AssistantVoicePolicy.isEcho("yes", echo.observe(null, 20_000)))
        assertFalse(AssistantVoicePolicy.isEcho("stop", echo.observe(null, 20_001)))
    }

    @Test fun checkingAfterPlaybackDoesNotExtendTheTailOnEveryTranscript() {
        val echo = AssistantVoiceEcho()
        echo.observe("A spoken answer", 0); echo.observe(null, 500)
        repeat(15) { echo.observe(null, 500 + it * 100L) }
        assertEquals("", echo.observe(null, 2_000))
    }

    @Test fun aNewReplyReplacesTheOldEchoAndReceivesItsOwnTail() {
        val echo = AssistantVoiceEcho()
        echo.observe("First answer", 0); echo.observe(null, 500)
        assertEquals("Second answer", echo.observe("Second answer", 750))
        assertEquals("Second answer", echo.observe(null, 1_000))
        assertEquals("", echo.observe(null, 2_500))
    }

    @Test fun pauseOrNewInvocationDropsEvenAnActiveOldReply() {
        val echo = AssistantVoiceEcho()
        echo.observe("Yes", 100); echo.clear()
        assertEquals("", echo.observe(null, 101))
        echo.observe("Old answer", 500); echo.observe(null, 600); echo.clear()
        assertEquals("", echo.observe(null, 601))
    }

    @Test fun microphoneCanStartBeforeScreenshotWithoutSubmittingSpeechTooSoon() {
        val session = AssistantVoiceSession(autoListen = true)
        // Launch microphone readiness no longer depends on screenshot completion.
        assertTrue(session.claimLaunch(ready = true, foreground = true))
        assertTrue(session.recognized("What is on my screen?"))
        assertNull(session.takeSpeech(ready = false, foreground = true))
        assertEquals("What is on my screen?", session.takeSpeech(ready = true, foreground = true))
        assertNull(session.takeSpeech(ready = true, foreground = true))
    }

    @Test fun delayedWhisperResultUsesCaptureOverlapAfterCallbackTimeTailHasExpired() {
        val echo = AssistantVoiceEcho()
        echo.beginUtterance(100)
        echo.observe("Here is your spoken answer", 200)
        echo.observe(null, 1_200)
        assertEquals("", echo.observe(null, 10_000))
        // Native inference completed much later, but these words were recorded during playback.
        echo.heardBetween(300, 1_150)
        assertTrue(echo.isCapturedEcho("your spoken answer"))
    }

    @Test fun wordsActuallySpokenAfterPlaybackRemainValidDespiteIdenticalPriorReply() {
        val echo = AssistantVoiceEcho()
        echo.beginUtterance(100)
        echo.observe("Repeat your spoken answer", 200); echo.observe(null, 1_000)
        echo.heardBetween(1_600, 2_100)
        assertFalse(echo.isCapturedEcho("your spoken answer"))
    }

    @Test fun acknowledgmentsAndInterruptionCommandsAreNeverDiscardedAsSpeakerEcho() {
        val echo = AssistantVoiceEcho()
        echo.beginUtterance(100)
        echo.observe("Yes or no, say stop or wait", 200); echo.observe(null, 1_000)
        echo.heardBetween(900, 1_100)
        for (value in listOf("yes", "no", "stop", "wait", "not yet")) {
            assertFalse(value, echo.isCapturedEcho(value))
        }
    }

    @Test fun differentBargeInWordsDuringPlaybackAreNotMistakenForTheSpeaker() {
        val echo = AssistantVoiceEcho()
        echo.beginUtterance(100); echo.observe("Your original answer is still speaking", 200)
        echo.heardBetween(600, 1_200)
        assertFalse(echo.isCapturedEcho("Please change the destination"))
        assertTrue(AssistantVoicePolicy.shouldInterrupt("Please change the destination", "Your original answer is still speaking"))
    }

    @Test fun startingANewMicrophoneTurnDropsOldCaptureAndPlaybackOwnership() {
        val echo = AssistantVoiceEcho()
        echo.beginUtterance(100)
        echo.observe("Read this answer again", 200); echo.observe(null, 1_000)
        echo.heardBetween(300, 900); assertTrue(echo.isCapturedEcho("this answer again"))
        echo.beginUtterance(2_000)
        echo.heardBetween(2_100, 2_700)
        assertFalse(echo.isCapturedEcho("this answer again"))
    }

    @Test fun invalidCaptureMetadataNeverSilencesARealTranscript() {
        val echo = AssistantVoiceEcho()
        echo.observe("Read this answer again", 100)
        echo.heardBetween(600, 300)
        assertFalse(echo.isCapturedEcho("this answer again"))
        echo.heardBetween(-1, 300)
        assertFalse(echo.isCapturedEcho("this answer again"))
    }
}
