package com.plasticbuild.ripple

import android.net.ConnectivityManager
import android.os.Looper
import android.util.Base64
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.time.Duration

/** Actual policy, dispatch and outer conversation lifetime.
 * provider answers are synthetic and direct dispatch stops at the real offline guard.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class OnlineMediaTextOnlyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val plain get() = listOf(LumoMessage("user", "Say a short greeting."))
    private val photo get() = LumoAttachment("Synthetic photo", listOf(LumoImage(
        Base64.encodeToString(PhotoPrivacyFixtures.privateComment(), Base64.NO_WRAP))))

    @Before fun prepareSyntheticPolicy() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
        AssistantHelpSettings.setLocalEnabled(app, false)
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        assertEquals(false, DeviceConnectivity.read(app).internet)
    }

    @After fun releaseStoppedFixture() = runBlocking {
        // No model/JNI: restore the request gate after the explicit Stop fixture.
        LocalVisionRuntime.userRequest(app) { Unit }
    }

    @Test fun textOnlySavedDescriptionDispatchesOneAnswerWithoutConsentOrDescription(): Unit = runBlocking {
        OnlineMediaSettings.setAskEveryTime(app, true)
        val source = plain
        var asked = 0
        var described = 0
        val request = OnlineMediaRequest(app, authorize = { asked++; OnlineMediaMode.LOCAL_DESCRIPTION })
        val policy = OnlineMediaProcessing.helpPolicy(app, false, null, source)
        assertFalse(policy.allowLocalHelper)
        assertFalse(policy.requiresLocalRuntime)
        val phases = mutableListOf<AssistantHelpPhase>()
        val answer = AssistantDelegation.complete(ChatProvider.LUMO, source, "Original instructions.", false, false,
            policy.allowLocalHelper, false, ChatProvider.LUMO, AssistantHelpBackend { invocation, _ ->
                phases += invocation.phase
                val prepared = OnlineMediaProcessing.prepare(app, invocation.history, invocation.systemPrompt,
                    request.resolve(invocation.history), describe = { _, _ -> described++; error("No attachment needs describing") })
                assertEquals(invocation.history, prepared.history)
                assertEquals("Original instructions.", prepared.systemPrompt)
                val payload = LumoProtocol.payload(prepared.history, systemPrompt = prepared.systemPrompt, visualSearchPrompt = false)
                assertEquals("Say a short greeting.", payload.getJSONArray("messages").getJSONObject(1).getString("content"))
                "A synthetic greeting."
            }, update = {})
        assertEquals("A synthetic greeting.", answer)
        assertEquals(listOf(AssistantHelpPhase.ANSWER), phases)
        assertEquals(0, asked); assertEquals(0, described)
    }

    @Test fun actualProviderTextOnlyReachesOfflineGuardWithoutALocalTicket(): Unit = runBlocking {
        for (ask in listOf(false, true)) {
            OnlineMediaSettings.setAskEveryTime(app, ask)
            LocalVisionRuntime.stop(app)
            assertTrue(LocalVisionRuntime.paused.value)
            val failure = runCatching {
                ChatProviders.complete(ChatProvider.LUMO, app, plain, "Answer the greeting.", false, update = {})
            }.exceptionOrNull()
            assertTrue("Direct online text must reach the network boundary instead of requesting Local AI: $failure", failure is IOException)
            assertTrue(failure?.message.orEmpty().contains("needs an internet connection"))
            assertTrue(failure?.message.orEmpty().contains("Nothing was sent"))
            assertTrue("An online text request cannot clear Local AI Stop", LocalVisionRuntime.paused.value)
        }
    }

    @Test fun actualConversationTextOnlyDoesNotClearStopAndCompletesItsPreparedHistory() = runMainTest {
        OnlineMediaSettings.setAskEveryTime(app, true)
        LocalVisionRuntime.stop(app)
        var captured: List<LumoMessage>? = null
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LUMO,
            completion = ChatCompletionBackend { _, history, _, _, _ -> captured = history; "A synthetic greeting." })
        try {
            assertTrue(conversation.send("Say a short greeting."))
            withTimeout(5_000) { while (conversation.busy) delay(1) }
            assertNull(conversation.error)
            assertEquals("Say a short greeting.", captured?.single()?.text)
            assertTrue(captured?.single()?.attachments?.isEmpty() == true)
            assertEquals("A synthetic greeting.", conversation.messages.last().text)
            assertFalse(conversation.mediaConsentPending)
            assertTrue("The outer conversation lifetime cannot clear Local AI Stop for plain text", LocalVisionRuntime.paused.value)
        } finally { conversation.close() }
    }

    @Test fun currentAndEarlierPhotosStillUseLocalDescriptionOwnership(): Unit = runBlocking {
        for (source in listOf(listOf(LumoMessage("user", "Describe the photo.", listOf(photo))),
            listOf(LumoMessage("user", "Photo.", listOf(photo)), LumoMessage("assistant", "A photo."),
                LumoMessage("user", "Explain it further.")))) {
            val policy = OnlineMediaProcessing.helpPolicy(app, false, null, source)
            assertTrue(policy.allowLocalHelper); assertTrue(policy.requiresLocalRuntime)
            var described = 0
            val prepared = OnlineMediaProcessing.prepare(app, source, "Answer.", OnlineMediaMode.LOCAL_DESCRIPTION) { input, prompt ->
                described++
                assertTrue(input.any { it.attachments.any { attachment -> attachment.images.isNotEmpty() } })
                SnapshotContextInput(input.map { it.copy(attachments = emptyList()) }, prompt)
            }
            assertEquals(1, described)
            assertTrue(prepared.history.all { it.attachments.isEmpty() })
        }
    }

    @Test fun actualGhostPlainTextKeepsRequestPrivacyWithoutPhotoOrSearchConfirmation() = runMainTest {
        OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA)
        OnlineMediaSettings.setAskEveryTime(app, false)
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        var captured = false
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LUMO, ghost = true,
            completion = ChatCompletionBackend { _, history, _, _, _ ->
                assertTrue(GhostOnlinePolicy.active()); assertFalse(GhostOnlinePolicy.providerWebSearch(true))
                assertEquals("Say a short greeting.", history.single().text)
                captured = true; "A synthetic greeting."
            })
        try {
            assertTrue(conversation.send("Say a short greeting."))
            withTimeout(5_000) { while (conversation.busy) delay(1) }
            assertTrue(captured); assertNull(conversation.error)
            assertFalse(conversation.mediaConsentPending); assertNull(conversation.onlineConsentPending)
        } finally { conversation.close() }
    }

    @Test fun aDocumentAttachmentRetainsItsExistingDescriptionPath(): Unit = runBlocking {
        val source = listOf(LumoMessage("user", "Summarize this note.", listOf(LumoAttachment("note.txt", text = "A synthetic document."))))
        val policy = OnlineMediaProcessing.helpPolicy(app, false, null, source)
        assertTrue(policy.allowLocalHelper); assertTrue(policy.requiresLocalRuntime)
        var described = 0
        OnlineMediaProcessing.prepare(app, source, "Answer.", OnlineMediaMode.LOCAL_DESCRIPTION) { input, prompt ->
            described++
            assertEquals("A synthetic document.", input.single().attachments.single().text)
            SnapshotContextInput(input.map { it.copy(attachments = emptyList()) }, prompt)
        }
        assertEquals(1, described)
    }

    @Test fun explicitLocalHelpAndNativePrimaryKeepTheirOwnership(): Unit = runBlocking {
        AssistantHelpSettings.setLocalEnabled(app, true)
        val policy = OnlineMediaProcessing.helpPolicy(app, false, null, plain)
        assertTrue(policy.allowLocalHelper); assertTrue(policy.requiresLocalRuntime)
        val phases = mutableListOf<AssistantHelpPhase>()
        AssistantDelegation.complete(ChatProvider.LUMO, plain, "Answer.", false, false, policy.allowLocalHelper,
            false, ChatProvider.LUMO, AssistantHelpBackend { invocation, _ -> phases += invocation.phase; "A direct answer." }, update = {})
        assertEquals(listOf(AssistantHelpPhase.DECISION), phases)
        AssistantHelpSettings.setLocalEnabled(app, false)
        assertTrue(OnlineMediaProcessing.helpPolicy(app, true, OnlineMediaMode.ERASE_METADATA, plain).requiresLocalRuntime)
    }

    private fun runMainTest(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val pending = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(10_000) {
                while (!pending.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                    delay(5)
                }
            }
            pending.await()
        } finally { scope.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
}
