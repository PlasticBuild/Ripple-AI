package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class FusionScopeAdviceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom",0).edit().clear().commit() }

    @Test fun explicitResearchAndSynthesisTasksGetCautiousFitAdvice() {
        listOf("Conduct a systematic literature review of battery recycling studies",
            "Research this topic in depth with citations",
            "Compare these three attached reports and reconcile their findings",
            "Synthesize multiple long documents into one report",
            "Design an end-to-end architecture for this service",
            "Write a formal proof of the theorem").forEach { question ->
            val advice=ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL,true,false,question,false)
            assertNotNull(question,advice)
            assertTrue(advice!!.contains("may be better suited"))
            assertTrue(advice.contains("depending on its tools and context limit"))
            assertTrue(advice.contains("press Send"))
        }
    }

    @Test fun SmallTasksDefinitionsAndTransformsDoNotSuggestAnOnlineSwitch() {
        listOf("Hello", "What is 2+2?", "Explain a triangle", "Summarize this paragraph",
            "Compare cats and dogs", "Plan dinner", "Write a birthday message", "Translate this report into Turkish",
            "What is a systematic literature review?", "Define formal proof", "How does peer-reviewed research work?",
            "The phrase end-to-end architecture appears here", "Create a simple shopping list").forEach {
            assertNull(it,ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL,true,false,it,false))
        }
    }

    @Test fun ScopeAdviceIsFusionOnlyAndNeverTargetsAnAlreadyOnlineConversation() {
        val question="Compare three documents and synthesize their evidence"
        assertNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL,false,false,question,false))
        assertNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LUMO,true,false,question,false))
        assertNotNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL,true,false,question,false))
    }

    @Test fun LocalOnlyRetainsAdviceButNoPermissionSettingsOrProviderChange() {
        ChatRoutingSettings.setLocalOnly(app,true)
        AssistantHelpSettings.setOnlineEnabled(app,true)
        app.getSharedPreferences("circle_custom",0).edit().putBoolean("local_ai_fusion",true).commit()
        val before=app.getSharedPreferences("circle_custom",0).all.toMap()
        val advice=ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL,true,true,"Research the evidence with citations",false)
        assertNotNull(advice);assertTrue(advice!!.contains("nothing is sent automatically"))
        assertFalse(ChatRoutingSettings.automaticOnlineHelp(app,ChatProvider.LOCAL))
        assertEquals(before,app.getSharedPreferences("circle_custom",0).all)
    }

    @Test fun ARecommendationNeverCreatesADelegationOrNetworkCall() = runBlocking {
        app.getSharedPreferences("circle_custom",0).edit().putBoolean("local_ai_fusion",true).commit()
        AssistantHelpSettings.setOnlineEnabled(app,true)
        val question="Compare several papers and synthesize their findings"
        assertNotNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL,true,false,question,false))
        val calls=mutableListOf<AssistantHelpInvocation>()
        val result=AssistantDelegation.complete(ChatProvider.LOCAL,listOf(LumoMessage("user",question)),"Prompt",
            false,false,false,ChatRoutingSettings.automaticOnlineHelp(app,ChatProvider.LOCAL),ChatProvider.LUMO,
            AssistantHelpBackend { request,_->calls+=request;"A local answer" }) { }
        assertEquals("A local answer",result)
        assertEquals(listOf(ChatProvider.LOCAL),calls.map { it.provider })
        // Ordinary local answers stay single-pass; advice cannot invoke an online helper.
        assertEquals(listOf(AssistantHelpPhase.ANSWER),calls.map { it.phase })
    }

    @Test fun CurrentFactsAndFailuresKeepTheirMoreSpecificAdvice() {
        val current=ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL,true,false,"Research today's weather with sources",false)
        assertTrue(current!!.contains("current sources"));assertTrue(current.contains("press Send"))
        val failed=ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL,true,true,"Compare three documents",true)
        assertTrue(failed!!.contains("Nothing is sent until you press Send"))
    }
}
