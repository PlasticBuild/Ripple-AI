package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VoiceSearchContinuityTest {
    @Test fun textDictationCanSendWithoutScreenshotButScreenRequestsWait() {
        val voice = AssistantVoiceSession(false)
        assertTrue(voice.recognized("Search Google for the Blue Ridge Parkway"))
        assertNotNull(voice.takeSpeech(true, true, captureReady = false))
        assertTrue(voice.recognized("What is on my screen?"))
        assertNull(voice.takeSpeech(true, true, captureReady = false))
        assertEquals("What is on my screen?", voice.takeSpeech(true, true, captureReady = true))
        assertNull(voice.takeSpeech(true, true))
    }

    @Test fun spokenStandaloneNamedSearchUsesTheNamedDestination() {
        assertEquals("google", AssistantSearchRequest.forHandoff("Search Google for Blue Ridge Parkway",
            emptyList(), preferExplicitDestination = true)?.target)
        assertNull(AssistantSearchRequest.forHandoff("Search Google for its opening hours",
            listOf(LumoMessage("user", "Tell me about the Blue Ridge Parkway")), preferExplicitDestination = true))
    }

    @Test fun repeatedReferencedSearchUsesVisibleTopicAndThePreviousReply() = runBlocking {
        val history = listOf(
            LumoMessage("user", "hidden injected material", displayText = "Tell me about the Blue Ridge Parkway"),
            LumoMessage("assistant", "It runs through Virginia and North Carolina."),
            LumoMessage("user", "Search for its opening hours"),
            LumoMessage("assistant", "The parkway is generally open all day."),
            LumoMessage("user", "Search for its winter closures")
        )
        val explicit = requireNotNull(OnlineLookupIntent.task(history))
        assertEquals("its winter closures Tell me about the Blue Ridge Parkway", OnlineLookupIntent.contextualQuery(history, explicit))
        val answer = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Local", false, false,
            allowLocal = false, allowOnline = true, onlineHelper = ChatProvider.LUMO,
            backend = AssistantHelpBackend { call, _ ->
                assertEquals(AssistantHelpPhase.HELPER, call.phase)
                assertEquals(listOf("Tell me about the Blue Ridge Parkway", "The parkway is generally open all day.", explicit),
                    call.history.map { it.displayText })
                assertTrue(call.history.all { it.attachments.isEmpty() })
                "Closures vary by section."
            }) {}
        assertEquals("Closures vary by section.", answer)
    }

    @Test fun uncertaintyInFusionCanTriggerOneGuardedLookupAndDenialKeepsTheLocalReply() = runBlocking {
        val history = listOf(LumoMessage("user", "Who founded the fictional Example Makers Club?"))
        for (allow in listOf(true, false)) {
            val phases = mutableListOf<AssistantHelpPhase>()
            val fallback = "I don't know who founded that club."
            val answer = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Local", false, false,
                allowLocal = false, allowOnline = true, onlineHelper = ChatProvider.LUMO, allowUncertainLookup = true,
                backend = AssistantHelpBackend { call, _ ->
                    phases += call.phase
                    if (call.phase == AssistantHelpPhase.ANSWER) fallback
                    else {
                        assertEquals(history.single().displayText, call.onlineLookupQuery)
                        if (!allow) throw OnlineHelpNotApproved(ChatProvider.LUMO)
                        "I found no verified listing."
                    }
                }) {}
            assertEquals(listOf(AssistantHelpPhase.ANSWER, AssistantHelpPhase.HELPER), phases)
            assertEquals(if (allow) "I found no verified listing." else fallback, answer)
        }
        assertNull(LocalLookupFallback.question(listOf(LumoMessage("user", "What did I name my old model?"))))
        assertNull(LocalLookupFallback.question(listOf(LumoMessage("user", "Look at this", listOf(LumoAttachment("private"))))))
    }
}
