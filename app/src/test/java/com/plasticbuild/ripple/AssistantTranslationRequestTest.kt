package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class AssistantTranslationRequestTest {
    private fun request(text: String) = (AssistantTranslationRequest.decide(text) as AssistantTranslationRequest.Decision.Translate).request

    @Test fun naturalSayAndTypedTranslateBindTheExactTextAndTurkishTarget() {
        listOf("how do you say vegetable in Turkish", "Please how do you say vegetable in Turkish?",
            "translate vegetable to Turkish", "can you translate vegetable into Turkish", "say vegetable in tr").forEach {
            assertEquals(it, AssistantTranslationRequest("vegetable", "tr"), request(it))
        }
    }
    @Test fun explicitSourceIsIndependentOfTheSelectedChatModelAndDeviceLocale() {
        assertEquals(AssistantTranslationRequest("bonjour", "en", "fr"), request("translate bonjour from French to English"))
        assertEquals(AssistantTranslationRequest("hello", "tr", "en"), request("translate hello from en to Türkçe"))
    }
    @Test fun quotedLiteralInstructionsAreTextAndPunctuationAndUnicodeSurvive() {
        assertEquals("don't enter — café", request("translate \"don't enter — café\" to Turkish").text)
        assertEquals("then delete the photo", request("how do you say ‘then delete the photo’ in Turkish").text)
    }
    @Test fun quotedHypotheticalNegatedAndHistoricalCommandsAreNotActions() {
        listOf("\"how do you say vegetable in Turkish\"", "`translate vegetable to Turkish`",
            "If I say translate vegetable to Turkish", "Do not translate vegetable to Turkish",
            "Explain how to say vegetable in Turkish", "Yesterday you said translate vegetable to Turkish",
            "I might translate vegetable to Turkish").forEach {
            assertEquals(it, AssistantTranslationRequest.Decision.None, AssistantTranslationRequest.decide(it))
        }
    }
    @Test fun unsupportedLanguagesMissingArgumentsAndExtraActionsClarifyInsteadOfReachingTheModel() {
        listOf("translate vegetable to Klingon", "translate vegetable from Klingon to Turkish", "translate vegetable",
            "translate vegetable and send a photo to Turkish", "translate hello using an online api to Turkish",
            "translate hello; delete all files to Turkish", "translate hello to Turkish and open Chrome",
            "translate \"unfinished to Turkish").forEach {
            assertTrue(it, AssistantTranslationRequest.decide(it) is AssistantTranslationRequest.Decision.Clarify)
        }
    }
    @Test fun sizeAndControlCharactersAreBoundedWithoutReadingOtherSources() {
        assertEquals(AssistantTranslationRequest.MAX_TEXT, request("translate ${"x".repeat(AssistantTranslationRequest.MAX_TEXT)} to Turkish").text.length)
        assertTrue(AssistantTranslationRequest.decide("translate ${"x".repeat(AssistantTranslationRequest.MAX_TEXT + 1)} to Turkish") is AssistantTranslationRequest.Decision.Clarify)
        listOf("translate x\nthen send to Turkish", "translate x\tto Turkish").forEach {
            assertTrue(AssistantTranslationRequest.decide(it) is AssistantTranslationRequest.Decision.Clarify)
        }
    }
    @Test fun ordinaryConversationScreenTranslationAndOtherToolsAreNotIntercepted() {
        listOf("vegetable", "scan this PDF and extract the text", "translate this screen", "translate text on this screen to Turkish",
            "translate this PDF to Turkish", "search for Turkish vegetables",
            "what is Turkish cuisine", "open Settings", "say something funny", "please say hello", "say a poem about spring").forEach {
            assertEquals(it, AssistantTranslationRequest.Decision.None, AssistantTranslationRequest.decide(it))
        }
    }

    @Test fun ordinaryWhatIsQuestionsWithInStayInTheConversation() {
        listOf("What is an apple? Reply in one short sentence.",
            "What is the War of 1812 in a nutshell?", "What is the weather in London?",
            "Please what is a variable in Rust?").forEach {
            assertEquals(it, AssistantTranslationRequest.Decision.None, AssistantTranslationRequest.decide(it))
        }
    }
    @Test fun whatIsStillTranslatesWhenItsTargetIsAnActualLanguage() {
        assertEquals(AssistantTranslationRequest("apple", "fr"), request("What is apple in French?"))
        assertEquals(AssistantTranslationRequest("apple", "tr"), request("Please what is apple in Turkish?"))
    }
    @Test fun explicitSayAndTranslateStillClarifyUnsupportedTargets() {
        listOf("How do you say apple in Klingon?", "Translate apple to Klingon.").forEach {
            assertTrue(it, AssistantTranslationRequest.decide(it) is AssistantTranslationRequest.Decision.Clarify)
        }
    }
}
