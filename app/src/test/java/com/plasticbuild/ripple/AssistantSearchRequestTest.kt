package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class AssistantSearchRequestTest {
    @Test fun onlineCommandsKeepTheirVisiblePrefixAndSourceInThePhoneAssistant() {
        listOf("Look up Android documentation", "Search for Android documentation", "Search Google for Android documentation", "Search Brave AI for Android documentation",
            "Check online for Android documentation", "Use DuckDuckGo to find Android documentation").forEach {
            assertNull(it, AssistantSearchRequest.forHandoff(it, emptyList()))
            assertNotNull(it, OnlineLookupIntent.task(listOf(LumoMessage("user", it))))
        }
        assertEquals(AssistantSearchRequest("Android documentation", "local"),
            AssistantSearchRequest.forHandoff("Search Local AI for Android documentation", emptyList()))
        assertNull(AssistantSearchRequest.forHandoff("Search Bing for Android documentation", emptyList()))
    }
    @Test fun genericExplicitSearchUsesChosenPreferenceLater() {
        assertEquals(AssistantSearchRequest("Turkish coffee"), AssistantSearchRequest.parse("search for Turkish coffee"))
        assertEquals(AssistantSearchRequest("red pandas"), AssistantSearchRequest.parse("Please look up red pandas"))
        assertEquals(AssistantSearchRequest("latest weather"), AssistantSearchRequest.parse("Can you search the web for latest weather"))
    }

    @Test fun namedOverrideIsBoundedToKnownDestinations() {
        assertEquals(AssistantSearchRequest("Ankara", "google"), AssistantSearchRequest.parse("search Google for Ankara"))
        assertEquals(AssistantSearchRequest("Ankara", "ask_brave"), AssistantSearchRequest.parse("SEARCH ASK BRAVE FOR Ankara"))
        assertEquals(AssistantSearchRequest("Ankara", "ask_brave"), AssistantSearchRequest.parse("search Brave for Ankara"))
        assertNull(AssistantSearchRequest.parse("SEARCH BING FOR Ankara"))
        assertEquals(AssistantSearchRequest("Ankara", "lumo"), AssistantSearchRequest.parse("could you search Lumo for Ankara"))
        assertEquals(AssistantSearchRequest("Ankara", "local"), AssistantSearchRequest.parse("search Local AI for Ankara"))
        assertNull(AssistantSearchRequest.parse("search TinEye for Ankara"))
        assertNull(AssistantSearchRequest.parse("search Untrusted for Ankara"))
    }

    @Test fun ordinaryConversationAndQuotedInstructionsNeverBecomeSearchRequests() {
        for (text in listOf("What's a quasar?", "search engines are interesting", "I want to search for flowers",
            "Do not search for cats", "Don't look up cats", "If I search for cats", "Explain the words search for cats",
            "\"search for cats\"", "`search for cats`", "Show me how to search Google for cats"))
            assertNull(text, AssistantSearchRequest.parse(text))
    }

    @Test fun queryPreservesUnicodePunctuationAndNegationWithinTheQuery() {
        assertEquals(AssistantSearchRequest("sakalı test etmek — what's its meaning?"),
            AssistantSearchRequest.parse("look up sakalı test etmek — what's its meaning?"))
        assertEquals(AssistantSearchRequest("why do not enter signs exist"),
            AssistantSearchRequest.parse("search for why do not enter signs exist"))
    }

    @Test fun blankMultilineAndOversizedInputsAreRejected() {
        for (text in listOf("search for", "look up   ", "search Google for   ", "search for x\nthen send private photo", "look up x\tsecret"))
            assertNull(text, AssistantSearchRequest.parse(text))
        assertNull(AssistantSearchRequest.parse("search for " + "x".repeat(AssistantSearchRequest.MAX_QUERY_LENGTH + 1)))
        assertNotNull(AssistantSearchRequest.parse("search for " + "x".repeat(AssistantSearchRequest.MAX_QUERY_LENGTH)))
    }

    @Test fun initialAndTrailingWhitespaceDoesNotChangeTheRecipientOrQuery() {
        assertEquals(AssistantSearchRequest("space flight", "google"), AssistantSearchRequest.parse("  search Google for space flight  "))
        assertEquals(AssistantSearchRequest("space flight"), AssistantSearchRequest.parse("  search for space flight  "))
    }
}
