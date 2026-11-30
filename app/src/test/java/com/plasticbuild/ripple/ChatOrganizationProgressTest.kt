package com.plasticbuild.ripple

import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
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
class ChatOrganizationProgressTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun setup() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ChatHistoryStore.deleteAll(app)
    }
    @After fun cleanup() = runBlocking { ChatHistoryStore.deleteAll(app) }
    private fun folder(id: String) = File(app.noBackupFilesDir, "lumo-chats/$id")
    private fun metadata(id: String) = File(folder(id), ChatMetadataCache.FILE_NAME)
    private suspend fun legacy(count: Int): List<StoredLumoChat> = List(count) {
        val now = System.currentTimeMillis()
        StoredLumoChat(UUID.randomUUID().toString(), "Old title", now - 1000, now,
            listOf(LumoMessage("user", "Explain a ripple."), LumoMessage("assistant", "A ripple is a small wave.")))
            .also { chat -> ChatHistoryStore.save(app, chat); check(metadata(chat.id).delete()) }
    }

    @Test fun visiblePassFinishesBeyondTheOldThreeRecordBatchWithoutChangingMessages() = runBlocking {
        val records = legacy(8)
        val originals = records.associate { it.id to File(folder(it.id), "chat.json").readBytes() }
        ChatHistoryStore.organizeVisible(app)
        assertEquals(ChatOrganizationProgress(8, 8, false), ChatHistoryStore.organization.value)
        records.forEach { chat ->
            assertTrue(metadata(chat.id).isFile)
            assertArrayEquals(originals.getValue(chat.id), File(folder(chat.id), "chat.json").readBytes())
        }
        assertTrue(ChatHistoryStore.chats.value.all { it.title == "Ripple" })
    }

    @Test fun corruptRecordDoesNotLoopOrPreventLaterChatsFromFinishing() = runBlocking {
        val records = legacy(7)
        val manifest = File(folder(records.first().id), "chat.json")
        manifest.writeText(JSONObject(manifest.readText()).put("messages", JSONArray().put(42)).toString())
        withTimeout(5000) { ChatHistoryStore.organizeVisible(app) }
        assertEquals(ChatOrganizationProgress(6, 7, false, 1), ChatHistoryStore.organization.value)
        assertFalse(ChatHistoryStore.organization.value.visible)
        assertNotNull(ChatHistoryStore.status.value)
        assertFalse(metadata(records.first().id).isFile)
        records.drop(1).forEach { assertTrue(metadata(it.id).isFile) }
    }

    @Test fun hidingThePageCancelsRemainingBatchesAndReturningFinishesThem() = runBlocking {
        val records = legacy(16)
        val work = launch(Dispatchers.IO) { ChatHistoryStore.organizeVisible(app) }
        withTimeout(5000) { ChatHistoryStore.organization.first { it.running && it.completed in 3..15 } }
        work.cancelAndJoin()
        val completed = records.count { metadata(it.id).isFile }
        assertTrue(completed in 1..15)
        assertFalse(ChatHistoryStore.organization.value.running)
        delay(100)
        assertEquals(completed, records.count { metadata(it.id).isFile })
        ChatHistoryStore.organizeVisible(app)
        assertEquals(ChatOrganizationProgress(16, 16, false), ChatHistoryStore.organization.value)
    }

    @Test fun alreadyOrganizedChatsNeedNoProgressOrMetadataRewrite() = runBlocking {
        val record = legacy(1).single()
        ChatHistoryStore.organizeVisible(app)
        val before = metadata(record.id).readBytes()
        val timestamp = metadata(record.id).lastModified()
        ChatHistoryStore.organizeVisible(app)
        assertFalse(ChatHistoryStore.organization.value.visible)
        assertEquals(timestamp, metadata(record.id).lastModified())
        assertArrayEquals(before, metadata(record.id).readBytes())
    }
}
