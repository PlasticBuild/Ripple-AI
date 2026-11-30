package com.plasticbuild.ripple

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo
import java.io.IOException

/** Executes the native destination boundary with a fake visible-page capability, never a browser/API. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BraveWebsiteNativeIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun prepare() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        val manager = app.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val connected = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true)
        shadowOf(manager).setActiveNetworkInfo(connected)
        val caps = NetworkCapabilities()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork, caps)
        runBlocking { ProviderRegistry.refresh(app) }
    }
    private fun reply(text: String = "Synthetic visible answer") = BraveWebsiteReply(text,
        listOf(BraveWebsiteCitation("Synthetic source", "https://example.org/reference")))

    @Test fun actualProviderDispatchSendsOnlyVisibleTranscriptAndReturnsCleanAnswerWithSources() = runBlocking {
        var calls = 0
        val updates = mutableListOf<String>()
        val statuses = mutableListOf<String?>()
        val original = LumoAttachment("synthetic-private.txt", text = "ORIGINAL_ATTACHMENT_SECRET")
        val history = listOf(
            LumoMessage("system", "HIDDEN_SYSTEM_SECRET", displayText = null),
            LumoMessage("user", "INTERNAL_RAW_USER_SECRET", listOf(original), displayText = "Visible prior question"),
            LumoMessage("assistant", "INTERNAL_RAW_REPLY_SECRET", displayText = "Visible prior reply"),
            LumoMessage("assistant", "HIDDEN_TOOL_SECRET", displayText = null),
            LumoMessage("assistant", "AUTOMATIC_SUMMARY_SECRET", id = "summary-synthetic"),
            LumoMessage("user", "INTERNAL_LATEST_SECRET", displayText = "Visible latest question"))
        val transport = BraveWebsiteRequests { query, visible, purpose, recheck ->
            calls++; recheck()
            assertEquals("Visible latest question", query)
            assertEquals(BraveWebsitePurpose.ANSWER, purpose)
            assertEquals(listOf(BraveVisibleMessage("user", "Visible prior question", true),
                BraveVisibleMessage("assistant", "Visible prior reply")), visible)
            reply()
        }
        val answer = withContext(transport) {
            ChatProviders.complete(ChatProvider.BRAVE, app, history, "APP_SYSTEM_PROMPT_SECRET",
                visualSearchPrompt = false, status = { statuses += it }, update = { updates += it })
        }
        assertEquals(1, calls); assertEquals(listOf(answer), updates)
        assertTrue(answer.startsWith("Synthetic visible answer")); assertTrue(answer.contains("https://example.org/reference"))
        assertFalse(answer.contains("SECRET")); assertFalse(answer.contains("<html"))
        assertEquals(BraveWebsiteProgressPhase.PREPARING.message, statuses.first()); assertNull(statuses.last())
        assertSame(original, history[1].attachments.single())
    }

    @Test fun attachmentAndHiddenLatestTurnFailBeforeTransport() = runBlocking {
        var calls = 0
        val transport = BraveWebsiteRequests { _, _, _, _ -> calls++; error("Must fail before website transport") }
        withContext(transport) {
            val attachment = LumoAttachment("synthetic.txt", text = "Private attachment reference")
            val withFile = runCatching { BraveWebsiteNative.complete(app,
                listOf(LumoMessage("user", "Question", listOf(attachment))), BraveWebsitePurpose.ANSWER, {}, null, {}) }
            assertTrue(withFile.exceptionOrNull() is IOException)
            val hidden = runCatching { BraveWebsiteNative.complete(app,
                listOf(LumoMessage("user", "Hidden task instructions", displayText = null)), BraveWebsitePurpose.ANSWER, {}, null, {}) }
            assertTrue(hidden.exceptionOrNull() is IOException)
        }
        assertEquals(0, calls)
    }

    @Test fun headlessOnlineCallerCannotInventConversationCapability() = runBlocking {
        val result = runCatching { BraveWebsiteNative.complete(app, listOf(LumoMessage("user", "Synthetic question")),
            BraveWebsitePurpose.ANSWER, {}, null, {}) }
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test fun localOnlyAndUnrelatedPrimarySendCannotAuthorizeBraveOrTranslation() = runBlocking {
        ChatRoutingSettings.setLocalOnly(app, true)
        var calls = 0
        val transport = BraveWebsiteRequests { _, _, _, _ -> calls++; reply() }
        withContext(transport) {
            for (approval in listOf(null, ChatRoutingSettings.ExplicitSend.forProvider(ChatProvider.LUMO))) {
                val result = runCatching { BraveWebsiteNative.complete(app, listOf(LumoMessage("user", "Synthetic question")),
                    BraveWebsitePurpose.ANSWER, {}, approval, {}) }
                assertTrue(result.exceptionOrNull() is IOException)
            }
            BraveWebsiteSettings.setUseForTranslation(app, true)
            val translation = runCatching { ChatProviders.complete(ChatProvider.LOCAL, app,
                listOf(LumoMessage("user", "Translate hello to French")), "Private system instructions", false,
                explicitSend = ChatRoutingSettings.ExplicitSend.forProvider(ChatProvider.LOCAL), update = {}) }
            assertTrue(translation.exceptionOrNull() is IOException)
        }
        assertEquals(0, calls)
    }

    @Test fun policyRevocationDuringTransportPreventsNativePublicationAndClearsStatus() = runBlocking {
        var updates = 0
        val statuses = mutableListOf<String?>()
        val transport = BraveWebsiteRequests { _, _, _, _ -> ChatRoutingSettings.setLocalOnly(app, true); reply() }
        val result = withContext(transport) { runCatching { BraveWebsiteNative.complete(app,
            listOf(LumoMessage("user", "Synthetic question")), BraveWebsitePurpose.ANSWER,
            { statuses += it }, null, { updates++ }) } }
        assertTrue(result.exceptionOrNull() is IOException); assertEquals(0, updates); assertNull(statuses.last())
    }

    @Test fun pageToolProposalBecomesHonestReceiptAndNeverAnExecutedTool() = runBlocking {
        val raw = """{"ripple_tool":{"name":"text","arguments":{"request":"uppercase synthetic text"}}}"""
        val transport = BraveWebsiteRequests { _, _, _, _ -> reply(raw) }
        var published: String? = null
        val answer = withContext(transport) { BraveWebsiteNative.complete(app,
            listOf(LumoMessage("user", "Suggest a synthetic text operation")), BraveWebsitePurpose.ANSWER,
            {}, null, { published = it }) }
        assertEquals(answer, published)
        assertTrue(answer.contains("proposed a text operation")); assertTrue(answer.contains("nothing has run"))
        assertFalse(answer.contains("ripple_tool"))
        val proposal = requireNotNull(BraveWebsiteToolRequests.parse(raw))
        assertFalse("Disabled local utilities must still be rejected at native review",
            BraveNativeToolReview.supported(app, proposal, emptyList()))
    }

    @Test fun equalButUnownedCaptureAttachmentCannotReachTheImageWebsiteTransport() = runBlocking {
        val original=LumoAttachment("Synthetic crop",images=listOf(LumoImage("NOT_DECODED")))
        val equalCopy=original.copy()
        assertEquals(original,equalCopy); assertNotSame(original,equalCopy)
        var calls=0
        val transport=BraveWebsiteImageRequests { _,_,_->calls++;error("Unowned crop must not reach a website") }
        val result=withContext(transport+BraveWebsiteCaptureImage(original)) { runCatching {
            BraveWebsiteNative.complete(app,listOf(LumoMessage("user","Explain crop",listOf(equalCopy))),
                BraveWebsitePurpose.ANSWER,{},null,{},onlineMediaMode=OnlineMediaMode.ERASE_METADATA)
        } }
        assertTrue(result.exceptionOrNull() is IOException); assertEquals(0,calls)
    }

    @Test fun ghostAndLocalDescriptionKeepEvenTheExactAuthorizedCropOutOfTheWebsiteTransport() = runBlocking {
        val original=LumoAttachment("Synthetic crop",images=listOf(LumoImage("NOT_DECODED")))
        var calls=0
        val transport=BraveWebsiteImageRequests { _,_,_->calls++;error("Photo must stay local") }
        withContext(transport+BraveWebsiteCaptureImage(original)) {
            val ghost=GhostOnlinePolicy.run(true,{error("Image upload must not ask for a text search grant")}) { runCatching {
                BraveWebsiteNative.complete(app,listOf(LumoMessage("user","Explain crop",listOf(original))),
                    BraveWebsitePurpose.ANSWER,{},null,{},onlineMediaMode=OnlineMediaMode.ERASE_METADATA)
            } }
            assertTrue(ghost.exceptionOrNull() is IOException)
            val local=runCatching { BraveWebsiteNative.complete(app,listOf(LumoMessage("user","Explain crop",listOf(original))),
                BraveWebsitePurpose.ANSWER,{},null,{},onlineMediaMode=OnlineMediaMode.LOCAL_DESCRIPTION) }
            assertTrue(local.exceptionOrNull() is IOException)
        }
        assertEquals(0,calls)
    }

}
