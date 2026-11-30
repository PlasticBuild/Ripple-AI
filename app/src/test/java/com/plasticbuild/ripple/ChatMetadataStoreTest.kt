package com.plasticbuild.ripple

import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class ChatMetadataStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun setup() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ChatHistoryStore.deleteAll(app)
    }
    @After fun cleanup() = runBlocking { ChatHistoryStore.deleteAll(app) }
    private fun chat(): StoredLumoChat {
        val now = System.currentTimeMillis()
        return StoredLumoChat(UUID.randomUUID().toString(), "Old first-message title", now - 1000, now,
            listOf(LumoMessage("user", "Explain a ripple in one short sentence."),
                LumoMessage("assistant", "A ripple is a small wave that spreads across a surface.")))
    }
    private fun folder(id: String) = File(app.noBackupFilesDir, "lumo-chats/$id")
    private fun cache(id: String) = File(folder(id), ChatMetadataCache.FILE_NAME)

    @Test fun saveAndRestoreExposeGeneratedLabelsWithoutChangingMessages() = runBlocking {
        val original = chat(); ChatHistoryStore.save(app, original)
        val summary = ChatHistoryStore.chats.value.single()
        assertEquals("Ripple", summary.title)
        assertEquals("A ripple is a small wave that spreads across a surface.", summary.preview)
        val loaded = requireNotNull(ChatHistoryStore.load(app, original.id))
        assertEquals("Ripple", loaded.title)
        assertEquals(original.messages, loaded.messages)
        assertEquals(original.updatedAt, loaded.updatedAt)
        assertTrue(cache(original.id).length() in 1..ChatMetadataCache.MAX_BYTES)
        val manifest = JSONObject(File(folder(original.id), "chat.json").readText())
        assertEquals(1, manifest.getInt("version"))
        assertEquals(original.title, manifest.getString("title"))
    }

    @Test fun draftOnlySaveRebindsCacheButKeepsContentFingerprintAndLabels() = runBlocking {
        val original = chat(); ChatHistoryStore.save(app, original)
        val before = JSONObject(cache(original.id).readText())
        val typed = original.copy(draft = "An unrelated unsent question about private details", updatedAt = original.updatedAt + 10)
        ChatHistoryStore.save(app, typed)
        val after = JSONObject(cache(original.id).readText())
        assertEquals(before.getString("fingerprint"), after.getString("fingerprint"))
        assertEquals(before.getString("title"), after.getString("title"))
        assertEquals(before.getString("preview"), after.getString("preview"))
        assertEquals(typed.updatedAt, after.getLong("sourceUpdatedAt"))
        assertFalse(cache(original.id).readText().contains("private details"))
    }

    @Test fun newReplyInvalidatesContentAndStaleSaveCannotWin() = runBlocking {
        val original = chat(); ChatHistoryStore.save(app, original)
        val before = JSONObject(cache(original.id).readText()).getString("fingerprint")
        val newer = original.copy(updatedAt = original.updatedAt + 10, messages = original.messages +
            LumoMessage("user", "What makes one?") + LumoMessage("assistant", "A drop hitting water creates ripples."))
        ChatHistoryStore.save(app, newer)
        assertNotEquals(before, JSONObject(cache(original.id).readText()).getString("fingerprint"))
        ChatHistoryStore.save(app, original)
        assertEquals("A drop hitting water creates ripples.", ChatHistoryStore.chats.value.single().preview)
        assertEquals(newer.updatedAt, ChatHistoryStore.chats.value.single().updatedAt)
    }

    @Test fun plainAndGzipLegacyChatsMigrateWithoutRewritingOriginalManifest() = runBlocking {
        for (compressed in listOf(false, true)) {
            val original = chat(); ChatHistoryStore.save(app, original)
            assertTrue(cache(original.id).delete())
            if (compressed) ChatHistoryStore.compress(app, original.id)
            val manifest = ChatManifest.selected(folder(original.id))
            if (compressed) assertTrue(manifest.name.endsWith(".gz"))
            val before = manifest.readBytes()
            ChatHistoryStore.refresh(app)
            assertEquals("Ripple", ChatHistoryStore.chats.value.single { it.id == original.id }.title)
            assertTrue(cache(original.id).isFile)
            assertArrayEquals(before, manifest.readBytes())
            assertEquals(original.messages, requireNotNull(ChatHistoryStore.load(app, original.id)).messages)
        }
    }

    @Test fun corruptAndStaleMetadataAreIgnoredAndRegenerated() = runBlocking {
        val original = chat(); ChatHistoryStore.save(app, original)
        val stale = JSONObject(cache(original.id).readText()).put("sourceUpdatedAt", original.updatedAt - 1)
            .put("title", "Wrong stale title")
        cache(original.id).writeText(stale.toString())
        ChatHistoryStore.refresh(app)
        assertEquals("Ripple", ChatHistoryStore.chats.value.single().title)
        cache(original.id).writeText("x".repeat(5000))
        ChatHistoryStore.refresh(app)
        assertEquals("Ripple", ChatHistoryStore.chats.value.single().title)
        assertTrue(cache(original.id).length() <= ChatMetadataCache.MAX_BYTES)
    }

    @Test fun hiddenPromptsNeverAppearAndDeletedChatDoesNotReturn() = runBlocking {
        val original = chat().copy(messages = listOf(LumoMessage("user", "SECRET hidden internal instructions",
            listOf(LumoAttachment("SECRET file name", text = "SECRET document reference contents")), displayText = null)))
        ChatHistoryStore.save(app, original)
        assertFalse(cache(original.id).readText().contains("SECRET"))
        assertFalse(ChatHistoryStore.chats.value.single().preview.contains("instructions"))
        ChatHistoryStore.delete(app, original.id)
        ChatHistoryStore.save(app, original.copy(updatedAt = original.updatedAt + 100))
        ChatHistoryStore.refresh(app)
        assertFalse(folder(original.id).exists())
        assertTrue(ChatHistoryStore.chats.value.isEmpty())
    }

    @Test fun corruptLegacyBodiesDoNotStarveLaterMigrationBatches() = runBlocking {
        val records = List(4) { chat() }.sortedBy { it.id }
        records.forEach { ChatHistoryStore.save(app, it); assertTrue(cache(it.id).delete()) }
        records.take(3).forEach { original ->
            val manifest = File(folder(original.id), "chat.json")
            val json = JSONObject(manifest.readText()).put("messages", org.json.JSONArray().put(42))
            manifest.writeText(json.toString())
        }
        repeat(4) { ChatHistoryStore.refresh(app) }
        assertTrue(cache(records.last().id).isFile)
        assertEquals("Ripple", ChatHistoryStore.chats.value.single { it.id == records.last().id }.title)
        records.take(3).forEach { assertFalse(cache(it.id).exists()) }
    }

    @Test fun oldCacheThatDroppedGreetingIsRegeneratedFromActualReply() = runBlocking {
        val original = chat().copy(messages = listOf(LumoMessage("user", "Say hello."), LumoMessage("assistant", "Hello.")))
        ChatHistoryStore.save(app, original)
        val old = JSONObject(cache(original.id).readText()).put("version", 1)
            .put("preview", "Question saved; no response yet.")
        cache(original.id).writeText(old.toString())
        ChatHistoryStore.refresh(app)
        assertEquals("Hello.", ChatHistoryStore.chats.value.single().preview)
        assertEquals(2, JSONObject(cache(original.id).readText()).getInt("version"))
        assertEquals(original.messages, requireNotNull(ChatHistoryStore.load(app, original.id)).messages)
    }
}
