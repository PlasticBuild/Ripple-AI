package com.plasticbuild.ripple

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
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
import org.robolectric.shadows.ShadowNetworkInfo
import java.time.Duration

/** Real transfer and Send dispatch; the public page is never created and replies are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class BraveWebsiteTransferIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val opened = mutableListOf<String>()
    private val saved = mutableListOf<StoredLumoChat>()
    @Before fun prepare() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        runBlocking { ProviderRegistry.refresh(app) }
        LumoSupport.saveChat = { _, record -> saved += record }
        val manager = app.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val network = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true)
        shadowOf(manager).setActiveNetworkInfo(network)
        val caps = NetworkCapabilities(); shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork, caps)
    }
    @After fun cleanup() {
        opened.forEach(LumoSupport::closeAssistant)
        shadowOf(Looper.getMainLooper()).idle()
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
    }
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val parent = SupervisorJob(); val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(15_000) {
            while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            work.await()
        } } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun create() = LumoSupport.createAssistantSession(app).also(opened::add)
    private suspend fun transfer(url: String, keep: Boolean) = LumoSupport.transferAssistant(app, url, ChatProvider.BRAVE, keep).also(opened::add)
    private suspend fun waitUntil(condition: () -> Boolean) { withTimeout(5_000) { while (!condition()) delay(5) } }

    @Test fun continuedTransferKeepsHistoryDraftAndFilesUnsentEvenWithLocalOnly() = onMain {
        ChatRoutingSettings.setLocalOnly(app, true)
        val url = create(); val source = requireNotNull(LumoSupport.conversation(url))
        val history = listOf(LumoMessage("user", "Synthetic prior question"), LumoMessage("assistant", "Synthetic prior answer"))
        source.restore(history, "Synthetic unsent follow-up")
        val file = LumoAttachment("synthetic-reference.txt", text = "PRIVATE_REFERENCE_REMAINS_LOCAL")
        assertTrue(source.stageAttachment { file })
        val target = requireNotNull(LumoSupport.conversation(transfer(url, true)))
        assertEquals(ChatProvider.BRAVE, target.provider); assertEquals(history, target.messages.toList())
        assertEquals("Synthetic unsent follow-up", target.draft); assertSame(file, target.stagedAttachments.single())
        assertEquals(0, target.submitted); assertFalse(target.busy); assertNull(target.braveWebsite.pending)
        assertNull(target.braveWebsite.toolProposal); assertTrue(ChatRoutingSettings.localOnly(app))
        assertNull(LumoSupport.conversation(url)); assertTrue(saved.isNotEmpty())
    }

    @Test fun localToLumoToBraveTransferKeepsOriginalSourcesAndAttributesTheRealBraveReply() = onMain {
        val url = create(); val local = requireNotNull(LumoSupport.conversation(url))
        val localReply = LumoMessage("assistant", "Synthetic local reply", replySource =
            ReplySource("local", "Local AI", "qwen-4b.gguf", "Qwen3.5-4B"))
        local.restore(listOf(LumoMessage("user", "Synthetic initial topic"), localReply), "")
        val lumoUrl = LumoSupport.transferAssistant(app, url, ChatProvider.LUMO, true).also(opened::add)
        val lumo = requireNotNull(LumoSupport.conversation(lumoUrl))
        val lumoReply = LumoMessage("assistant", "Synthetic Lumo reply", replySource = ReplySource.lumo(LumoModel.MAX))
        lumo.messages.add(lumoReply)
        val brave = requireNotNull(LumoSupport.conversation(transfer(lumoUrl, true)))
        assertEquals(localReply, brave.messages.first { it.id == localReply.id })
        assertEquals(lumoReply, brave.messages.first { it.id == lumoReply.id })
        assertTrue(brave.send("Continue the synthetic topic"))
        waitUntil { brave.braveWebsite.pending != null || !brave.busy }
        val request = requireNotNull(brave.braveWebsite.pending)
        brave.braveWebsite.approve(request, false)
        brave.braveWebsite.accept(request, BraveWebsiteReply("Synthetic Brave reply", emptyList()))
        waitUntil { !brave.busy }
        assertNull(brave.error)
        assertEquals(listOf(localReply.replySource, lumoReply.replySource, ReplySource.BRAVE),
            brave.messages.filter { it.role == "assistant" }.map { it.replySource })
        assertTrue(saved.any { record -> record.messages.any { it.id == localReply.id && it.replySource == localReply.replySource } })
    }

    @Test fun startNewTransferArchivesSourceWithoutCopyingOrSendingPrivateContext() = onMain {
        val url = create(); val source = requireNotNull(LumoSupport.conversation(url))
        source.restore(listOf(LumoMessage("user", "Synthetic archived question")), "Unsent draft")
        source.stageAttachment { LumoAttachment("synthetic.txt", text = "Local-only reference") }
        val target = requireNotNull(LumoSupport.conversation(transfer(url, false)))
        assertTrue(target.messages.isEmpty()); assertTrue(target.stagedAttachments.isEmpty()); assertEquals("", target.draft)
        assertFalse(target.busy); assertEquals(0, target.submitted); assertNull(target.braveWebsite.pending)
        assertTrue(saved.any { it.messages.any { message -> message.text == "Synthetic archived question" } })
    }

    @Test fun ongoingNativeConversationSendsDirectlyWithoutExpandingHistoryConsentOrReusingItsWebsiteProfile() = onMain {
        val url = create(); val source = requireNotNull(LumoSupport.conversation(url))
        source.restore(listOf(LumoMessage("user", "Synthetic initial topic"), LumoMessage("assistant", "Synthetic earlier answer")), "")
        val target = requireNotNull(LumoSupport.conversation(transfer(url, true)))
        assertTrue(target.send("Continue the synthetic explanation"))
        waitUntil { target.braveWebsite.pending != null || !target.busy }
        val first = requireNotNull(target.braveWebsite.pending)
        assertEquals("Continue the synthetic explanation", first.query)
        assertTrue(first.history.any { it.text == "Synthetic initial topic" })
        waitUntil { first.prompt != null }
        assertTrue(first.directTextSend); assertFalse(first.automaticHistory)
        assertFalse(requireNotNull(first.prompt).contains("Synthetic initial topic"))
        assertFalse(target.braveWebsite.preview(first, false).contains("Synthetic initial topic"))
        assertTrue(target.braveWebsite.preview(first, true).contains("Synthetic initial topic"))
        val token = requireNotNull(first.sessionId)
        target.braveWebsite.accept(first, BraveWebsiteReply("Synthetic continued answer", emptyList()))
        waitUntil { !target.busy }
        assertNull(target.error); assertEquals("Synthetic continued answer", target.messages.last().text)
        assertFalse(BrowserPrivacy.isSessionActive(token))
        assertTrue(target.send("Expand the synthetic example"))
        waitUntil { target.braveWebsite.pending != null || !target.busy }
        val second = requireNotNull(target.braveWebsite.pending)
        waitUntil { second.prompt != null }
        assertNotSame(first, second); assertTrue(second.directTextSend)
        assertNotEquals(token, second.sessionId)
        assertTrue(second.history.any { it.text == "Synthetic continued answer" })
        target.braveWebsite.cancel(first); target.braveWebsite.accept(first, BraveWebsiteReply("Stale", emptyList()))
        assertSame(second, target.braveWebsite.pending)
        target.stop(); waitUntil { !target.busy }
        assertNull(target.braveWebsite.pending)
        assertFalse(target.messages.any { it.text == "Stale" })
    }
}
