package com.plasticbuild.ripple

import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class AssistantProviderSwitchTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val saved = mutableListOf<StoredLumoChat>()
    private val opened = mutableListOf<String>()
    private fun <T> onMain(block: suspend () -> T): T = runBlocking {
        val result = CoroutineScope(Dispatchers.Main.immediate).async { block() }
        withTimeout(10_000) { while (!result.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        result.await()
    }
    @Before fun setup() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        LumoSupport.saveChat = { _, record -> saved += record }
    }
    @After fun cleanup() {
        opened.forEach(LumoSupport::closeAssistant)
        shadowOf(Looper.getMainLooper()).idle()
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
    }
    private fun create(): String = onMain { LumoSupport.createAssistantSession(app) }.also(opened::add)
    private fun transfer(url: String, provider: ChatProvider, keep: Boolean = true): String =
        onMain { LumoSupport.transferAssistant(app, url, provider, keep) }.also(opened::add)

    @Test fun newInvocationAndSameProviderChoiceStayLocalWithoutStartingAnything() {
        val url = create(); val original = requireNotNull(LumoSupport.conversation(url))
        assertEquals(ChatProvider.LOCAL, original.provider)
        assertEquals(url, transfer(url, ChatProvider.LOCAL))
        assertSame(original, LumoSupport.conversation(url)); assertTrue(saved.isEmpty())
        assertEquals(0, original.submitted); assertFalse(original.busy)
    }
    @Test fun blankOrDraftOnlyAssistantSwitchSkipsChoiceAndKeepsPendingContentUnsent() {
        ChatRoutingSettings.setLocalOnly(app, true)
        val url = create(); val original = requireNotNull(LumoSupport.conversation(url))
        assertFalse(original.needsProviderTransferChoice())
        original.draft = "An unsent question"
        val pending = LumoAttachment("Pending photo", listOf(LumoImage("synthetic-not-uploaded")))
        onMain { assertTrue(original.stageAttachment { pending }) }
        assertFalse(original.needsProviderTransferChoice())
        val online = requireNotNull(LumoSupport.conversation(transfer(url, ChatProvider.LUMO)))
        assertEquals("An unsent question", online.draft)
        assertSame(pending, online.stagedAttachments.single())
        assertTrue(online.messages.isEmpty()); assertEquals(0, online.submitted); assertFalse(online.busy)
        assertFalse(online.needsProviderTransferChoice()); assertTrue(ChatRoutingSettings.localOnly(app))
        online.messages.add(LumoMessage("user", "A submitted screen request", displayText = null))
        assertTrue("Hidden screen prompts still belong to submitted history", online.needsProviderTransferChoice())
    }
    @Test fun awaitedFinishPersistsThenAllowsImmediateNewInvocationWithoutArchiveRace() {
        val url = create(); val previous = requireNotNull(LumoSupport.conversation(url))
        previous.messages.addAll(listOf(LumoMessage("user", "First invocation"), LumoMessage("assistant", "Saved reply")))
        onMain { LumoSupport.finishAssistantSession(app, url) }
        assertNull(LumoSupport.conversation(url)); assertFalse(LumoSupport.hasPendingArchives())
        assertTrue(saved.any { it.messages.map(LumoMessage::text) == listOf("First invocation", "Saved reply") })
        val next = requireNotNull(LumoSupport.conversation(create()))
        assertTrue(next.messages.isEmpty()); assertEquals(0, next.submitted)
    }
    @Test fun awaitedFinishFailureRetainsTheOwnedConversationForRetry() {
        val url = create(); val previous = requireNotNull(LumoSupport.conversation(url))
        previous.messages.add(LumoMessage("user", "Keep this invocation"))
        LumoSupport.saveChat = { _, _ -> throw IOException("Disk full") }
        assertTrue(runCatching { onMain { LumoSupport.finishAssistantSession(app, url) } }.exceptionOrNull() is IOException)
        assertSame(previous, LumoSupport.conversation(url)); assertEquals("Keep this invocation", previous.messages.single().text)
        LumoSupport.saveChat = { _, record -> saved += record }
    }
    @Test fun rapidCloseAndReopenWaitsForTheExistingSaveOnceWithoutRetrying() {
        val url = create(); requireNotNull(LumoSupport.conversation(url)).messages.add(LumoMessage("user", "A closing invocation"))
        val release = CompletableDeferred<Unit>(); var attempts = 0
        LumoSupport.saveChat = { _, record -> attempts++; release.await(); saved += record }
        val next = onMain {
            LumoSupport.closeAssistant(url)
            coroutineScope {
                val opening = async { LumoSupport.createAssistantSession(app) }
                yield()
                assertFalse(opening.isCompleted)
                release.complete(Unit)
                opening.await()
            }
        }.also(opened::add)
        assertEquals(1, attempts); assertFalse(LumoSupport.hasPendingArchives())
        assertTrue(requireNotNull(LumoSupport.conversation(next)).messages.isEmpty())
    }
    @Test fun localOnlyAllowsUnsentCopyToOnlineAndBackIncludingDraftAndAttachments() {
        ChatRoutingSettings.setLocalOnly(app, true)
        val url = create(); val original = requireNotNull(LumoSupport.conversation(url))
        original.restore(listOf(LumoMessage("user", "Question"), LumoMessage("assistant", "Answer")), "Follow-up")
        val attachment = LumoAttachment("Document", text = "private reference")
        onMain { assertTrue(original.stageAttachment { attachment }) }
        val onlineUrl = transfer(url, ChatProvider.LUMO)
        val online = requireNotNull(LumoSupport.conversation(onlineUrl))
        assertEquals(ChatProvider.LUMO, online.provider); assertEquals("Follow-up", online.draft)
        assertEquals(2, online.messages.size); assertSame(attachment, online.stagedAttachments.single())
        assertFalse(online.busy); assertEquals(0, online.submitted); assertNull(LumoSupport.conversation(url))
        assertTrue(saved.all { it.origin == ChatOrigin.ASSISTANT })
        val returned = requireNotNull(LumoSupport.conversation(transfer(onlineUrl, ChatProvider.LOCAL)))
        assertEquals(ChatProvider.LOCAL, returned.provider); assertSame(attachment, returned.stagedAttachments.single())
        assertEquals(0, returned.submitted); assertTrue(ChatRoutingSettings.localOnly(app))
    }
    @Test fun newChatPreservesArchivedSourceAndDoesNotAutomaticallyAttachScreen() {
        val url = create(); val original = requireNotNull(LumoSupport.conversation(url))
        original.restore(listOf(LumoMessage("user", "Original question")), "Unfinished")
        onMain { original.stageAttachment { LumoAttachment("Old screen", text = "private reference") } }
        val next = requireNotNull(LumoSupport.conversation(transfer(url, ChatProvider.LUMO, keep = false)))
        assertTrue(next.messages.isEmpty()); assertTrue(next.stagedAttachments.isEmpty()); assertEquals("", next.draft)
        assertEquals(0, next.submitted); assertFalse(next.busy)
        assertTrue(saved.any { it.provider == "local" && it.messages.any { message -> message.text == "Original question" } })
    }
    @Test fun failedDurableSaveKeepsTheSourceAndItsPendingFiles() {
        val url = create(); val original = requireNotNull(LumoSupport.conversation(url))
        original.draft = "Keep me"
        val attachment = LumoAttachment("Unsent", text = "keep this")
        onMain { original.stageAttachment { attachment } }
        LumoSupport.saveChat = { _, _ -> throw IOException("Disk full") }
        assertTrue(runCatching { transfer(url, ChatProvider.LUMO) }.exceptionOrNull() is IOException)
        assertSame(original, LumoSupport.conversation(url)); assertSame(attachment, original.stagedAttachments.single())
        assertEquals("Keep me", original.draft)
        LumoSupport.saveChat = { _, record -> saved += record }
    }
    @Test fun removedProviderIsRejectedBeforeDiscardingSource() {
        val url = create(); val original = requireNotNull(LumoSupport.conversation(url))
        assertTrue(runCatching { transfer(url, ChatProvider.fromKey("custom_removed")) }.exceptionOrNull() is IOException)
        assertSame(original, LumoSupport.conversation(url)); assertTrue(saved.isEmpty())
    }
    @Test fun closedSourceDuringSaveCannotBeAdoptedAfterward() {
        val url = create(); val original = requireNotNull(LumoSupport.conversation(url))
        original.draft = "Keep history"
        var closed = false
        LumoSupport.saveChat = { _, record ->
            saved += record
            if (!closed) { closed = true; LumoSupport.closeAssistant(url) }
        }
        assertTrue(runCatching { transfer(url, ChatProvider.LUMO) }.exceptionOrNull() is IOException)
        assertNull(LumoSupport.conversation(url))
    }
}
