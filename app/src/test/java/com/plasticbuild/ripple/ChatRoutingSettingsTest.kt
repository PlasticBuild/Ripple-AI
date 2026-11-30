package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ChatRoutingSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun localOnlyIsOptInAndAllowsImportedLocalIdentity() {
        assertFalse(ChatRoutingSettings.localOnly(app))
        ChatRoutingSettings.setLocalOnly(app, true)
        ChatRoutingSettings.requireAllowed(app, ProviderRecord("custom_local", "Imported", ProviderKind.LOCAL))
        listOf(ProviderKind.LUMO, ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.CLAUDE, ProviderKind.OPENAI_COMPATIBLE).forEach { kind ->
            assertTrue(runCatching { ChatRoutingSettings.requireAllowed(app, ProviderRecord("custom_online", "Online", kind)) }.exceptionOrNull() is IOException)
        }
        assertTrue(ChatRoutingSettings.localOnly(app))
    }

    @Test fun builtinOnlineChatIsRejectedBeforeTransport() = runBlocking {
        ChatRoutingSettings.setLocalOnly(app, true)
        val failure = runCatching {
            ChatProviders.complete(ChatProvider.LUMO, app, listOf(LumoMessage("user", "Hello")), "Prompt", false) {
                fail("No online result can be delivered")
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(failure!!.message!!.startsWith("Local only is on"))
    }

    @Test fun fusionRespectsEnabledOnlineHelpAndLocalOnly() {
        AssistantHelpSettings.setOnlineEnabled(app, true)
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean("local_ai_fusion", true).commit()
        assertTrue(ChatRoutingSettings.automaticOnlineHelp(app, ChatProvider.LOCAL))
        assertTrue(AssistantHelpSettings.onlineEnabled(app))
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean("local_ai_fusion", false).commit()
        assertTrue(ChatRoutingSettings.automaticOnlineHelp(app, ChatProvider.LOCAL))
        ChatRoutingSettings.setLocalOnly(app, true)
        assertFalse(ChatRoutingSettings.automaticOnlineHelp(app, ChatProvider.LOCAL))
    }

    @Test fun literalOnlineCommandCannotOverrideLocalOnly() = runBlocking {
        val calls = mutableListOf<AssistantHelpInvocation>()
        AssistantDelegation.complete(ChatProvider.LOCAL, listOf(LumoMessage("user", "Ask online: What is today's weather?")),
            "Prompt", false, true, false, true, ChatProvider.LUMO,
            AssistantHelpBackend { request, _ -> calls += request; "Local answer" }, onlinePermitted = false) { }
        assertTrue(calls.isEmpty())
    }

    @Test fun explicitOnlineCommandWorksWithoutAutomaticPermissionWhenAllowed() = runBlocking {
        val calls = mutableListOf<AssistantHelpInvocation>()
        AssistantDelegation.complete(ChatProvider.LOCAL, listOf(LumoMessage("user", "Ask online: Explain this question")),
            "Prompt", false, true, false, false, ChatProvider.LUMO,
            AssistantHelpBackend { request, _ -> calls += request; if (request.phase == AssistantHelpPhase.HELPER) "Reference answer" else "Final answer" },
            onlinePermitted = true) { }
        assertEquals(listOf(ChatProvider.LUMO), calls.map { it.provider })
    }

    @Test fun localOnlyChangeCancelsWaitingPreparationBeforeAnotherDispatch() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val wait = CompletableDeferred<Unit>()
        var dispatched = false
        val job = async {
            AssistantHelpSettings.guard(app) { started.complete(Unit); wait.await(); dispatched = true }
        }
        started.await()
        ChatRoutingSettings.setLocalOnly(app, true)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(dispatched)
    }

    @Test fun pausedOrFailedOwnedDocumentRequestKeepsItsLocalRetryAdvice() {
        listOf(AssistantPdfTools.NAME, LocalPdfTool.NAME).forEach { tool ->
            listOf(RequestPhase.INTERRUPTED to ToolPhase.CANCELLED, RequestPhase.FAILED to ToolPhase.FAILED).forEach { (phase, terminal) ->
                val request = ChatRequestState(phase = phase, events = listOf(
                    ToolEvent(tool, ToolPhase.STARTED), ToolEvent(tool, terminal)))
                assertNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, true, true,
                    "Research today's weather with sources", true, request))
            }
        }
    }

    @Test fun ordinaryQuestionsAndCompletedOrAbsentDocumentRequestsKeepProviderAdvice() {
        val ordinaryFailure = ChatRequestState(phase = RequestPhase.FAILED,
            events = listOf(ToolEvent(ChatSearch.NAME, ToolPhase.FAILED)))
        assertNotNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, false, true,
            "Explain this question", true, ordinaryFailure))
        val completedDocument = ChatRequestState(phase = RequestPhase.COMPLETED,
            events = listOf(ToolEvent(AssistantPdfTools.NAME, ToolPhase.SUCCEEDED)))
        assertNotNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, false, false,
            "What is today's weather?", false, completedDocument))
        // The UI supplies no submitted request for a new draft or an older user turn.
        assertNotNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, false, false,
            "What is today's weather?", false, null))
        assertNotNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, true, false,
            "Research the evidence with citations", false, null))
    }

    @Test fun suggestionsCoverAllLocalProfilesAndLocalOnlyRequiresSend() {
        assertNotNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, true, false, "What is the latest news?", false))
        assertTrue(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, true, true, "latest news", true)!!.contains("press Send"))
        assertNotNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, false, false, "latest news", false))
        assertNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LOCAL, true, false, "Explain a triangle", false))
        assertNull(ChatRoutingSettings.onlineSuggestion(ChatProvider.LUMO, true, false, "latest news", true))
    }
}
