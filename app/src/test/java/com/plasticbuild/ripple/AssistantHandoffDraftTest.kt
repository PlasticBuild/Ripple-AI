package com.plasticbuild.ripple

import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantHandoffDraftTest {
    @Test fun typedCallbackAfterComposerClearsRetainsOnceThenClearsOnSuccess() {
        val state = AssistantHandoffDraft.capture("", "open Brave", false)
        assertEquals("open Brave", state.retained)
        assertEquals("", state.complete(state.retained))
    }

    @Test fun typedCallbackWithOriginalCommandDoesNotDuplicateOrRestoreItOnSuccess() {
        val state = AssistantHandoffDraft.capture(" open Brave ", "open Brave", false)
        assertEquals(" open Brave ", state.retained)
        assertEquals("", state.complete(state.retained))
    }

    @Test fun speechKeepsIndependentTypedDraftAfterSuccessfulHandoff() {
        val state = AssistantHandoffDraft.capture("My unfinished question", "open Brave", true)
        assertEquals("My unfinished question\nopen Brave", state.retained)
        assertEquals("My unfinished question", state.complete(state.retained))
    }

    @Test fun identicalSpokenAndTypedWordsDoNotEraseTheIndependentDraft() {
        val state = AssistantHandoffDraft.capture("open Brave", "open Brave", true)
        assertEquals("open Brave", state.retained)
        assertEquals("open Brave", state.complete(state.retained))
    }

    @Test fun laterEditsSurviveCompletionForBothInputSources() {
        listOf(false, true).forEach { fromSpeech ->
            val state = AssistantHandoffDraft.capture("", "open Brave", fromSpeech)
            assertEquals("A newer edit", state.complete("A newer edit"))
        }
    }
}
