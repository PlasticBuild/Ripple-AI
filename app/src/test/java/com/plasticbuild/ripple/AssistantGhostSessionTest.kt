package com.plasticbuild.ripple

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
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class AssistantGhostSessionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val opened = mutableListOf<String>()
    private val saved = mutableListOf<StoredLumoChat>()
    private fun <T> onMain(block: suspend () -> T): T = runBlocking {
        val result = CoroutineScope(Dispatchers.Main.immediate).async { block() }
        withTimeout(10_000) { while (!result.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        result.await()
    }
    private fun create() = onMain { LumoSupport.createAssistantSession(app) }.also(opened::add)
    private fun toggle(url: String, ghost: Boolean) = onMain { LumoSupport.setAssistantGhost(app, url, ghost) }.also(opened::add)
    private fun chat(url: String) = requireNotNull(LumoSupport.conversation(url))
    @Before fun setup() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        LumoSupport.saveChat = { _, record -> saved += record }
    }
    @After fun cleanup() {
        opened.forEach(LumoSupport::closeAssistant)
        shadowOf(Looper.getMainLooper()).idle()
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
    }
    @Test fun freshInvocationsUseOnlyTheExplicitDeveloperDefaultAndNeverSaveGhostContents() {
        val normal = create(); assertFalse(chat(normal).ghost); LumoSupport.closeAssistant(normal)
        GhostPreferences.setKeepOn(app, true)
        val first = create(); assertTrue(chat(first).ghost); assertTrue(chat(first).noLearning)
        chat(first).restore(listOf(LumoMessage("user", "Private screen")), "Private draft")
        onMain { LumoSupport.finishAssistantSession(app, first) }
        assertTrue(saved.isEmpty())
        val second = create(); assertTrue(chat(second).ghost); assertTrue(chat(second).messages.isEmpty())
        LumoSupport.closeAssistant(second); GhostPreferences.setKeepOn(app, false)
        assertFalse(chat(create()).ghost)
    }
    @Test fun modeChangeSavesOnlyOrdinarySourceAndRetainsUnsentTextWithoutHistory() {
        val normal = create(); chat(normal).restore(listOf(LumoMessage("user", "Ordinary message")), "Ordinary draft")
        val private = toggle(normal, true)
        assertNull(LumoSupport.conversation(normal)); assertTrue(chat(private).ghost)
        assertTrue(chat(private).messages.isEmpty()); assertTrue(chat(private).stagedAttachments.isEmpty()); assertEquals("Ordinary draft", chat(private).draft)
        assertTrue(saved.any { it.messages.single().text == "Ordinary message" })
        chat(private).restore(listOf(LumoMessage("user", "Do not save me")), "Private draft")
        val savedCount = saved.size
        val fresh = toggle(private, false)
        assertNull(LumoSupport.conversation(private)); assertFalse(chat(fresh).ghost); assertTrue(chat(fresh).messages.isEmpty())
        assertEquals("Private draft", chat(fresh).draft)
        assertEquals(savedCount, saved.size); assertFalse(GhostPreferences.keepOn(app))
    }
    @Test fun pendingAttachmentRejectsPrivacyChangeWithoutLosingTheSource() {
        val url = create(); val original = chat(url)
        val attachment = LumoAttachment("Pending", text = "private file")
        onMain { assertTrue(original.stageAttachment { attachment }) }
        assertTrue(runCatching { toggle(url, true) }.exceptionOrNull() is IOException)
        assertSame(original, chat(url)); assertSame(attachment, original.stagedAttachments.single()); assertFalse(original.ghost)
    }
    @Test fun failedOrdinarySaveDoesNotSwitchOrDiscardTheCurrentOwner() {
        val url = create(); val original = chat(url); original.draft = "Keep this draft"
        LumoSupport.saveChat = { _, _ -> throw IOException("Disk full") }
        assertTrue(runCatching { toggle(url, true) }.exceptionOrNull() is IOException)
        assertSame(original, chat(url)); assertEquals("Keep this draft", original.draft); assertFalse(original.ghost)
        LumoSupport.saveChat = { _, record -> saved += record }
    }
    @Test fun providerContinuePreservesPrivateUnsentContextButNewChatResetsTheDefault() {
        assertFalse(GhostPreferences.keepOn(app))
        val first = onMain { LumoSupport.createAssistantSession(app, ghost = true) }.also(opened::add)
        chat(first).restore(listOf(LumoMessage("user", "Private question")), "Follow-up")
        val attachment = LumoAttachment("Pending", text = "Private context")
        onMain { chat(first).stageAttachment { attachment } }
        val continued = onMain { LumoSupport.transferAssistant(app, first, ChatProvider.LUMO, true) }.also(opened::add)
        assertTrue(chat(continued).ghost); assertEquals("Private question", chat(continued).messages.single().text)
        assertEquals("Follow-up", chat(continued).draft); assertSame(attachment, chat(continued).stagedAttachments.single())
        assertTrue(saved.isEmpty()); assertEquals(0, chat(continued).submitted)
        val reset = onMain { LumoSupport.transferAssistant(app, continued, ChatProvider.LOCAL, false) }.also(opened::add)
        assertFalse(chat(reset).ghost); assertTrue(chat(reset).messages.isEmpty()); assertTrue(chat(reset).stagedAttachments.isEmpty())
        assertEquals("", chat(reset).draft); assertEquals(0, chat(reset).submitted)
        val ordinary = saved.single()
        assertFalse(ordinary.ghost); assertTrue(ordinary.messages.isEmpty()); assertEquals("", ordinary.draft)
    }
    @Test fun explicitOffOverridesKeepOnOnlyUntilTheNextFreshInvocation() {
        GhostPreferences.setKeepOn(app, true)
        val ordinary = toggle(create(), false); assertFalse(chat(ordinary).ghost); assertTrue(GhostPreferences.keepOn(app))
        LumoSupport.closeAssistant(ordinary)
        assertTrue(chat(create()).ghost)
    }
}
