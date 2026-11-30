package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class AssistantSilenceTimeoutTest {
    @Test fun timeoutRequiresThreeFullSecondsOfSilence() {
        val deadline = AssistantSilenceTimeout()
        deadline.start(1_000)
        assertEquals(1L, deadline.remaining(3_999)); assertEquals(0L, deadline.remaining(4_000))
    }
    @Test fun continuousSpeechKeepsExtendingDeadlineRatherThanCuttingAtThreeSeconds() {
        val deadline = AssistantSilenceTimeout(); deadline.start(0)
        for (now in 100L..10_000L step 100L) {
            deadline.heard(now); assertEquals(3_000L, deadline.remaining(now))
        }
        assertEquals(1L, deadline.remaining(12_999)); assertEquals(0L, deadline.remaining(13_000))
    }
    @Test fun closingAssistantMakesLateVoiceCallbacksUnableToRearmTheMicrophone() {
        val deadline = AssistantSilenceTimeout(); deadline.start(0); deadline.cancel()
        deadline.heard(5_000); assertNull(deadline.remaining(8_000))
    }
    @Test fun delayedEarlierVoiceCallbacksCannotShortenTheCurrentDeadline() {
        val deadline = AssistantSilenceTimeout(); deadline.start(100)
        deadline.heard(1_000); deadline.heard(500)
        assertEquals(3_000L, deadline.remaining(1_000))
    }
}
