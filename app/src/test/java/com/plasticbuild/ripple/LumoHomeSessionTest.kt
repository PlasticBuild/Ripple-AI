package com.plasticbuild.ripple

import android.os.Looper
import android.content.Intent
import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.ByteArrayOutputStream

import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class LumoHomeSessionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    /** Keep Main-owned store continuations runnable while actual IO finishes. */
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                delay(10)
            }
            operation.await()
        } } finally {
            owner.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private suspend fun awaitHome() = withTimeout(10_000) {
        while (LumoSupport.homeLoading) delay(10)
    }
    private suspend fun awaitPending() = withTimeout(10_000) {
        while (LumoSupport.hasPendingArchives()) delay(10)
    }
    @Before fun startFreshHome(): Unit = onMain {
        ForegroundReplyFixture.pin(app)
        LumoSupport.saveChat = { context, chat -> ChatHistoryStore.save(context, chat) }
        LumoSupport.retryPendingArchives(); awaitPending()
        LocalAiPreferences.setSelectedProvider(app, "lumo"); LumoSupport.clearHome(); LumoSupport.resetHome(app)
    }

    @After fun closeSessions(): Unit = onMain {
        LumoSupport.saveChat = { context, chat -> ChatHistoryStore.save(context, chat) }
        LumoSupport.endSession()
        LumoSupport.retryPendingArchives(); awaitPending()
        LumoSupport.clearHome()
        LocalAiPreferences.setSelectedProvider(app, "lumo")
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun openingTheHomeChatDoesNotSendAnEmptyRequest(): Unit = onMain {
        val url = LumoSupport.homeUrl(app)
        val conversation = LumoSupport.conversation(url)!!
        conversation.start()
        conversation.start()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(url, LumoSupport.homeUrl(app))
        assertTrue(conversation.messages.isEmpty())
        assertFalse(conversation.busy)
        assertEquals(0, conversation.submitted)
        assertNull(conversation.error)
    }

    @Test fun closingAScreenSearchPreservesTheHomeConversation(): Unit = onMain {
        val url = LumoSupport.homeUrl(app)
        val home = LumoSupport.conversation(url)!!
        home.messages.add(LumoMessage("user", "Keep my main-app conversation"))
        LumoSupport.prepareText(app, "An unrelated screen selection")
        val overlayUrl = LumoSupport.currentUrl()
        val overlay = LumoSupport.conversation(overlayUrl)!!

        LumoSupport.endSession()

        assertSame(home, LumoSupport.conversation(url))
        assertEquals("Keep my main-app conversation", home.messages.single().text)
        assertNull(LumoSupport.conversation(overlayUrl))
        assertFalse(overlay.send("A closed search must not restart"))
    }

    @Test fun evictingOldScreenSearchesDoesNotEvictTheHomeChat(): Unit = onMain {
        val url = LumoSupport.homeUrl(app)
        val home = LumoSupport.conversation(url)!!
        home.messages.add(LumoMessage("assistant", "A response to keep"))
        LumoSupport.prepareText(app, "First screen")
        val firstScreen = LumoSupport.currentUrl()
        repeat(4) { LumoSupport.prepareText(app, "Screen $it") }

        assertNull(LumoSupport.conversation(firstScreen))
        assertSame(home, LumoSupport.conversation(url))
        assertEquals("A response to keep", home.messages.single().text)
    }

    @Test fun newHomeChatClosesOnlyThePreviousHomeConversation(): Unit = onMain {
        val oldUrl = LumoSupport.homeUrl(app)
        val previous = LumoSupport.conversation(oldUrl)!!
        previous.messages.add(LumoMessage("user", "Previous chat"))
        LumoSupport.prepareText(app, "Current overlay")
        val overlayUrl = LumoSupport.currentUrl()
        val overlay = LumoSupport.conversation(overlayUrl)!!
        LumoSupport.resetHome(app); awaitHome()
        val nextUrl = LumoSupport.homeUrl(app)

        assertNotEquals(oldUrl, nextUrl)
        assertNull(LumoSupport.conversation(oldUrl))
        assertFalse(previous.send("Cannot revive a cleared chat"))
        assertTrue(LumoSupport.conversation(nextUrl)!!.messages.isEmpty())
        assertSame(overlay, LumoSupport.conversation(overlayUrl))
    }

    @Test fun blankSelectionsAndBlankMessagesNeverStartARequest(): Unit = onMain {
        val conversation = LumoConversation(app, " \n ", null)
        try {
            conversation.start()
            assertFalse(conversation.send(" \n "))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(conversation.busy)
            assertTrue(conversation.messages.isEmpty())
        } finally { conversation.close() }
    }

    @Test fun rejectingAFullChatDoesNotConsumeTheNewMessage(): Unit = onMain {
        val conversation = LumoSupport.conversation(LumoSupport.homeUrl(app))!!
        repeat(80) { conversation.messages.add(LumoMessage(if (it % 2 == 0) "user" else "assistant", "Turn $it")) }

        assertFalse(conversation.send("Keep this in the composer"))
        assertEquals(80, conversation.messages.size)
        assertFalse(conversation.busy)
        assertTrue(conversation.error!!.contains("new chat"))
    }

    @Test fun aCancelledPreviousReplyStillReservesRoomForTheNextAssistantMessage(): Unit = onMain {
        val conversation = LumoSupport.conversation(LumoSupport.homeUrl(app))!!
        repeat(79) { conversation.messages.add(LumoMessage(if (it % 2 == 0) "user" else "assistant", "Turn $it")) }
        assertFalse(conversation.send("There must also be space for its answer"))
        assertEquals(79, conversation.messages.size)
        assertFalse(conversation.busy)
    }

    @Test fun homeDraftSurvivesLeavingTheScreenAndOverlayCleanup(): Unit = onMain {
        val url = LumoSupport.homeUrl(app)
        LumoSupport.conversation(url)!!.draft = "An unfinished question"
        LumoSupport.endSession()
        assertEquals("An unfinished question", LumoSupport.conversation(LumoSupport.homeUrl(app))!!.draft)
        LumoSupport.resetHome(app)
        awaitHome()
        assertEquals("", LumoSupport.conversation(LumoSupport.homeUrl(app))!!.draft)
    }

    @Test fun homeUrlAloneCannotStartAnUnrequestedScreenSelection(): Unit = onMain {
        val url = LumoSupport.homeUrl(app)
        val intent = Intent().putExtra(HomeScreenSelection.EXTRA_HOME_LUMO, url)
        assertNull(HomeScreenSelection.target(intent))
        LumoSupport.prepareText(app, "An overlay conversation")
        assertNull(HomeScreenSelection.target(Intent().putExtra(HomeScreenSelection.EXTRA_HOME_LUMO, LumoSupport.currentUrl())))
        LumoSupport.resetHome(app)
        assertNull(HomeScreenSelection.target(intent))
        assertNull(HomeScreenSelection.target(Intent()))
    }

    @Test fun restoredHomeHistoryAndDraftRemainIdleUntilTheUserSends(): Unit = onMain {
        val history = listOf(
            LumoMessage("user", "What is in this picture?", listOf(LumoAttachment("Photo", listOf(LumoImage("stored-photo"))))),
            LumoMessage("assistant", "A saved answer")
        )
        val conversation = LumoConversation(app, null, null, homeChat = true)
        try {
            conversation.restore(history, "A follow-up I was writing")
            conversation.start()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(history, conversation.messages.toList())
            assertEquals("A follow-up I was writing", conversation.draft)
            assertFalse(conversation.busy)
            assertEquals(0, conversation.submitted)
        } finally { conversation.close() }
    }

    @Test fun closedScreenSearchArchivesBothRolesPhotoAndDraftWithoutExposingItsPrompt(): Unit = onMain {
        LumoSupport.prepareText(app, "A screen selection")
        val url = LumoSupport.currentUrl()
        val id = url.substringAfter("#circle-")
        val conversation = LumoSupport.conversation(url)!!
        val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        val jpeg = ByteArrayOutputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out); Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP) }
        conversation.messages.add(LumoMessage("user", LumoConversation.INITIAL_IMAGE_PROMPT,
            listOf(LumoAttachment("Selected screen", listOf(LumoImage(jpeg, bitmap)))), null))
        conversation.messages.add(LumoMessage("assistant", "A visible answer"))
        conversation.draft = "A follow-up"
        LumoSupport.endSession()
        withTimeout(10_000) { while (ChatHistoryStore.chats.value.none { it.id == id }) { delay(10) } }
        val saved = requireNotNull(ChatHistoryStore.load(app, id))
        try {
            assertEquals("Visible answer", saved.title) // Extracted from visible reply, never the hidden image prompt.
            assertEquals(listOf("user", "assistant"), saved.messages.map { it.role })
            assertNull(saved.messages.first().displayText)
            assertEquals("A visible answer", saved.messages.last().text)
            assertEquals(jpeg, saved.messages.first().attachments.single().images.single().jpeg)
            assertEquals("A follow-up", saved.draft)
        } finally {
            saved.messages.flatMap { it.attachments }.forEach { it.discard() }
            bitmap.recycle()
            ChatHistoryStore.delete(app, id)
        }
    }

    @Test fun openingALiveScreenSearchInHistoryTransfersItsCompletedMessages(): Unit = onMain {
        LumoSupport.prepareText(app, "A screen selection")
        val url = LumoSupport.currentUrl()
        val id = url.substringAfter("#circle-")
        val conversation = LumoSupport.conversation(url)!!
        conversation.messages.add(LumoMessage("user", "Visible selection"))
        conversation.messages.add(LumoMessage("assistant", "An answer"))
        LumoSupport.openHomeChat(app, id)
        awaitHome()
        assertEquals(id, LumoSupport.currentHomeId())
        assertNull(LumoSupport.conversation(url))
        val restored = LumoSupport.conversation(LumoSupport.homeUrl(app))!!
        assertEquals(listOf("Visible selection", "An answer"), restored.messages.map { it.text })
        assertFalse(restored.busy)
        assertEquals(0, restored.submitted)
    }

    @Test fun anExistingChatKeepsItsProviderWhenTheDefaultChanges(): Unit = onMain {
        val url = LumoSupport.resetHome(app, ChatProvider.LOCAL)
        assertEquals(ChatProvider.LOCAL, LumoSupport.currentHomeProvider())
        LocalAiPreferences.setSelectedProvider(app, "lumo")
        assertEquals(url, LumoSupport.homeUrl(app))
        assertEquals(ChatProvider.LOCAL, LumoSupport.conversation(url)!!.provider)
        assertEquals(ChatProvider.LOCAL, LumoSupport.currentHomeProvider())
        LumoSupport.resetHome(app)
        assertEquals(ChatProvider.LUMO, LumoSupport.currentHomeProvider())
    }

    @Test fun localDefaultDoesNotRerouteScreenRecognitionJobs(): Unit = onMain {
        LocalAiPreferences.setSelectedProvider(app, "local")
        LumoSupport.resetHome(app)
        assertEquals(ChatProvider.LOCAL, LumoSupport.currentHomeProvider())
        LumoSupport.prepareText(app, "A screen selection")
        assertEquals(ChatProvider.LUMO, LumoSupport.conversation(LumoSupport.currentUrl())!!.provider)
    }

    @Test fun restartRestoresSelectedMainChatInsteadOfNewerScreenSearch(): Unit = onMain {
        LumoSupport.resetHome(app, ChatProvider.LOCAL)
        val mainId = requireNotNull(LumoSupport.currentHomeId())
        val now = System.currentTimeMillis()
        ChatHistoryStore.save(app, StoredLumoChat(mainId, "Main chat", now, now,
            listOf(LumoMessage("user", "Keep my local conversation")), provider = "local"))
        val overlayId = java.util.UUID.randomUUID().toString()
        ChatHistoryStore.save(app, StoredLumoChat(overlayId, "Newer screen search", now, now + 1000,
            listOf(LumoMessage("user", "An unrelated screen search")), provider = "lumo"))
        LumoSupport.clearHome()
        LumoSupport.homeUrl(app)
        withTimeout(10_000) { while (LumoSupport.homeLoading) { delay(10) } }
        assertEquals(mainId, LumoSupport.currentHomeId())
        assertEquals(ChatProvider.LOCAL, LumoSupport.currentHomeProvider())
        assertEquals("Keep my local conversation", LumoSupport.conversation(LumoSupport.homeUrl(app))!!.messages.single().text)
        ChatHistoryStore.delete(app, mainId); ChatHistoryStore.delete(app, overlayId)
    }

    @Test fun switchingProviderCopiesConversationWithoutSendingIt(): Unit = onMain {
        val oldUrl = LumoSupport.homeUrl(app)
        val previous = requireNotNull(LumoSupport.conversation(oldUrl))
        previous.messages.add(LumoMessage("user", "Remember the word pineapple"))
        previous.messages.add(LumoMessage("assistant", "I will remember it."))
        previous.draft = "What word did I ask you to remember?"
        LumoSupport.transferHome(app, ChatProvider.LOCAL); awaitHome()
        val nextUrl = LumoSupport.homeUrl(app)
        val next = requireNotNull(LumoSupport.conversation(nextUrl))
        next.start()
        assertNotEquals(oldUrl, nextUrl)
        assertEquals(ChatProvider.LOCAL, next.provider)
        assertEquals(listOf("Remember the word pineapple", "I will remember it."), next.messages.map { it.text })
        assertEquals("What word did I ask you to remember?", next.draft)
        assertFalse(next.busy); assertEquals(0, next.submitted)
        assertFalse(previous.send("Closed source session"))
    }
    @Test fun trulyEmptyProviderSwitchesNeverScanOrSaveChatHistory(): Unit = onMain {
        var writes = 0
        LumoSupport.saveChat = { _, _ -> writes++ }
        ChatRoutingSettings.setLocalOnly(app, true)
        try {
            for (target in listOf(ChatProvider.LOCAL, ChatProvider.LUMO)) {
                val beforeUrl = LumoSupport.homeUrl(app)
                val before = requireNotNull(LumoSupport.conversation(beforeUrl))
                assertTrue(before.messages.isEmpty()); assertTrue(before.draft.isEmpty())
                assertTrue(before.stagedAttachments.isEmpty())
                LumoSupport.changeHomeProvider(app, target, continueChat = true)
                awaitHome(); shadowOf(Looper.getMainLooper()).idle()
                val afterUrl = LumoSupport.homeUrl(app)
                val after = requireNotNull(LumoSupport.conversation(afterUrl))
                assertNotEquals(beforeUrl, afterUrl); assertNotSame(before, after)
                assertEquals(target, after.provider); assertFalse(LumoSupport.homeLoading)
                assertTrue(after.messages.isEmpty()); assertTrue(after.draft.isEmpty())
                assertTrue(after.stagedAttachments.isEmpty()); assertFalse(after.busy)
                assertEquals(0, after.submitted); assertEquals(0, writes)
                assertTrue(ChatRoutingSettings.localOnly(app))
            }
        } finally { ChatRoutingSettings.setLocalOnly(app, false) }
    }
    @Test fun emptyProviderSwitchesInBothDirectionsKeepDraftsAndPendingPhotosWithoutSending(): Unit = onMain {
        ChatRoutingSettings.setLocalOnly(app, true)
        try {
            val first = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
            assertFalse(first.needsProviderTransferChoice())
            first.draft = "A question I have not sent"
            val pending = LumoAttachment("Pending photo", listOf(LumoImage("synthetic-not-uploaded")))
            first.stagedAttachments.add(pending)
            for (target in listOf(ChatProvider.LOCAL, ChatProvider.LUMO)) {
                val before = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
                assertFalse(before.needsProviderTransferChoice())
                LumoSupport.changeHomeProvider(app, target, continueChat = true)
                awaitHome(); shadowOf(Looper.getMainLooper()).idle()
                val after = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
                assertNotSame(before, after); assertEquals(target, after.provider)
                after.start()
                assertEquals("A question I have not sent", after.draft)
                assertSame(pending, after.stagedAttachments.single())
                assertTrue(after.messages.isEmpty()); assertFalse(after.busy); assertEquals(0, after.submitted)
                assertTrue(before.stagedAttachments.isEmpty())
                assertTrue(ChatRoutingSettings.localOnly(app))
            }
        } finally { ChatRoutingSettings.setLocalOnly(app, false) }
    }
    @Test fun newChatSaveFailureKeepsCurrentMessagesAndDraft(): Unit = onMain {
        val url = LumoSupport.homeUrl(app)
        val current = requireNotNull(LumoSupport.conversation(url))
        current.messages.add(LumoMessage("user", "Unsaved message")); current.draft = "Keep my draft"
        LumoSupport.saveChat = { _, _ -> throw java.io.IOException("Disk full") }
        LumoSupport.resetHome(app); awaitHome()
        assertEquals(url, LumoSupport.homeUrl(app)); assertSame(current, LumoSupport.conversation(url))
        assertEquals("Unsaved message", current.messages.single().text); assertEquals("Keep my draft", current.draft)
        assertNotNull(LumoSupport.homePersistenceError)
    }
    @Test fun failedProviderCopyDoesNotDiscardOrChangeCurrentProvider(): Unit = onMain {
        val url = LumoSupport.homeUrl(app)
        val current = requireNotNull(LumoSupport.conversation(url))
        current.messages.add(LumoMessage("user", "Keep this online conversation"))
        var writes = 0
        LumoSupport.saveChat = { _, _ -> if (++writes == 2) throw java.io.IOException("Copy cannot be saved") }
        LumoSupport.changeHomeProvider(app, ChatProvider.LOCAL, true); awaitHome()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, writes); assertSame(current, LumoSupport.conversation(url))
        assertEquals(ChatProvider.LUMO, LumoSupport.currentHomeProvider())
        assertEquals("lumo", LocalAiPreferences.selectedProvider(app))
        assertEquals("Keep this online conversation", current.messages.single().text)
    }
    @Test fun openingHistoryKeepsUnsavedCurrentChatIfItsSaveFails(): Unit = onMain {
        val url = LumoSupport.homeUrl(app)
        val current = requireNotNull(LumoSupport.conversation(url))
        current.messages.add(LumoMessage("user", "Still needed"))
        val id = java.util.UUID.randomUUID().toString(); val now = System.currentTimeMillis()
        ChatHistoryStore.save(app, StoredLumoChat(id, "Saved target", now, now, listOf(LumoMessage("user", "Another chat"))))
        LumoSupport.saveChat = { _, _ -> throw java.io.IOException("Disk full") }
        try {
            LumoSupport.openHomeChat(app, id); awaitHome()
            assertEquals(url, LumoSupport.homeUrl(app)); assertEquals("Still needed", current.messages.single().text)
            assertNotNull(LumoSupport.homePersistenceError)
        } finally { ChatHistoryStore.delete(app, id) }
    }
    @Test fun failedClosedOverlayStaysInRetryBufferAndBlocksReplacementChats(): Unit = onMain {
        LumoSupport.prepareText(app, "Screen selection")
        val url = LumoSupport.currentUrl()
        val message = LumoMessage("user", "Do not lose this closed screen chat")
        LumoSupport.conversation(url)!!.messages.add(message)
        LumoSupport.saveChat = { _, _ -> throw java.io.IOException("Disk full") }
        LumoSupport.endSession(); shadowOf(Looper.getMainLooper()).idle()
        assertNull(LumoSupport.conversation(url)); assertTrue(LumoSupport.hasPendingArchives())
        withTimeout(10_000) { while (LumoSupport.pendingArchiveError() == null) delay(10) }
        assertNotNull(LumoSupport.pendingArchiveError())
        LumoSupport.prepareText(app, "Would replace old chat")
        assertEquals(LumoSupport.PENDING_ARCHIVE_URL, LumoSupport.currentUrl())
        var recovered: StoredLumoChat? = null
        LumoSupport.saveChat = { _, record -> recovered = record }
        LumoSupport.retryPendingArchives(); awaitPending()
        assertEquals(message.text, recovered!!.messages.single().text)
        assertFalse(LumoSupport.hasPendingArchives())
    }
}
