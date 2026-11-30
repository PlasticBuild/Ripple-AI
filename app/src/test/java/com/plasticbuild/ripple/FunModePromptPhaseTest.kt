package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class FunModePromptPhaseTest {
    @Test fun onlyAnswerAndFinalReceiveStyleWithoutChangingOriginalProtocol() {
        val original = "ORIGINAL exact protocol"; val style = FunModePrompt.finalAnswerStyle(FunMode.MATT)
        assertTrue(style.isNotBlank())
        listOf(AssistantHelpPhase.DECISION, AssistantHelpPhase.HELPER).forEach {
            assertEquals(original, ChatProviders.withFinalAnswerStyle(original, style, it))
        }
        listOf(AssistantHelpPhase.ANSWER, AssistantHelpPhase.FINAL).forEach {
            assertEquals(original + "\n\n" + style, ChatProviders.withFinalAnswerStyle(original, style, it))
            assertEquals(original, ChatProviders.withFinalAnswerStyle(original, "", it))
        }
    }
    @Test fun exactLanguageStructuredOutputsAndOffNeverReceiveCharacterStyle() {
        listOf("translate into Turkish", "copy this verbatim", "return JSON", "write code", "reply exactly READY").forEach {
            assertEquals(it, "", FunModeAnswerPolicy.style(FunMode.MATT, it))
        }
        assertEquals("", FunModeAnswerPolicy.style(FunMode.OFF, "Explain a rainbow"))
        assertTrue(FunModeAnswerPolicy.style(FunMode.JOHN_JOHN, "Explain a rainbow").contains("pigeon"))
    }
}
