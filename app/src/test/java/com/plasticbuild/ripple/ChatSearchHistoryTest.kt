package com.plasticbuild.ripple

import android.util.Base64
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class ChatSearchHistoryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val owners = mutableListOf<WorkspaceId>()

    @Before fun setup() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        WorkspaceStore.refresh(app)
        ChatHistoryStore.deleteAll(app)
    }

    @After fun cleanup() = runBlocking {
        select(WorkspaceId.DEFAULT, false)
        ChatHistoryStore.deleteAll(app)
        owners.forEach { WorkspaceStore.delete(app, it) }
    }

    private suspend fun select(owner: WorkspaceId, enabled: Boolean = true) {
        WorkspaceStore.commitSelection(app, WorkspaceSelection(enabled, owner))
        WorkspaceStore.refresh(app)
    }

    private suspend fun space(name: String) = WorkspaceStore.create(app, name).also { owners += it }
    private fun chat(text: String, owner: WorkspaceId = WorkspaceId.DEFAULT, id: String = UUID.randomUUID().toString()) =
        StoredLumoChat(id, "Conversation", System.currentTimeMillis() - 1_000, System.currentTimeMillis(),
            listOf(LumoMessage("user", text, id = "question"), LumoMessage("assistant", "That is confirmed.", id = "answer")),
            provider = "local", workspaceId = owner)
    private fun folder(id: String, owner: WorkspaceId = WorkspaceId.DEFAULT) = File(WorkspaceStore.chatRoot(WorkspaceStore.bound(app, owner)), id)

    @Test fun findsDeepVisibleMessagesAndCanExcludeCurrentConversation() = runBlocking {
        val stored = chat("Let's plan a short vacation.").copy(messages = listOf(
            LumoMessage("user", "Let's plan a short vacation.", id = "intro"),
            LumoMessage("assistant", "Kyoto hotel reservation code K402.", id = "reservation"),
            LumoMessage("user", "Thank you.", id = "thanks"),
            LumoMessage("assistant", "You are welcome.", id = "reply")))
        ChatHistoryStore.save(app, stored)
        assertFalse(ChatHistoryStore.chats.value.single().preview.contains("K402"))
        val found = ChatSearch.history(app, "Can you find where we discussed the Kyoto reservation?").single()
        assertEquals(stored.id, found.summary.id)
        assertEquals("reservation", found.messageId)
        assertEquals(1, found.messageIndex)
        assertTrue(found.snippet.contains("K402"))
        assertTrue(ChatSearch.history(app, "Kyoto", excludedChatId = stored.id).isEmpty())
    }

    @Test fun hiddenPromptDraftAndAttachmentTextAreNeverIndexedOrReusedAsContext() = runBlocking {
        val stored = chat("Visible peach").copy(draft = "unsent grapefruit", messages = listOf(
            LumoMessage("user", "hidden kiwi", displayText = "Visible peach", id = "visible"),
            LumoMessage("user", "hidden papaya", listOf(LumoAttachment("mango", text = "Attachment tangerine")),
                displayText = null, id = "hidden")))
        ChatHistoryStore.save(app, stored)
        for (query in listOf("kiwi", "grapefruit", "papaya", "mango", "tangerine"))
            assertTrue(query, ChatSearch.history(app, query).isEmpty())
        val reference = requireNotNull(ChatSearch.contextFor(app, stored.id, "peach"))
        assertTrue(reference.contains("Visible peach"))
        assertFalse(reference.contains("kiwi"))
        assertFalse(reference.contains("papaya"))
        assertFalse(reference.contains("tangerine"))
        assertFalse(reference.contains("grapefruit"))
    }

    @Test fun compressedMessagesRemainSearchableAndNoAttachmentFileIsOpened() = runBlocking {
        val photo = LumoAttachment("Private photo", listOf(LumoImage(Base64.encodeToString("private bytes".toByteArray(), Base64.NO_WRAP))))
        val stored = chat("Kyoto reservation " + "details ".repeat(2_000)).copy(messages = listOf(
            LumoMessage("user", "Kyoto reservation " + "details ".repeat(2_000), listOf(photo), id = "photo-turn")))
        ChatHistoryStore.save(app, stored)
        val image = folder(stored.id).listFiles().orEmpty().single { it.extension == "jpg" }
        assertTrue(image.delete())
        assertTrue(ChatHistoryStore.compress(app, stored.id) > 0)
        assertTrue(File(folder(stored.id), "chat.json.gz").exists())
        assertEquals(stored.id, ChatSearch.history(app, "Kyoto").single().summary.id)
        assertTrue(requireNotNull(ChatSearch.contextFor(app, stored.id, "Kyoto")).contains("Kyoto reservation"))
    }

    @Test fun unreadableOneChatDoesNotHideOtherMatchesAndDeletedChatCannotSupplyContext() = runBlocking {
        val broken = chat("Kyoto obsolete record")
        val valid = chat("Kyoto current reservation")
        ChatHistoryStore.save(app, broken); ChatHistoryStore.save(app, valid)
        val manifest = File(folder(broken.id), "chat.json")
        manifest.writeText(manifest.readText().replace("\"role\":\"user\"", "\"role\":\"system\""))
        assertEquals(listOf(valid.id), ChatSearch.history(app, "Kyoto").map { it.summary.id })
        assertNull(ChatSearch.contextFor(app, broken.id))
        ChatHistoryStore.delete(app, valid.id)
        assertNull(ChatSearch.contextFor(app, valid.id, "Kyoto"))
    }

    @Test fun ghostContentIsOnlySearchableInTheLiveConversation() = runBlocking {
        val ghost = chat("Private Kyoto itinerary").copy(ghost = true, noLearning = true)
        ChatHistoryStore.save(app, ghost)
        assertFalse(folder(ghost.id).exists())
        assertTrue(ChatSearch.history(app, "Kyoto").isEmpty())
        assertNull(ChatSearch.contextFor(app, ghost.id, "Kyoto"))
        assertEquals("question", ChatSearch.inConversation(ghost.messages, "Kyoto").single().messageId)
    }

    @Test fun historyAndContextStayInSelectedWorkspaceAndRejectStaleOwner() = runBlocking {
        val a = space("Search A"); val b = space("Search B")
        val id = UUID.randomUUID().toString()
        ChatHistoryStore.save(WorkspaceStore.bound(app, a), chat("Kyoto ALPHA reservation", a, id))
        ChatHistoryStore.save(WorkspaceStore.bound(app, b), chat("Kyoto BRAVO reservation", b, id))
        select(a)
        val capturedA = WorkspaceStore.bound(app)
        val resultA = ChatSearch.history(app, "Kyoto").single()
        assertEquals(a, resultA.summary.workspaceId)
        assertTrue(resultA.snippet.contains("ALPHA"))
        select(b)
        assertTrue(ChatSearch.history(capturedA, "Kyoto").isEmpty())
        assertNull(ChatSearch.contextFor(capturedA, id, "Kyoto"))
        val resultB = ChatSearch.history(app, "Kyoto").single()
        assertEquals(b, resultB.summary.workspaceId)
        assertTrue(resultB.snippet.contains("BRAVO"))
        val reference = requireNotNull(ChatSearch.contextFor(app, id, "Kyoto"))
        assertTrue(reference.contains("BRAVO")); assertFalse(reference.contains("ALPHA"))
    }

    @Test fun retentionHidesExpiredUnpinnedChatsWhilePinsRemainSearchable() = runBlocking {
        val oldTime = System.currentTimeMillis() - 2 * 86_400_000L
        val expired = chat("Kyoto expired reservation").copy(createdAt = oldTime - 1_000, updatedAt = oldTime)
        val pinned = chat("Kyoto pinned reservation").copy(createdAt = oldTime - 1_000, updatedAt = oldTime)
        ChatHistoryStore.save(app, expired); ChatHistoryStore.save(app, pinned)
        ChatHistoryStore.setPinnedBatch(app, listOf(pinned.id), true)
        WorkspaceStore.preferences(app).edit().putInt("lumo_history_days", 1).commit()
        val result = ChatSearch.history(app, "Kyoto").single()
        assertEquals(pinned.id, result.summary.id)
        assertTrue(result.summary.pinned)
        assertNull(ChatSearch.contextFor(app, expired.id))
    }
}
