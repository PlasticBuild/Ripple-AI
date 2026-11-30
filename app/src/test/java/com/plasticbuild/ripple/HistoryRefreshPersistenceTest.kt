package com.plasticbuild.ripple

import android.os.Looper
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
import java.io.File
import java.time.Duration
import java.util.UUID

/** Exercises the same refresh boundary restarted by History's pager active effect. No AI calls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class HistoryRefreshPersistenceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val day = 86_400_000L
    private val ids = mutableListOf<String>()

    /** Production resumes on Main after IO; runBlocking alone cannot drain a paused Android Looper. */
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try {
            // This timeout uses runBlocking's host clock, independent of the paused Main dispatcher.
            withTimeout(30_000) {
                while (!operation.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                    delay(10) // Allow actual IO workers to complete; do not spin a virtual clock.
                }
                operation.await()
            }
        } finally {
            owner.cancel()
            shadowOf(Looper.getMainLooper()).idle() // Drain cancellation without waiting indefinitely.
        }
    }
    private suspend fun awaitHome() {
        withTimeout(10_000) { while (LumoSupport.homeLoading) delay(10) }
    }
    @Before fun setup() {
        LumoSupport.saveChat = { ctx, chat -> ChatHistoryStore.save(ctx, chat) }
        LumoSupport.clearHome()
        LocalAiPreferences.setSelectedProvider(app, "lumo")
        app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 30)
            .putBoolean("chat_history_saving", true).remove("provider_history_enabled_lumo")
            .remove("provider_history_days_lumo").commit()
        LumoSupport.resetHome(app)
    }
    @After fun cleanup() = onMain {
        LumoSupport.saveChat = { ctx, chat -> ChatHistoryStore.save(ctx, chat) }
        LumoSupport.clearHome()
        ids.forEach { ChatHistoryStore.delete(app, it) }
        Unit
    }
    private suspend fun saved(text: String, age: Long): StoredLumoChat {
        val at = System.currentTimeMillis() - age
        val chat = StoredLumoChat(UUID.randomUUID().toString(), text, at - 1000L, at,
            listOf(LumoMessage("user", text), LumoMessage("assistant", "Saved response")))
        ids += chat.id
        ChatHistoryStore.save(app, chat)
        return chat
    }
    private suspend fun open(chat: StoredLumoChat): LumoConversation {
        LumoSupport.openHomeChat(app, chat.id); awaitHome()
        assertEquals(chat.id, LumoSupport.currentHomeId())
        return requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
    }

    @Test fun repeatedHistoryRefreshKeepsOldChatOrderAndMetadataBytes() = onMain {
        val old = saved("Old conversation", 2 * day)
        val recent = saved("Recent conversation", day)
        open(old)
        val metadata = File(app.noBackupFilesDir, "lumo-chats/${old.id}/presentation.json")
        val bytes = metadata.readBytes()
        val modified = metadata.lastModified()
        var writes = 0
        LumoSupport.saveChat = { ctx, chat -> writes++; ChatHistoryStore.save(ctx, chat) }
        repeat(4) { LumoSupport.refreshHistory(app) }
        assertEquals("No-op visits must not rewrite the manifest or photos", 0, writes)
        assertEquals(old.updatedAt, ChatHistoryStore.chats.value.single { it.id == old.id }.updatedAt)
        assertEquals(listOf(recent.id, old.id), ChatHistoryStore.chats.value.filter { it.id in ids }.map { it.id })
        assertArrayEquals(bytes, metadata.readBytes())
        assertEquals(modified, metadata.lastModified())
    }

    @Test fun cancelledPagerRefreshRetriesUnsavedContentWithoutAnotherTimestampBump() = onMain {
        val old = saved("Before edit", day)
        val current = open(old)
        current.messages[0] = current.messages[0].copy(text = "Actual edit", displayText = "Actual edit")
        val entered = CompletableDeferred<StoredLumoChat>()
        LumoSupport.saveChat = { _, record -> entered.complete(record); awaitCancellation() }
        val checking = launch { LumoSupport.refreshHistory(app) }
        val interrupted = withTimeout(10_000) { entered.await() }
        checking.cancelAndJoin() // The pager becomes inactive before the save commits.
        assertEquals(old.updatedAt, ChatHistoryStore.chats.value.single { it.id == old.id }.updatedAt)
        var retried: StoredLumoChat? = null
        var writes = 0
        LumoSupport.saveChat = { ctx, record -> retried = record; writes++; ChatHistoryStore.save(ctx, record) }
        LumoSupport.refreshHistory(app) // Same page settles after an aborted swipe.
        repeat(3) { LumoSupport.refreshHistory(app) }
        assertEquals(1, writes)
        assertEquals(interrupted.updatedAt, requireNotNull(retried).updatedAt)
        assertTrue(interrupted.updatedAt > old.updatedAt)
        assertEquals("Actual edit", requireNotNull(ChatHistoryStore.load(app, old.id)).messages[0].text)
    }

    @Test fun genuineMessageChangeMovesOldChatOnceAndLaterRefreshDoesNotMoveItAgain() = onMain {
        val old = saved("Old conversation", 2 * day)
        val recent = saved("Recent conversation", day)
        val current = open(old)
        current.messages.add(LumoMessage("assistant", "A genuinely new response"))
        LumoSupport.refreshHistory(app)
        val changedAt = ChatHistoryStore.chats.value.single { it.id == old.id }.updatedAt
        assertTrue(changedAt > recent.updatedAt)
        assertEquals(old.id, ChatHistoryStore.chats.value.first { it.id in ids }.id)
        repeat(3) { LumoSupport.refreshHistory(app) }
        assertEquals(changedAt, ChatHistoryStore.chats.value.single { it.id == old.id }.updatedAt)
    }

    @Test fun inspectingHistoryDoesNotRenewExpiryForAnUnchangedOpenChat() = onMain {
        val old = saved("Expires by content date", 2 * day)
        open(old)
        // Mimic the retention clock moving past the record, without waiting or changing the device clock.
        app.getSharedPreferences("circle_custom", 0).edit().putInt("lumo_history_days", 1).commit()
        repeat(3) { LumoSupport.refreshHistory(app) }
        assertTrue(ChatHistoryStore.chats.value.none { it.id == old.id })
        assertFalse(File(app.noBackupFilesDir, "lumo-chats/${old.id}").exists())
    }

    @Test fun historyDisabledSaveIsNotMistakenForADurableCommitAfterReenabling() = onMain {
        val old = saved("Before edit", day)
        val current = open(old)
        current.messages.add(LumoMessage("assistant", "Edited while saving was off"))
        ChatHistoryStore.setSavingEnabled(app, false)
        LumoSupport.refreshHistory(app)
        assertEquals(old.updatedAt, ChatHistoryStore.chats.value.single { it.id == old.id }.updatedAt)
        ChatHistoryStore.setSavingEnabled(app, true)
        LumoSupport.refreshHistory(app)
        assertEquals(3, requireNotNull(ChatHistoryStore.load(app, old.id)).messages.size)
    }

    @Test fun explicitAssistantCopyGetsNewRecencyWithoutRetimingItsSource() = onMain {
        var url = LumoSupport.createAssistantSession(app)
        val sourceId = url.substringAfter("#home-").also(ids::add)
        try {
            requireNotNull(LumoSupport.conversation(url)).messages.add(LumoMessage("user", "Keep the original"))
            LumoSupport.saveAssistant(app, url)
            val originalAt = ChatHistoryStore.chats.value.single { it.id == sourceId }.updatedAt
            delay(20) // Transfer occurs after the source was durably saved.
            url = LumoSupport.transferAssistant(app, url, ChatProvider.LUMO)
            val copyId = url.substringAfter("#home-").also(ids::add)
            val copy = requireNotNull(ChatHistoryStore.load(app, copyId))
            assertTrue(copy.createdAt > originalAt)
            assertEquals(copy.createdAt, copy.updatedAt)
            assertEquals(originalAt, ChatHistoryStore.chats.value.single { it.id == sourceId }.updatedAt)
        } finally { LumoSupport.finishAssistantSession(app, url) }
    }
}
