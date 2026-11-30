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
import java.io.IOException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class WorkspaceTransitionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val owners = mutableListOf<WorkspaceId>()
    private val ids = mutableListOf<Pair<WorkspaceId, String>>()
    private fun <T> main(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val work = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            work.await()
        } } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun ready() { withTimeout(10_000) { while (LumoSupport.homeLoading) delay(10) } }
    private suspend fun space(name: String) = WorkspaceStore.create(app, name).also { owners += it }
    @Before fun prepare() = main {
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
        LumoSupport.endSession(); LumoSupport.retryPendingArchives()
        withTimeout(10_000) { while (LumoSupport.hasPendingArchives()) delay(10) }
        LumoSupport.clearHome()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        WorkspaceStore.refresh(app)
        LocalAiPreferences.setSelectedProvider(app, "local")
        LumoSupport.resetHome(app); ready()
    }
    @After fun cleanup() = main {
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
        LumoSupport.endSession(); LumoSupport.retryPendingArchives()
        withTimeout(10_000) { while (LumoSupport.hasPendingArchives()) delay(10) }
        LumoSupport.clearHome()
        WorkspaceStore.commitSelection(app, WorkspaceSelection(false)); WorkspaceStore.refresh(app)
        ids.forEach { (owner, id) -> runCatching { ChatHistoryStore.delete(WorkspaceStore.bound(app, owner), id) } }
        owners.forEach { runCatching { WorkspaceStore.delete(app, it) } }
    }

    @Test fun stagedAttachmentRejectsSwitchWithoutDiscardingDraftOrChangingOwner() = main {
        val a = space("A")
        val url = LumoSupport.homeUrl(app); val conversation = requireNotNull(LumoSupport.conversation(url))
        conversation.draft = "Keep unsent draft"
        val staged = LumoAttachment("Pending document", text = "KEEP PENDING DOCUMENT")
        conversation.stagedAttachments += staged
        try {
            assertTrue(runCatching { LumoSupport.changeWorkspace(app, WorkspaceSelection(true, a)) }.exceptionOrNull() is IOException)
            assertFalse(WorkspaceStore.enabled(app)); assertEquals(WorkspaceId.DEFAULT, WorkspaceStore.id(app))
            assertSame(conversation, LumoSupport.conversation(url))
            assertEquals("Keep unsent draft", conversation.draft)
            assertSame(staged, conversation.stagedAttachments.single())
        } finally { conversation.stagedAttachments.clear(); staged.discard() }
    }

    @Test fun storageFailureAbortsTransitionAndKeepsExactVisibleChatAndPointer() = main {
        val a = space("A")
        val url = LumoSupport.homeUrl(app); val conversation = requireNotNull(LumoSupport.conversation(url))
        conversation.messages += LumoMessage("user", "Keep this exact private message — ş")
        val before = app.getSharedPreferences("circle_custom", 0).getString("main_chat_id", null)
        LumoSupport.saveChat = { _, _ -> throw IOException("Synthetic full storage") }
        assertTrue(runCatching { LumoSupport.changeWorkspace(app, WorkspaceSelection(true, a)) }.exceptionOrNull() is IOException)
        assertFalse(WorkspaceStore.enabled(app))
        assertEquals(before, app.getSharedPreferences("circle_custom", 0).getString("main_chat_id", null))
        assertSame(conversation, LumoSupport.conversation(url))
        assertEquals("Keep this exact private message — ş", conversation.messages.single().text)
        assertFalse(LumoSupport.workspaceChanging)
    }

    @Test fun durableSwitchRestoresEachOwnersCurrentChatAndNeverCarriesDraftAcross() = main {
        val a = space("A")
        val defaultUrl = LumoSupport.homeUrl(app); val original = requireNotNull(LumoSupport.conversation(defaultUrl))
        val defaultId = requireNotNull(LumoSupport.currentHomeId()); ids += WorkspaceId.DEFAULT to defaultId
        original.messages += LumoMessage("user", "DEFAULT exact — ü")
        original.draft = "Default unsent draft"
        LumoSupport.changeWorkspace(app, WorkspaceSelection(true, a)); ready()
        val aUrl = LumoSupport.homeUrl(app); val named = requireNotNull(LumoSupport.conversation(aUrl))
        assertEquals(a, named.workspaceId); assertTrue(named.messages.isEmpty()); assertEquals("", named.draft)
        named.messages += LumoMessage("user", "ALPHA exact — ş"); named.draft = "A draft"
        val aId = requireNotNull(LumoSupport.currentHomeId())
        LumoSupport.changeWorkspace(app, WorkspaceSelection(false, a)); ready()
        val restored = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        assertEquals(defaultId, LumoSupport.currentHomeId())
        assertEquals("DEFAULT exact — ü", restored.messages.single().text); assertEquals("Default unsent draft", restored.draft)
        LumoSupport.changeWorkspace(app, WorkspaceSelection(true, a)); ready()
        val restoredA = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        assertEquals(aId, LumoSupport.currentHomeId())
        assertEquals("ALPHA exact — ş", restoredA.messages.single().text); assertEquals("A draft", restoredA.draft)
    }

    @Test fun lateOldOwnerSaveFailureCannotSetSameIdNewOwnersVisibleWarning() = main {
        val a = space("A"); val b = space("B"); val sharedId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        for (owner in listOf(a, b)) ChatHistoryStore.save(WorkspaceStore.bound(app, owner),
            StoredLumoChat(sharedId, owner.value, now, now, listOf(LumoMessage("user", "${owner.value} original")), provider = "local", workspaceId = owner))
        LumoSupport.changeWorkspace(app, WorkspaceSelection(true, a)); ready()
        LumoSupport.openHomeChat(app, sharedId); ready()
        val old = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        old.messages += LumoMessage("assistant", "A completed partial")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val calls = AtomicInteger()
        LumoSupport.saveChat = { context, record ->
            if (record.workspaceId == a && calls.incrementAndGet() == 1) {
                entered.complete(Unit); release.await(); throw IOException("A late disk failure")
            }
            ChatHistoryStore.save(context, record)
        }
        LumoSupport.flushHome(app); entered.await()
        // A second durable write succeeds; the first earlier job is deliberately still suspended.
        LumoSupport.changeWorkspace(app, WorkspaceSelection(true, b)); ready()
        LumoSupport.openHomeChat(app, sharedId); ready()
        val nextUrl = LumoSupport.homeUrl(app)
        assertEquals(b, requireNotNull(LumoSupport.conversation(nextUrl)).workspaceId)
        release.complete(Unit); delay(50)
        WorkspaceStore.editPreferences(WorkspaceStore.bound(app, b)) { it.putString("home_attachment_id", sharedId) }
        LumoSupport.finishHomeAttachment(app, "https://lumo.proton.me/guest?workspace=${a.value}#home-$sharedId")
        assertEquals("A stale attachment completion must not clear B's same-id recipient", sharedId,
            WorkspaceStore.preferences(WorkspaceStore.bound(app, b)).getString("home_attachment_id", null))
        assertNull(LumoSupport.storageError(nextUrl))
        assertNull(LumoSupport.homePersistenceError)
        assertEquals("${b.value} original", LumoSupport.conversation(nextUrl)?.messages?.single()?.text)
    }
}
