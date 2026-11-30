package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.util.Base64
import com.plasticbuild.ripple.data.SnapshotStore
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
class ChatHistoryStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val day = 24L * 60L * 60L * 1000L
    private val restored = mutableListOf<StoredLumoChat>()

    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 30).commit()
        ChatHistoryStore.deleteAll(app)
    }

    @After fun clean() = runBlocking {
        restored.forEach { chat -> chat.messages.forEach { message -> message.attachments.forEach { it.discard() } } }
        ChatHistoryStore.deleteAll(app)
    }

    private fun conversation(
        messages: List<LumoMessage> = listOf(LumoMessage("user", "Merhaba, dünya!"), LumoMessage("assistant", "Hello, world!")),
        updated: Long = System.currentTimeMillis(), draft: String = "",
    ) = StoredLumoChat(UUID.randomUUID().toString(), "", updated - 1000L, updated, messages, draft)

    private fun photo(): LumoAttachment {
        val bitmap = Bitmap.createBitmap(600, 900, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use { output -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output); output.toByteArray() }
        return LumoAttachment("Selected screen", listOf(LumoImage(Base64.encodeToString(bytes, Base64.NO_WRAP), bitmap)))
    }

    private suspend fun load(id: String) = requireNotNull(ChatHistoryStore.load(app, id)).also { restored += it }

    @Test fun restoresBothRolesOriginalUnicodeAndUnsentDraft() = runBlocking {
        val chat = conversation(draft = "Şimdi bir soru…")
        ChatHistoryStore.save(app, chat)
        val result = load(chat.id)
        assertEquals(chat.messages, result.messages)
        assertEquals(chat.draft, result.draft)
        assertEquals("Merhaba, dünya!", result.title)
        assertEquals("Hello, world!", ChatHistoryStore.chats.value.single().preview)
        assertEquals(2, ChatHistoryStore.chats.value.single().messageCount)
        assertTrue(File(app.noBackupFilesDir, "lumo-chats/${chat.id}/chat.json").isFile)
        assertFalse(File(app.filesDir, "lumo-chats/${chat.id}/chat.json").exists())
    }

    @Test fun photosAreOwnedByChatAndDoNotDependOnSnapshotGallery() = runBlocking {
        val attachment = photo()
        try {
            val chat = conversation(listOf(LumoMessage("user", "Hidden search instructions", listOf(attachment), null)))
            ChatHistoryStore.save(app, chat)
            SnapshotStore.deleteAll(app).join()
            val result = load(chat.id)
            assertEquals(attachment.images.single().jpeg, result.messages.single().attachments.single().images.single().jpeg)
            assertNotNull(result.messages.single().attachments.single().images.single().preview)
            val preview = result.messages.single().attachments.single().images.single().preview!!
            assertTrue(maxOf(preview.width, preview.height) <= 640)
            assertTrue(result.messages.sumOf { it.attachments.sumOf { it.bytes.toLong() } } <= 24L * 1024L * 1024L)
            assertFalse(attachment.images.single().preview!!.isRecycled)
            assertEquals("Snapshot conversation", result.title)
            assertEquals("Photo attachment", ChatHistoryStore.chats.value.single().preview)
            val folder = File(app.noBackupFilesDir, "lumo-chats/${chat.id}")
            assertEquals(1, folder.listFiles()!!.count { it.extension == "jpg" })
            val json = File(folder, "chat.json").readText()
            assertFalse("Manifest must reference private photo files, not repeated Base64 data", json.contains(attachment.images.single().jpeg))
            assertFalse(json.contains(app.cacheDir.path))
        } finally { attachment.discard() }
    }

    @Test fun anotherTurnDoesNotRewriteExistingPhotos() = runBlocking {
        val attachment = photo()
        try {
            val chat = conversation(listOf(LumoMessage("user", "Look at this", listOf(attachment))))
            ChatHistoryStore.save(app, chat)
            val image = File(app.noBackupFilesDir, "lumo-chats/${chat.id}").listFiles()!!.single { it.extension == "jpg" }
            val marker = System.currentTimeMillis() - day
            assertTrue(image.setLastModified(marker))
            ChatHistoryStore.save(app, chat.copy(updatedAt = chat.updatedAt + 1L,
                messages = chat.messages + LumoMessage("assistant", "I can help.")))
            assertEquals(marker, image.lastModified())
            assertEquals(2, load(chat.id).messages.size)
        } finally { attachment.discard() }
    }

    @Test fun retentionUsesLastEditAndSupportsForever() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 0).commit()
        val now = System.currentTimeMillis()
        val old = conversation(updated = now - 120L * day)
        val recent = conversation(updated = now - 4L * day)
        ChatHistoryStore.save(app, old)
        ChatHistoryStore.save(app, recent)
        ChatHistoryStore.refresh(app)
        assertEquals(2, ChatHistoryStore.chats.value.size)
        app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 30).commit()
        ChatHistoryStore.refresh(app)
        assertEquals(listOf(recent.id), ChatHistoryStore.chats.value.map { it.id })
        assertNull(ChatHistoryStore.load(app, old.id))
        assertFalse(File(app.noBackupFilesDir, "lumo-chats/${old.id}").exists())
    }

    @Test fun changingRetentionValidatesAllowedValuesAndPersists() = runBlocking {
        assertEquals(30, ChatHistoryStore.retentionDays(app))
        ChatHistoryStore.setRetentionDays(app, 90).join()
        assertEquals(90, ChatHistoryStore.retentionDays(app))
        ChatHistoryStore.setRetentionDays(app, 7).join()
        assertEquals(7, ChatHistoryStore.retentionDays(app))
        assertThrows(IllegalArgumentException::class.java) { ChatHistoryStore.setRetentionDays(app, -1) }
        assertEquals(7, ChatHistoryStore.retentionDays(app))
    }

    @Test fun slowerOldSaveCannotReplaceACompletedResponse() = runBlocking {
        val chat = conversation()
        val newer = chat.copy(updatedAt = chat.updatedAt + 1000L,
            messages = chat.messages + LumoMessage("assistant", "A newer answer."))
        ChatHistoryStore.save(app, newer)
        ChatHistoryStore.save(app, chat)
        assertEquals(newer.messages, load(chat.id).messages)
    }

    @Test fun clearingAnUnsentDraftDoesNotLeaveAGhostConversation() = runBlocking {
        val chat = conversation(messages = emptyList(), draft = "Unsent draft")
        ChatHistoryStore.save(app, chat)
        assertEquals(1, ChatHistoryStore.chats.value.size)
        ChatHistoryStore.save(app, chat.copy(updatedAt = chat.updatedAt + 1L, draft = ""))
        assertTrue(ChatHistoryStore.chats.value.isEmpty())
        assertNull(ChatHistoryStore.load(app, chat.id))
        ChatHistoryStore.save(app, chat.copy(updatedAt = chat.updatedAt + 2L, draft = "A new draft"))
        assertEquals("A new draft", load(chat.id).draft)
    }

    @Test fun deletionBlocksAlreadyCapturedSavesFromRestoringTheSameChat() = runBlocking {
        val chat = conversation()
        val browser = BrowserPrivacy.openChatSession(ChatBrowserIdentity.key(WorkspaceStore.id(app), chat.id))
        val other = BrowserPrivacy.openChatSession(ChatBrowserIdentity.key(WorkspaceStore.id(app), java.util.UUID.randomUUID().toString()))
        ChatHistoryStore.save(app, chat)
        ChatHistoryStore.delete(app, chat.id)
        assertFalse(BrowserPrivacy.isSessionActive(browser))
        assertTrue(BrowserPrivacy.isSessionActive(other))
        BrowserPrivacy.closeChatSession(other)
        ChatHistoryStore.save(app, chat.copy(updatedAt = chat.updatedAt + 1L))
        assertNull(ChatHistoryStore.load(app, chat.id))
        assertTrue(ChatHistoryStore.chats.value.isEmpty())
    }

    @Test fun invalidOrOversizeNewDataNeverDestroysExistingHistory() = runBlocking {
        val chat = conversation()
        ChatHistoryStore.save(app, chat)
        val huge = chat.copy(messages = listOf(LumoMessage("user", "too much", listOf(
            LumoAttachment("Invalid", listOf(LumoImage("A".repeat(4 * 1024 * 1024 + 4))))))))
        try { ChatHistoryStore.save(app, huge); fail("Oversized attachment must fail") } catch (_: IOException) { }
        assertEquals(chat.messages, load(chat.id).messages)
        try { ChatHistoryStore.load(app, "../outside"); fail("Path traversal must fail") } catch (_: IOException) { }
    }

    @Test fun corruptedPhotoIsReportedWithoutDamagingOtherConversations() = runBlocking {
        val attachment = photo()
        try {
            val damaged = conversation(listOf(LumoMessage("user", "Photo", listOf(attachment))))
            val safe = conversation()
            ChatHistoryStore.save(app, damaged); ChatHistoryStore.save(app, safe)
            val image = File(app.noBackupFilesDir, "lumo-chats/${damaged.id}").listFiles()!!.single { it.extension == "jpg" }
            val bytes = image.readBytes().also { it[0] = (it[0].toInt() xor 255).toByte() }
            image.writeBytes(bytes)
            try { ChatHistoryStore.load(app, damaged.id); fail("Corrupt photo must fail integrity check") } catch (_: IOException) { }
            assertEquals(safe.messages, load(safe.id).messages)
        } finally { attachment.discard() }
    }

    @Test fun interruptedManifestReplacementRecoversTheLastCompleteChat() = runBlocking {
        val chat = conversation()
        ChatHistoryStore.save(app, chat)
        val folder = File(app.noBackupFilesDir, "lumo-chats/${chat.id}")
        val manifest = File(folder, "chat.json")
        File(folder, "chat.json.bak").writeBytes(manifest.readBytes())
        manifest.writeText("{\"version\":1,\"id\":")
        assertEquals(chat.messages, load(chat.id).messages)
        assertFalse(File(folder, "chat.json.bak").exists())
    }

    @Test fun corruptedRecordsStillRespectPhotoRetention() = runBlocking {
        val attachment = photo()
        try {
            val chat = conversation(listOf(LumoMessage("user", "Photo", listOf(attachment))))
            ChatHistoryStore.save(app, chat)
            val folder = File(app.noBackupFilesDir, "lumo-chats/${chat.id}")
            val manifest = File(folder, "chat.json")
            manifest.writeText("incomplete record")
            val expired = System.currentTimeMillis() - 31L * day
            assertTrue(manifest.setLastModified(expired))
            assertTrue(folder.setLastModified(expired))
            app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 0).commit()
            ChatHistoryStore.refresh(app)
            assertTrue("Forever must not expire a damaged record automatically", folder.isDirectory)
            app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 30).commit()
            ChatHistoryStore.refresh(app)
            assertFalse("An unreadable manifest must not preserve private images indefinitely", folder.exists())
        } finally { attachment.discard() }
    }

    @Test fun duplicateMessageKeysAreRejectedBeforeReplacingSavedChat() = runBlocking {
        val chat = conversation()
        ChatHistoryStore.save(app, chat)
        val duplicate = chat.messages.first()
        try {
            ChatHistoryStore.save(app, chat.copy(messages = listOf(duplicate, duplicate)))
            fail("Repeated UI keys must be rejected")
        } catch (_: IOException) { }
        assertEquals(chat.messages, load(chat.id).messages)
    }

    @Test fun providerPersistsPerConversationAndLegacyChatsDefaultToLumo() = runBlocking {
        val local = conversation().copy(provider = "local")
        ChatHistoryStore.save(app, local)
        assertEquals("local", load(local.id).provider)
        assertEquals("local", ChatHistoryStore.chats.value.single().provider)
        val cloud = conversation().copy(provider = "lumo")
        ChatHistoryStore.save(app, cloud)
        val manifest = File(app.noBackupFilesDir, "lumo-chats/${cloud.id}/chat.json")
        manifest.writeText(manifest.readText().replace("\"provider\":\"lumo\",", ""))
        assertEquals("lumo", load(cloud.id).provider)
        assertEquals("local", load(local.id).provider)
    }

    @Test fun replyToolLabelsSurviveRestoreCompressionAndProviderTransfer() = runBlocking {
        val answer = LumoMessage("assistant", "Here are the nearby places. ".repeat(100), tools = listOf("Lumo", "Maps"))
        val chat = conversation(listOf(LumoMessage("user", "Find a nearby cafe"), answer)).copy(provider = "local")
        ChatHistoryStore.save(app, chat)
        val loaded = load(chat.id)
        assertEquals(chat.messages, loaded.messages)
        assertTrue(ChatHistoryStore.compress(app, chat.id) > 0L)
        val compressed = load(chat.id)
        assertEquals(answer, compressed.messages.last())
        val transferred = compressed.copy(id = UUID.randomUUID().toString(), provider = "lumo")
        ChatHistoryStore.save(app, transferred)
        val result = load(transferred.id)
        assertEquals("lumo", result.provider)
        assertEquals(listOf("Lumo", "Maps"), result.messages.last().tools)
        assertEquals(answer.text, result.messages.last().text)
        assertEquals(answer.displayText, result.messages.last().displayText)
    }

    @Test fun existingVersionOneMessagesWithoutToolLabelsStillRestore() = runBlocking {
        val chat = conversation()
        ChatHistoryStore.save(app, chat)
        val manifest = File(app.noBackupFilesDir, "lumo-chats/${chat.id}/chat.json")
        val previousFormat = manifest.readText().replace("\"tools\":[],", "")
        assertFalse(previousFormat.contains("\"tools\""))
        manifest.writeText(previousFormat)
        val result = load(chat.id)
        assertEquals(chat.messages, result.messages)
        assertTrue(result.messages.all { it.tools.isEmpty() })
    }

    @Test fun invalidNewToolLabelsCannotOverwriteSavedReplies() = runBlocking {
        val chat = conversation()
        ChatHistoryStore.save(app, chat)
        val invalid = listOf(
            List(9) { "Tool $it" }, listOf("x".repeat(81)), listOf(""), listOf("Maps\nLumo"),
            listOf("Maps", "maps"), listOf(" Maps "))
        for (labels in invalid) {
            val bad = chat.copy(updatedAt = chat.updatedAt + 1L,
                messages = listOf(chat.messages.first(), chat.messages.last().copy(tools = labels)))
            try { ChatHistoryStore.save(app, bad); fail("Unsupported tool labels must fail before replacing history") }
            catch (_: IOException) { }
        }
        assertEquals(chat.messages, load(chat.id).messages)
    }

    @Test fun malformedSavedToolLabelsDoNotAffectOtherChats() = runBlocking {
        val damaged = conversation()
        val safe = conversation()
        ChatHistoryStore.save(app, damaged); ChatHistoryStore.save(app, safe)
        val manifest = File(app.noBackupFilesDir, "lumo-chats/${damaged.id}/chat.json")
        manifest.writeText(manifest.readText().replace("\"tools\":[],", "\"tools\":[1],"))
        try { ChatHistoryStore.load(app, damaged.id); fail("A malformed tool label must not restore") }
        catch (_: IOException) { }
        assertEquals(safe.messages, load(safe.id).messages)
        assertTrue(manifest.exists())
    }

    @Test fun revisionTrackedAttributionQueueMetadataAndMessageTimeRoundTrip() = runBlocking {
        val now = System.currentTimeMillis()
        val parts = listOf(QueuedChatMessage(UUID.randomUUID().toString(), "First request", now - 300),
            QueuedChatMessage(UUID.randomUUID().toString(), "Second request", now - 200))
        val queued = LumoMessage("user", checkNotNull(ChatQueue.joined(parts)), id = parts.last().id,
            queuedParts = parts, createdAt = now - 200)
        val assistant = LumoMessage("assistant", "Original answer", createdAt = now - 100)
        assertTrue(ChatQueue.valid(queued))
        var current = conversation(messages = listOf(queued, assistant), updated = now)
        ChatHistoryStore.save(app, current)
        val revision = ChatContentRevision(0).apply { restore(current, durable = true) }
        repeat(3) { step ->
            val nextMessages = current.messages.toMutableList()
            when (step) {
                0 -> nextMessages[1] = nextMessages[1].copy(replySource = ReplySource("local", "Local AI"))
                1 -> nextMessages[0] = nextMessages[0].copy(queuedParts =
                    listOf(parts[0].copy(createdAt = now - 299), parts[1]))
                2 -> nextMessages[1] = nextMessages[1].copy(createdAt = now - 99)
            }
            assertTrue(ChatQueue.valid(nextMessages[0]))
            val version = revision.version(nextMessages, current.draft, current.provider, current.origin, now + step + 1)
            assertTrue(version > current.updatedAt)
            assertTrue(revision.needsSave(version))
            current = current.copy(updatedAt = version, messages = nextMessages)
            ChatHistoryStore.save(app, current)
            val saved = load(current.id)
            assertEquals(current.messages, saved.messages)
            assertEquals(version, saved.updatedAt)
            revision.committed(version)
            assertFalse(revision.needsSave(version))
            assertEquals(version, revision.version(saved.messages, saved.draft, saved.provider, saved.origin, now + 100))
        }
    }

}
