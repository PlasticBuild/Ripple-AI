package com.plasticbuild.ripple

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowNetworkInfo
import java.io.IOException
import java.time.Duration

/** Real online-tasking admission with a fake classifier transport; no model, credentials or server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class AutomaticOnlineTaskingIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val question = "Compare two synthetic approaches to a short planning problem"
    @Before fun prepare() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        runBlocking { ProviderRegistry.refresh(app) }
        val manager = app.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val connected = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true)
        shadowOf(manager).setActiveNetworkInfo(connected)
        val caps = NetworkCapabilities(); shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork, caps)
    }
    private fun select(id: String) = AutomaticTaskingAiPreferences.setSelection(app,
        AutomaticTaskingAi.Online(id), ProviderRegistry.records.value)
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val parent = SupervisorJob(); val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(10_000) {
            while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            work.await()
        } } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Test fun localDefaultDoesNotConsultAnOnlineApproverOrTransport() = onMain {
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val result = AutomaticOnlineTasking.request(app, question,
            authorize = { _, _ -> error("Default is local") }, transport = { _, _, _ -> error("Default is local") })
        assertNull(result); assertEquals(before, app.getSharedPreferences("circle_custom", 0).all)
    }

    @Test fun everyOnlineClassificationNeedsFreshApprovalAndSendsOnlyExactClassifierText() = onMain {
        select("lumo")
        AssistantHelpSettings.setAskBeforeOnline(app, false) // Saved helper grants are deliberately irrelevant.
        var approvals = 0; var transports = 0
        repeat(2) {
            val raw = AutomaticOnlineTasking.request(app, question, authorize = { record, preview ->
                approvals++; assertEquals("lumo", record.id)
                assertTrue(preview.contains(LocalTaskRouter.SYSTEM)); assertTrue(preview.contains(question))
                assertTrue(preview.contains("once")); true
            }, transport = { record, system, user ->
                transports++; assertEquals("lumo", record.id)
                assertEquals(LocalTaskRouter.SYSTEM, system); assertEquals(question, user)
                "COMPLEX|NONE"
            })
            assertEquals("COMPLEX|NONE", raw)
        }
        assertEquals(2, approvals); assertEquals(2, transports)
    }

    @Test fun declinedOrHeadlessRequestDoesNotFallbackOrSend() = onMain {
        select("lumo")
        val transport: suspend (ProviderRecord, String, String) -> String = { _, _, _ -> error("Unapproved classifier must not run") }
        assertNull(AutomaticOnlineTasking.request(app, question, null, transport))
        assertNull(AutomaticOnlineTasking.request(app, question, { _, _ -> false }, transport))
        assertEquals(AutomaticTaskingAi.Online("lumo"), AutomaticTaskingAiPreferences.selection(app))
    }

    @Test fun localOnlyGhostAndDisabledTaskingNeverAskForOnlineClassification() = onMain {
        select("lumo")
        val approval: suspend (ProviderRecord, String) -> Boolean = { _, _ -> error("Private or disabled route must stop before consent") }
        val transport: suspend (ProviderRecord, String, String) -> String = { _, _, _ -> error("Private or disabled route must not send") }
        ChatRoutingSettings.setLocalOnly(app, true)
        assertNull(AutomaticOnlineTasking.request(app, question, approval, transport))
        ChatRoutingSettings.setLocalOnly(app, false)
        GhostOnlinePolicy.run(true, authorizeSearch = { error("No Ghost search grant should be requested") }) {
            assertNull(AutomaticOnlineTasking.request(app, question, approval, transport))
        }
        LocalAutomaticTaskingPreferences.setEnabled(app, false)
        assertNull(AutomaticOnlineTasking.request(app, question, approval, transport))
    }

    @Test fun selectorOrModelChangeDuringApprovalInvalidatesThePendingSend() = onMain {
        select("lumo")
        val transport: suspend (ProviderRecord, String, String) -> String = { _, _, _ -> error("Changed approval must not send") }
        val changedSelection = runCatching { AutomaticOnlineTasking.request(app, question, { _, _ ->
            AutomaticTaskingAiPreferences.setSelection(app, AutomaticTaskingAi.LocalFast, ProviderRegistry.records.value); true
        }, transport) }
        assertTrue(changedSelection.exceptionOrNull() is CancellationException)
        select("lumo")
        LumoModelSettings.set(app, LumoModel.LITE)
        val changedModel = runCatching { AutomaticOnlineTasking.request(app, question, { _, _ ->
            LumoModelSettings.set(app, LumoModel.MAX); true
        }, transport) }
        assertTrue(changedModel.exceptionOrNull() is CancellationException)
    }

    @Test fun cancellationWhileConsentIsPendingNeverReachesClassifierTransport() = onMain {
        select("lumo")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Boolean>()
        var sends = 0
        val request = async(start = CoroutineStart.UNDISPATCHED) { AutomaticOnlineTasking.request(app, question,
            authorize = { _, _ -> entered.complete(Unit); release.await() },
            transport = { _, _, _ -> sends++; "SIMPLE|NONE" }) }
        entered.await(); request.cancelAndJoin(); release.complete(true)
        assertTrue(request.isCancelled); assertEquals(0, sends)
    }

    @Test fun boundedFailureDoesNotSelectAnotherProviderAndOversizedReplyIsDiscarded() = onMain {
        select("lumo")
        var calls = 0
        assertNull(AutomaticOnlineTasking.request(app, question, { _, _ -> true }, { _, _, _ -> calls++; throw IOException("Synthetic offline failure") }))
        assertNull(AutomaticOnlineTasking.request(app, question, { _, _ -> true }, { _, _, _ -> calls++; "x".repeat(257) }))
        assertEquals(2, calls); assertEquals(AutomaticTaskingAi.Online("lumo"), AutomaticTaskingAiPreferences.selection(app))
    }

    @Test fun braveTaskingUsesExplicitClassifierPreviewWithoutHistoryToolsOrEditablePrompt() = onMain {
        select(ChatProvider.BRAVE.key)
        BraveWebsitePromptSettings.set(app, "EDITABLE_TOOL_PROMPT_MUST_STAY_OUT_OF_TASKING")
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
            withContext(broker.requests) { AutomaticOnlineTasking.request(app, question,
                authorize = { _, _ -> error("Brave uses its exact website preview") },
                transport = { _, _, _ -> error("Brave must not use an API or local classifier") }) }
        } }
        try {
            withTimeout(5_000) { while (broker.pending == null && !result.isCompleted) delay(1) }
            val pending = requireNotNull(broker.pending)
            assertEquals(BraveWebsitePurpose.TASKING, pending.purpose)
            assertTrue(pending.history.isEmpty()); assertTrue(pending.tools.isEmpty()); assertNull(pending.prompt)
            val preview = broker.preview(pending, false)
            assertTrue(preview.contains(LocalTaskRouter.SYSTEM)); assertTrue(preview.contains(question))
            assertFalse(preview.contains("EDITABLE_TOOL_PROMPT_MUST_STAY_OUT_OF_TASKING"))
            broker.approve(pending, false)
            broker.accept(pending, BraveWebsiteReply("COMPLEX|NONE", emptyList()))
            assertEquals("COMPLEX|NONE", result.await().getOrThrow())
            assertNull(broker.toolProposal); assertFalse(BrowserPrivacy.isSessionActive(pending.sessionId))
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun actualConversationTaskingConsentIgnoresSavedHelperGrantsAndCannotBecomePermanent() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, _ -> error("Consent does not invoke inference") })
        val description = "Synthetic classifier preview for this exact request"
        try {
            assertTrue(owner.requestOnlineConsent(ChatProvider.LUMO))
            for (persistent in listOf(OnlineHelpApproval.ALWAYS, OnlineHelpApproval.CONVERSATION)) {
                val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                    owner.requestOnlineConsent(ChatProvider.LUMO, taskingDescription = description)
                }
                assertEquals(description, owner.onlineConsentTasking)
                assertNotNull(owner.onlineConsentToken)
                owner.approveOnlineHelp(persistent)
                assertFalse(waiting.await())
            }
            val once = async(start = CoroutineStart.UNDISPATCHED) {
                owner.requestOnlineConsent(ChatProvider.LUMO, taskingDescription = description)
            }
            val previous = requireNotNull(owner.onlineConsentToken)
            owner.approveOnlineOnce(true, previous); assertTrue(once.await())
            val next = async(start = CoroutineStart.UNDISPATCHED) {
                owner.requestOnlineConsent(ChatProvider.LUMO, taskingDescription = description)
            }
            val current = requireNotNull(owner.onlineConsentToken)
            assertNotEquals(previous, current)
            owner.approveOnlineOnce(true, previous)
            assertFalse(next.isCompleted); assertEquals(current, owner.onlineConsentToken)
            owner.approveOnlineOnce(false, current); assertFalse(next.await())
            assertFalse(AssistantHelpSettings.askBeforeOnline(app))
        } finally { owner.close() }
    }
}
