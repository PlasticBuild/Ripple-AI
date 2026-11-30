package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class ChatHistoryPinningTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val day = 86_400_000L
    private fun directory(id: String) = File(app.noBackupFilesDir, "lumo-chats/$id")
    private fun chat(ageDays: Int = 0, provider: String = "lumo", origin: String = ChatOrigin.APP): StoredLumoChat {
        val now = System.currentTimeMillis() - ageDays * day
        return StoredLumoChat(UUID.randomUUID().toString(), "Saved test chat", now - 1L, now,
            listOf(LumoMessage("user", "A synthetic question"), LumoMessage("assistant", "A synthetic answer")),
            provider = provider, origin = origin)
    }
    @Before fun setup(): Unit = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().putInt("lumo_history_days", 0).commit()
        ChatHistoryStore.deleteAll(app)
    }
    @After fun cleanup(): Unit = runBlocking { ChatHistoryStore.deleteAll(app) }

    @Test fun legacyChatsStartUnpinnedAndPinningDoesNotRewriteMessagesOrEditDates() = runBlocking {
        val original = chat()
        ChatHistoryStore.save(app, original)
        assertFalse(ChatHistoryStore.chats.value.single().pinned)
        val file = File(directory(original.id), "chat.json")
        val bytes = file.readBytes()
        assertEquals(setOf(original.id), ChatHistoryStore.setPinnedBatch(app, listOf(original.id), true))
        ChatHistoryStore.refresh(app)
        assertTrue(ChatHistoryStore.chats.value.single().pinned)
        assertEquals(original.updatedAt, ChatHistoryStore.chats.value.single().updatedAt)
        assertArrayEquals(bytes, file.readBytes())
        val loaded = requireNotNull(ChatHistoryStore.load(app, original.id))
        assertEquals(original.messages, loaded.messages)
    }

    @Test fun pinSurvivesCompressionAndAnotherTurnWithoutKeepingPhotosResident() = runBlocking {
        val original = chat().copy(messages = listOf(LumoMessage("user", "Question ".repeat(1_000))))
        ChatHistoryStore.save(app, original)
        ChatHistoryStore.setPinnedBatch(app, listOf(original.id), true)
        assertTrue(ChatHistoryStore.compress(app, original.id) > 0L)
        val updated = original.copy(updatedAt = original.updatedAt + 1L,
            messages = original.messages + LumoMessage("assistant", "The next turn"))
        ChatHistoryStore.save(app, updated)
        ChatHistoryStore.refresh(app)
        assertTrue(ChatHistoryStore.chats.value.single().pinned)
        assertEquals(updated.updatedAt, ChatHistoryStore.chats.value.single().updatedAt)
        assertEquals(updated.messages, requireNotNull(ChatHistoryStore.loadForMaintenance(app, original.id)).messages)
        assertTrue(File(directory(original.id), "chat.json.gz").isFile)
    }

    @Test fun pinnedChatsIgnoreDefaultAndProviderRetentionButUnpinRestoresExpiry() = runBlocking {
        val pinned = chat(ageDays = 120, provider = "local")
        val expiring = chat(ageDays = 120)
        ChatHistoryStore.save(app, pinned); ChatHistoryStore.save(app, expiring)
        ChatHistoryStore.setPinnedBatch(app, listOf(pinned.id), true)
        app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 30)
            .putInt("provider_history_days_local", 1).commit()
        ChatHistoryStore.refresh(app)
        assertEquals(listOf(pinned.id), ChatHistoryStore.chats.value.map { it.id })
        assertTrue(directory(pinned.id).isDirectory)
        assertFalse(directory(expiring.id).exists())
        ChatHistoryStore.setPinnedBatch(app, listOf(pinned.id), false)
        ChatHistoryStore.refresh(app)
        assertTrue(ChatHistoryStore.chats.value.isEmpty())
        assertFalse(directory(pinned.id).exists())
    }

    @Test fun deleteAllUnpinnedKeepsPinsAndCannotBeUndoneByQueuedSaves() = runBlocking {
        val pinned = chat(ageDays = 10, origin = ChatOrigin.ASSISTANT)
        val appChat = chat()
        val screenChat = chat(origin = ChatOrigin.SCREEN)
        listOf(pinned, appChat, screenChat).forEach { ChatHistoryStore.save(app, it) }
        ChatHistoryStore.setPinnedBatch(app, listOf(pinned.id), true)
        val untouched = File(app.filesDir, "synthetic-outside-history-${UUID.randomUUID()}")
        untouched.writeText("Not owned by chat history")
        try {
            assertEquals(setOf(appChat.id, screenChat.id), ChatHistoryStore.clearUnpinned(app))
            assertEquals(listOf(pinned.id), ChatHistoryStore.chats.value.map { it.id })
            assertEquals("Not owned by chat history", untouched.readText())
            ChatHistoryStore.save(app, appChat.copy(updatedAt = appChat.updatedAt + 10L))
            ChatHistoryStore.save(app, screenChat.copy(updatedAt = screenChat.updatedAt + 10L))
            assertEquals(listOf(pinned.id), ChatHistoryStore.chats.value.map { it.id })
            ChatHistoryStore.save(app, pinned.copy(updatedAt = pinned.updatedAt + 10L))
            assertTrue(ChatHistoryStore.chats.value.single().pinned)
        } finally { untouched.delete() }
    }

    @Test fun aNewPinProtectsAStaleSelectionUnlessPinnedDeletionIsExplicit() = runBlocking {
        val first = chat(); val second = chat()
        ChatHistoryStore.save(app, first); ChatHistoryStore.save(app, second)
        val oldSelection = listOf(first.id, second.id)
        ChatHistoryStore.setPinnedBatch(app, listOf(first.id), true)
        assertEquals(setOf(second.id), ChatHistoryStore.deleteSelected(app, oldSelection))
        assertTrue(ChatHistoryStore.chats.value.single().pinned)
        assertEquals(setOf(first.id), ChatHistoryStore.deleteSelected(app, listOf(first.id), includePinned = true))
        assertTrue(ChatHistoryStore.chats.value.isEmpty())
    }

    @Test fun everyIdentifierIsValidatedBeforeBulkModification() = runBlocking {
        val saved = chat(); ChatHistoryStore.save(app, saved)
        try { ChatHistoryStore.deleteSelected(app, listOf(saved.id, "../outside")); fail("Reject unsafe identifiers") }
        catch (_: IOException) { }
        assertTrue(directory(saved.id).isDirectory)
        try { ChatHistoryStore.setPinnedBatch(app, listOf(saved.id, "../outside"), true); fail("Reject unsafe identifiers") }
        catch (_: IOException) { }
        assertFalse(ChatHistoryStore.chats.value.single().pinned)
    }

    @Test fun deletingSelectedChatRemovesOnlyItsOwnedPhotoFiles() = runBlocking {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use { stream -> bitmap.compress(Bitmap.CompressFormat.JPEG, 85, stream); stream.toByteArray() }
        val attachment = LumoAttachment("Synthetic image", listOf(LumoImage(Base64.encodeToString(bytes, Base64.NO_WRAP), bitmap)))
        val photoChat = chat().copy(messages = listOf(LumoMessage("user", "Test photo", listOf(attachment))))
        val other = chat()
        try {
            ChatHistoryStore.save(app, photoChat); ChatHistoryStore.save(app, other)
            assertEquals(1, directory(photoChat.id).listFiles()!!.count { it.extension == "jpg" })
            ChatHistoryStore.deleteSelected(app, listOf(photoChat.id))
            assertFalse(directory(photoChat.id).exists())
            assertTrue(directory(other.id).isDirectory)
            assertFalse(bitmap.isRecycled)
        } finally { attachment.discard() }
    }

    @Test fun interruptedPinWriteStillProtectsRetentionAndCanBeUnpinned() = runBlocking {
        val saved = chat(ageDays = 120); ChatHistoryStore.save(app, saved)
        ChatHistoryStore.setPinnedBatch(app, listOf(saved.id), true)
        val marker = File(directory(saved.id), "pinned")
        assertTrue(marker.renameTo(File(directory(saved.id), "pinned.bak")))
        app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 1).commit()
        ChatHistoryStore.refresh(app)
        assertTrue(ChatHistoryStore.chats.value.single().pinned)
        assertTrue(ChatHistoryStore.clearUnpinned(app).isEmpty())
        ChatHistoryStore.setPinnedBatch(app, listOf(saved.id), false)
        ChatHistoryStore.refresh(app)
        assertFalse(directory(saved.id).exists())
    }

    @Test fun pinnedSectionComesFirstInUnifiedAndCategorizedViewsWithoutDuplicates() {
        val olderPinned = ChatSummary("old", "Older pinned", 1, 2, "", 0, origin = ChatOrigin.ASSISTANT, pinned = true)
        val newerPinned = ChatSummary("new", "Newer pinned", 1, 4, "", 0, origin = ChatOrigin.SCREEN, pinned = true)
        val newestUnpinned = ChatSummary("other", "New unpinned", 1, 10, "", 0, origin = ChatOrigin.APP)
        val input = listOf(newestUnpinned, olderPinned, newerPinned)
        for (categorized in listOf(false, true)) {
            val groups = ChatHistoryPresentation.groups(input, categorized)
            assertEquals("Pinned", groups.first().title)
            assertEquals(listOf("new", "old"), groups.first().chats.map { it.id })
            assertEquals(listOf("new", "old", "other"), groups.flatMap { it.chats }.map { it.id })
        }
    }
}
