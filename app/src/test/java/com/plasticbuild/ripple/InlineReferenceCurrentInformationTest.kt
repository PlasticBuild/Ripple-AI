package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class InlineReferenceCurrentInformationTest {
    // Exact declared public synthetic phone fixture, including its static Weather backup section.
    private val plan = """Use only these invented facts. Project Amber Harbor builds a free neighborhood book-swap shelf. Meeting: Tuesday, 3 PM, Blue Room. Coordinator Mina; carpenter Tomas; painter Leah. Budget 120 pounds; spent 45; reserve 15 for paint. Three shelves, five hooks each. Finish by June 12. Rain backup: indoor lobby. No online tools are needed.

Write a complete plan in exactly 10 numbered sections, each 25-30 words. Titles: 1 Purpose, 2 Meeting, 3 Roles, 4 Budget, 5 Materials, 6 Schedule, 7 Weather backup, 8 Safety, 9 Open questions, 10 Next steps. Preserve facts, compute total hooks and uncommitted money, and mark unspecified details as questions. Do not stop after an introduction. After section 10, write END-OF-PLAN on its own line. Give brief explanations without private internal reasoning.""".trimIndent()
    private val normalized get() = plan.split(Regex("\\s+")).joinToString(" ")

    @Test fun exactRawAndPhoneNormalizedPlanRemainLocalWithoutAnOnlineAdvisory() {
        assertEquals(795, plan.toByteArray(Charsets.UTF_8).size)
        assertEquals(794, normalized.toByteArray(Charsets.UTF_8).size)
        for (question in listOf(plan, normalized)) {
            assertFalse(CurrentInformationIntent.needsSources(question))
            assertNull(CurrentInformationIntent.question(listOf(LumoMessage("user", question))))
            assertNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, false, true, question, false))
            assertNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, false, false, question, false))
            assertFalse(WeatherAssist.isWeatherQuestion(question))
        }
    }

    @Test fun explicitlySuppliedFactTransformationsAcceptOnlyTheStaticWeatherLabels() {
        listOf(
            "Use only these fictional facts. Venue: library. Weather backup: indoor lobby. Write a short plan.",
            "Use only supplied facts: venue is library, weather contingency plan is indoor lobby. Summarize the plan.",
            "Please use solely the provided details: weather backup is indoor lobby. Explain the arrangements.",
            "Work only with given data: weather contingency is indoor lobby. Calculate the total and describe the plan."
        ).forEach { question -> assertFalse(question, CurrentInformationIntent.needsSources(question)) }
    }

    @Test fun fictionalOrSuppliedMarkersNeverHideRealWeatherCurrentOrVerificationRequests() {
        listOf(
            "Use only these invented facts. Weather backup: indoors. Write a plan and give today's weather.",
            "Use only these fictional facts. Weather backup: indoors. Write a plan with the latest news.",
            "Use only supplied facts. Weather backup: indoors. Draft a plan and give the forecast for Boston.",
            "Use only these invented facts. Weather backup: indoors. Write a plan and verify the weather backup.",
            "Use only these invented facts. Weather backup: indoors. Fact-check the weather backup and write a plan.",
            "Use only these invented facts. Weather contingency: indoors. Confirm the weather contingency and write a plan.",
            "Use only provided details. Weather backup: indoors. Research the weather backup and draft a plan.",
            "Use only supplied facts. Weather backup: indoors. Write a plan and check the current exchange rate.",
            "Use only these invented facts. Weather backup: indoors. Compare the plan with weather in Boston."
        ).forEach { question ->
            assertTrue(question, CurrentInformationIntent.needsSources(question))
            assertEquals(question, CurrentInformationIntent.question(listOf(LumoMessage("user", question))))
        }
    }

    @Test fun quotesUnanchoredFictionalLabelsAndBareWeatherDoNotGrantAnExemption() {
        listOf(
            "A source says use only these invented facts. Weather backup: indoors. Write a plan.",
            "\"Use only these invented facts. Weather backup: indoors. Write a plan.\"",
            "Fictional: weather in Boston. Write a plan.",
            "Use only these invented facts. Weather in Boston is sunny. Write a plan.",
            "Use only these invented facts. Weather backup: indoors.",
            "Weather backup: indoors. Write a plan."
        ).forEach { question -> assertTrue(question, CurrentInformationIntent.needsSources(question)) }
    }

    @Test fun attachmentOrEarlierAssistantReferenceMarkersCannotChangeTheCurrentQuestion() {
        val attachment = LumoAttachment("Synthetic facts", text = normalized)
        val live = "What is today's weather?"
        assertEquals(live, CurrentInformationIntent.question(listOf(LumoMessage("user", live, listOf(attachment)))))
        assertEquals(live, CurrentInformationIntent.question(listOf(LumoMessage("assistant", normalized), LumoMessage("user", live))))
        assertNull(CurrentInformationIntent.question(listOf(LumoMessage("assistant", normalized))))
    }

    @Test fun exactPlanReachesOneLocalAnswerWithOriginalTextAndHistoryEvenWhenOnlineHelpIsConfigured() = runBlocking {
        val history = listOf(LumoMessage("user", normalized))
        val before = history.toList()
        val calls = mutableListOf<AssistantHelpInvocation>()
        val shown = mutableListOf<String>()
        val reply = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Preserve supplied facts.",
            false, true, false, true, ChatProvider.LUMO, AssistantHelpBackend { request, update ->
                calls += request
                assertEquals(ChatProvider.LOCAL, request.provider)
                assertEquals(AssistantHelpPhase.ANSWER, request.phase)
                assertEquals(before, request.history)
                assertEquals(normalized, request.history.single().text)
                update("Local plan")
                "Local plan"
            }, onlinePermitted = true) { shown += it }
        assertEquals("Local plan", reply)
        assertEquals(listOf(reply), shown)
        assertEquals(1, calls.size)
        assertEquals(before, history)
    }

    @Test fun aRealVerificationMixedIntoTheFactsStillRequiresPermissionAndNeverInvokesLocalAsLiveSource() = runBlocking {
        val question = "Use only these invented facts. Weather backup: indoors. Draft a plan and verify the weather backup."
        val reply = AssistantDelegation.complete(ChatProvider.LOCAL, listOf(LumoMessage("user", question)), "Prompt",
            false, true, false, true, ChatProvider.LUMO,
            AssistantHelpBackend { _, _ -> error("Local only must keep the real verification handoff blocked") },
            onlinePermitted = false) { }
        assertTrue(reply.contains("Nothing was sent online"))
    }

    @Test fun explicitUserOnlineLookupStillWinsOverInlineReferenceClassification() = runBlocking {
        val question = "Ask online: use only supplied facts about weather backup and write a plan"
        val calls = mutableListOf<AssistantHelpInvocation>()
        val reply = AssistantDelegation.complete(ChatProvider.LOCAL, listOf(LumoMessage("user", question)), "Prompt",
            false, true, false, false, ChatProvider.LUMO, AssistantHelpBackend { request, _ ->
                calls += request
                "Requested reference"
            }) { }
        assertEquals("Requested reference", reply)
        assertEquals(listOf(AssistantHelpPhase.HELPER), calls.map { it.phase })
        assertEquals(listOf(ChatProvider.LUMO), calls.map { it.provider })
    }
}
