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
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.UUID

/** Store deletions and live-session retirement must agree; no model or online request runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ChatHistoryDeletionSessionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            operation.await()
        } } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun waitArchives() { withTimeout(10_000) { while (LumoSupport.hasPendingArchives()) delay(10) } }
    @Before fun setup() = onMain {
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
        LumoSupport.endSession(); LumoSupport.retryPendingArchives(); waitArchives(); LumoSupport.clearHome()
        app.getSharedPreferences("circle_custom", 0).edit().clear().putInt("lumo_history_days", 0).commit()
        ChatHistoryStore.deleteAll(app)
        LumoSupport.resetHome(app, ChatProvider.LUMO)
        Unit
    }
    @After fun cleanup() = onMain {
        LumoSupport.endSession(); LumoSupport.retryPendingArchives(); waitArchives(); LumoSupport.clearHome()
        ChatHistoryStore.deleteAll(app)
        Unit
    }
    private suspend fun record(): StoredLumoChat {
        val now = System.currentTimeMillis()
        return StoredLumoChat(UUID.randomUUID().toString(), "Synthetic saved chat", now - 1, now,
            listOf(LumoMessage("user", "Synthetic question"))).also { ChatHistoryStore.save(app, it) }
    }
    private suspend fun open(record: StoredLumoChat): LumoConversation {
        LumoSupport.openHomeChat(app, record.id)
        withTimeout(10_000) { while (LumoSupport.homeLoading) delay(10) }
        assertEquals(record.id, LumoSupport.currentHomeId())
        return requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
    }

    @Test fun deletingActiveHomeChatStartsFreshAndRefreshCannotRearchiveIt() = onMain {
        val saved = record(); val old = open(saved)
        assertEquals(setOf(saved.id), LumoSupport.deleteHomeChats(app, listOf(saved.id)))
        assertNotEquals(saved.id, LumoSupport.currentHomeId())
        val fresh = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        assertNotSame(old, fresh); assertTrue(fresh.messages.isEmpty())
        LumoSupport.refreshHistory(app)
        assertNull(ChatHistoryStore.load(app, saved.id))
        assertTrue(ChatHistoryStore.chats.value.isEmpty())
    }

    @Test fun clearUnpinnedKeepsThePinnedActiveConversationWithoutReplacingItsSession() = onMain {
        val pinned = record(); val active = open(pinned)
        ChatHistoryStore.setPinnedBatch(app, listOf(pinned.id), true)
        val other = record()
        assertEquals(setOf(other.id), LumoSupport.clearUnpinnedHomeChats(app))
        assertEquals(pinned.id, LumoSupport.currentHomeId())
        assertSame(active, LumoSupport.conversation(LumoSupport.homeUrl(app)))
        LumoSupport.refreshHistory(app)
        assertTrue(ChatHistoryStore.chats.value.single().pinned)
    }

    @Test fun deletingVisibleScreenChatPreventsItsCloseFromQueueingAnArchive() = onMain {
        LumoSupport.prepareText(app, "Synthetic screen selection", manualOnline = true)
        val url = LumoSupport.currentUrl()
        val id = url.substringAfter("#circle-")
        val visible = requireNotNull(LumoSupport.conversation(url))
        visible.messages.add(LumoMessage("user", "Synthetic visible screen question"))
        LumoSupport.refreshHistory(app)
        assertTrue(ChatHistoryStore.chats.value.any { it.id == id })
        assertEquals(setOf(id), LumoSupport.deleteHomeChats(app, listOf(id)))
        assertSame(visible, LumoSupport.conversation(url))
        LumoSupport.endSession()
        assertFalse(LumoSupport.hasPendingArchives())
        LumoSupport.refreshHistory(app)
        assertNull(ChatHistoryStore.load(app, id))
    }
}
