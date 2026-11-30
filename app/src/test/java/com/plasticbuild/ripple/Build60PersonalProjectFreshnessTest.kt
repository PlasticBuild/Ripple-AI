package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Personal recall routing only; no arithmetic answers, model replies, or saved-memory claims. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class Build60PersonalProjectFreshnessTest {
    @Test fun boundedPersonalProjectsAndPlansDoNotAdvertiseExternalFreshness() {
        val app = RuntimeEnvironment.getApplication()
        listOf(
            "What is my current workshop test project called, and how many hooks does it need in total?",
            "What is my current project called?", "Repeat our latest project name.",
            "Summarize my current plan.", "What is our recent workshop plan?",
            "Which tools did I include in my current personal test project?"
        ).forEach { question ->
            assertFalse(question, CurrentInformationIntent.needsSources(question))
            assertNull(question, CurrentInformationIntent.question(listOf(LumoMessage("user", question))))
            assertNull(question, ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, false, false, question, false))
        }
        val exact = "What is my current workshop test project called, and how many hooks does it need in total?"
        assertEquals("", LocalAssistantCapabilities.turnReminder(app, ChatProvider.LOCAL, exact))
    }

    @Test fun personalProjectPhraseCannotHideMixedWeatherStockCeoOrOtherLiveRequest() {
        listOf(
            "What is my current workshop test project called, and today's weather?",
            "Repeat my current project name and get stock prices.",
            "How much are the stocks for my current project worth?",
            "What is my current project, and who is the CEO of Apple?",
            "What is our latest plan, and who is the US president?",
            "Summarize my current plan and the latest news.",
            "What is the current workshop project announced by NASA?",
            "What is my current stock project worth?",
            "Who is my current CEO project leader?"
        ).forEach { question ->
            assertTrue(question, CurrentInformationIntent.needsSources(question))
            assertEquals(question, CurrentInformationIntent.question(listOf(LumoMessage("user", question))))
        }
    }

    @Test fun projectRecallReachesOrdinaryLocalAnswerWithUnchangedConversation() = runBlocking {
        val question = "What is my current workshop test project called, and how many hooks does it need in total?"
        val history = listOf(LumoMessage("user", "My project is named Violet Bench."),
            LumoMessage("assistant", "The project is Violet Bench."), LumoMessage("user", question))
        var calls = 0
        val answer = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Use supplied context.",
            false, false, false, false, ChatProvider.LUMO, AssistantHelpBackend { invocation, _ ->
                calls++
                assertEquals(ChatProvider.LOCAL, invocation.provider)
                assertEquals(AssistantHelpPhase.ANSWER, invocation.phase)
                assertEquals(history, invocation.history)
                "Controlled routing-only response."
            }, onlinePermitted = false) { }
        assertEquals(1, calls)
        assertEquals("Controlled routing-only response.", answer)
        assertEquals(question, history.last().text)
    }
}
