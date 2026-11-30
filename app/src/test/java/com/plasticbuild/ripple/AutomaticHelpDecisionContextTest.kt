package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AutomaticHelpDecisionContextTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val clock = Clock.fixed(Instant.parse("2026-10-11T12:00:00Z"), ZoneId.of("UTC"))
    @Before fun clear() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    private fun scope(invocation: AssistantHelpInvocation) = AutomaticHelpDecisionPolicy.forRouting(
        AutomaticTaskScope.fromHistory(AutomaticModelMode.AUTOMATIC, when (invocation.phase) {
            AssistantHelpPhase.ANSWER -> AutomaticRequestRole.PRIMARY_ANSWER
            AssistantHelpPhase.DECISION -> AutomaticRequestRole.INTERNAL_DECISION
            AssistantHelpPhase.HELPER -> AutomaticRequestRole.HELPER
            AssistantHelpPhase.FINAL -> AutomaticRequestRole.FINAL_ANSWER
        }, true, true, invocation.visualSearch, invocation.history), ChatProvider.LOCAL,
        invocation.provider, invocation.phase)

    @Test fun ordinaryQuestionsHaveTheSameCompactDecisionAndAnswerReminderWithoutChangingHistoryOrUserRules() = runBlocking {
        val userRules = "My exact rules: keep spelling in Türkçe."
        assertTrue(AssistantPromptSettings.save(app, AssistantPromptContext.CHAT, ChatProvider.LOCAL, userRules))
        val prefs = app.getSharedPreferences("circle_custom", 0).all.toMap()
        listOf("how do you eat a apple", "tell me about war of 1812", "too screen").forEach { question ->
            val history = listOf(LumoMessage("assistant", "Previous visible answer."), LumoMessage("user", question))
            val original = history.toList()
            val decision = ChatProviders.localTurnReminder(app, ChatProvider.LOCAL, history, true, true, clock)
            val answer = ChatProviders.localTurnReminder(app, ChatProvider.LOCAL, history, true, false, clock)
            assertEquals(answer, decision)
            assertFalse(decision.contains(LocalAssistantCapabilities.REMINDER_MARKER))
            assertFalse(decision.contains("Device clock reference"))
            val native = LocalChatInput.messages(history, userRules, decision)
            assertEquals(history.first().text, native.first().text)
            assertEquals(question, native.last().text)
            assertEquals(original, history)
        }
        assertEquals(userRules, AssistantPromptSettings.get(app, AssistantPromptContext.CHAT, ChatProvider.LOCAL))
        assertEquals(prefs, app.getSharedPreferences("circle_custom", 0).all)
    }

    @Test fun relevantToolQuestionsRetainContextAndPrivateOrOnlinePhasesStillReceiveNone() {
        val source = listOf(LumoMessage("user", "What tools can you use?"))
        val reminder = ChatProviders.localTurnReminder(app, ChatProvider.LOCAL, source, true, true, clock)
        assertTrue(reminder.contains(LocalAssistantCapabilities.REMINDER_MARKER))
        val unreadable = object : Clock() {
            override fun instant(): Instant = error("Excluded request must not read a clock")
            override fun getZone(): ZoneId = error("Excluded request must not read a timezone")
            override fun withZone(zone: ZoneId): Clock = this
        }
        assertEquals("", ChatProviders.localTurnReminder(app, ChatProvider.LOCAL, source, false, true, unreadable))
        assertEquals("", ChatProviders.localTurnReminder(app, ChatProvider.LUMO, source, true, true, unreadable))
    }

    @Test fun ordinaryLocalAnswerAdmitsOneTaskingPrepassAndStreamsWithOriginalQuestionAndSystemRules() = runBlocking {
        val history = listOf(LumoMessage("user", "how do you eat a apple"))
        val original = history.toList()
        val rules = "Preserve my exact instructions."
        val calls = mutableListOf<AssistantHelpInvocation>()
        val routed = mutableListOf<AssistantHelpPhase>()
        val shown = mutableListOf<String>()
        val answer = "Wash it, then cut it into slices if you prefer."
        val result = AssistantDelegation.complete(ChatProvider.LOCAL, history, rules, false, false,
            false, true, ChatProvider.LUMO, AssistantHelpBackend { invocation, update ->
                calls += invocation
                if (scope(invocation).role == AutomaticRequestRole.PRIMARY_ANSWER) routed += invocation.phase
                assertEquals(AssistantHelpPhase.ANSWER, invocation.phase)
                update("Wash it,")
                update(answer)
                answer
            }) { shown += it }
        assertEquals(listOf(AssistantHelpPhase.ANSWER), routed)
        val call = calls.single()
        assertEquals(ChatProvider.LOCAL, call.provider)
        assertSame(history, call.history)
        assertEquals(history.single().text, call.history.single().text)
        assertEquals(rules, call.systemPrompt)
        assertFalse(call.personalize)
        assertFalse(call.visualSearch)
        assertEquals(original, history)
        assertEquals(answer, result)
        assertEquals(listOf("Wash it,", answer), shown)
        assertTrue(shown.none { it.contains("ripple_help") || it.contains("Assistant reference") })
    }

    @Test fun ordinaryLocalAnswerFinishesWithoutAHelperOrSecondTaskerPass() = runBlocking {
        val phases = mutableListOf<AssistantHelpPhase>()
        val result = AssistantDelegation.complete(ChatProvider.LOCAL, listOf(LumoMessage("user", "Explain an apple")),
            "My instructions", false, false, false, true, ChatProvider.LUMO, AssistantHelpBackend { invocation, _ ->
                assertEquals(AutomaticRequestRole.PRIMARY_ANSWER, scope(invocation).role)
                phases += invocation.phase
                "An apple is an edible fruit."
            }) { }
        assertEquals("An apple is an edible fruit.", result)
        assertEquals(listOf(AssistantHelpPhase.ANSWER), phases)
    }
}
