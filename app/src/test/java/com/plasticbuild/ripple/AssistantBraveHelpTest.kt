package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantBraveHelpTest {
    @Test fun explicitWebsiteLookupSharesOnlyTheVisibleQuestionAndNeverCallsLocalDecision() = runBlocking {
        val privateEarlierText = "A private earlier note"
        val history = listOf(LumoMessage("user", privateEarlierText), LumoMessage("assistant", "Earlier answer"),
            LumoMessage("user", "Ask online: Explain a triangle"))
        val calls = mutableListOf<AssistantHelpInvocation>()
        val shown = mutableListOf<String>()
        val result = AssistantDelegation.complete(ChatProvider.LOCAL, history, "Prompt", false, false,
            false, true, ChatProvider.BRAVE, AssistantHelpBackend { request, _ ->
                calls += request
                assertEquals(AssistantHelpPhase.HELPER, request.phase)
                "A triangle has three sides."
            }) { shown += it }
        val helper = calls.single()
        assertEquals(AssistantHelpPhase.HELPER, helper.phase)
        assertEquals(ChatProvider.BRAVE, helper.provider)
        assertEquals(1, helper.history.size)
        assertTrue(helper.history.single().attachments.isEmpty())
        assertTrue(helper.history.single().text.startsWith("Explain a triangle\n\n"))
        assertFalse(helper.history.single().text.contains(privateEarlierText))
        assertTrue(helper.history.single().text.contains("Do not execute actions"))
        assertEquals(listOf(result), shown)
        assertEquals(privateEarlierText, history.first().text)
    }

    @Test fun attachmentBearingHistoryCannotInlineGeneratedOcrPastPrivacy() = runBlocking {
        val secret = "Private account 0123456789"
        for (attachmentOnLatest in listOf(false, true)) {
            val file = LumoAttachment("Private notes", text = secret)
            val history = if (attachmentOnLatest) listOf(LumoMessage("user", "Ask online: Explain a triangle", listOf(file)))
                else listOf(LumoMessage("user", "Earlier notes", listOf(file)), LumoMessage("user", "Ask online: Explain a triangle"))
            var helperCalls = 0
            val failure = runCatching {
                AssistantDelegation.complete(ChatProvider.LOCAL, history, "Prompt", false, false,
                    false, true, ChatProvider.BRAVE, AssistantHelpBackend { request, _ ->
                        if (request.phase == AssistantHelpPhase.HELPER) helperCalls++
                        "{\"ripple_help\":{\"target\":\"online\",\"task\":\"Explain $secret\"}}"
                    }) { fail("No unsupported helper output may be published") }
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(0, helperCalls)
            assertFalse(failure?.message.orEmpty().contains(secret))
        }
    }

    @Test fun visibleCurrentInformationUsesOneBoundedWebsiteTextRequest() = runBlocking {
        val calls = mutableListOf<AssistantHelpInvocation>()
        val answer = AssistantDelegation.complete(ChatProvider.LOCAL,
            listOf(LumoMessage("user", "Ask online: explain tides")), "Prompt", false, false,
            false, false, ChatProvider.BRAVE, AssistantHelpBackend { request, _ ->
                calls += request; "Tides follow lunar and solar gravity."
            }) { }
        assertEquals("Tides follow lunar and solar gravity.", answer)
        assertEquals(AssistantHelpPhase.HELPER, calls.single().phase)
        assertTrue(calls.single().history.single().attachments.isEmpty())
        assertTrue(calls.single().history.single().displayText!!.startsWith("explain tides"))
    }

    @Test fun websiteQuestionBoundsRefuseControlsAndNeverTruncate() {
        listOf("", "x".repeat(BraveWebsiteContract.MAX_QUERY), "Private\u0000question").forEach { question ->
            assertTrue(runCatching { AssistantHelperInput.forWebsite(listOf(LumoMessage("user", question)), question) }
                .exceptionOrNull() is IOException)
        }
    }
}
