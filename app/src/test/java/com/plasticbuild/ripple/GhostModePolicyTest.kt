package com.plasticbuild.ripple

import android.app.Activity
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class GhostModePolicyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10)
            }
            operation.await()
        } } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun settled() = withTimeout(10_000) { while (LumoSupport.homeLoading) delay(10) }
    private fun home() = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
    private suspend fun ghost(): LumoConversation {
        LumoSupport.setGhostHome(app, true); settled()
        return home().also { assertTrue(it.ghost) }
    }

    @Before fun setup(): Unit = onMain {
        LumoSupport.clearHome(); LumoSupport.endSession()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        app.getSharedPreferences("main_chat_task", 0).edit().clear().commit()
        WorkspaceStore.refresh(app); ChatHistoryStore.deleteAll(app)
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
        LocalAiPreferences.setSelectedProvider(app, "local")
        LumoSupport.resetHome(app)
    }
    @After fun cleanup(): Unit = onMain {
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
        LumoSupport.clearHome(); ChatHistoryStore.deleteAll(app)
        GhostPreferences.setKeepOn(app, false)
    }

    @Test fun explicitGhostRoundTripPreservesUnsentTextWithoutCopyingSentHistory(): Unit = onMain {
        val draft = "Unsent text with a newline\nthat must remain in the editor"
        val ordinary = home()
        ordinary.messages += LumoMessage("user", "Previous submitted ordinary context")
        ordinary.draft = draft
        for (enabled in listOf(true, false)) {
            val previous = home()
            LumoSupport.setGhostHome(app, enabled); settled()
            val next = home()
            assertNotSame(previous, next); assertEquals(enabled, next.ghost)
            assertEquals(draft, next.draft); assertTrue(next.messages.isEmpty())
            assertTrue(next.stagedAttachments.isEmpty()); assertEquals(0, next.submitted)
            assertFalse(next.busy); assertEquals("", previous.draft)
        }
    }

    @Test fun keepGhostPreferenceCarriesCurrentUnsentTextButNeverSubmitsIt(): Unit = onMain {
        val draft = "Current text before enabling the Ghost default"
        home().draft = draft
        LumoSupport.setKeepGhostOn(app, true); settled()
        assertTrue(home().ghost); assertEquals(draft, home().draft)
        assertEquals(0, home().submitted); assertTrue(home().messages.isEmpty())
    }

    @Test fun preferenceIsOffByDefaultAndPersistsOnlyTheDefaultIntent() {
        assertFalse(GhostPreferences.keepOn(app))
        val before = GhostPreferences.revision.value
        GhostPreferences.setKeepOn(app, true)
        assertTrue(app.getSharedPreferences("circle_custom", 0).getBoolean(GhostPreferences.KEY, false))
        assertTrue(GhostPreferences.keepOn(app)); assertEquals(before + 1, GhostPreferences.revision.value)
        GhostPreferences.setKeepOn(app, true)
        assertEquals(before + 1, GhostPreferences.revision.value)
        GhostPreferences.setKeepOn(app, false)
        assertFalse(GhostPreferences.keepOn(app))
    }

    @Test fun newChatDiscardsPrivateMessagesDraftAndStagedOriginalWithoutSaving(): Unit = onMain {
        val previous = ghost()
        val id = requireNotNull(LumoSupport.currentHomeId())
        previous.messages += LumoMessage("user", "Private sent text")
        previous.draft = "Private unsent draft"
        assertTrue(previous.stageAttachment { LumoAttachment("Private original", text = "Private bytes") })
        LumoSupport.resetHome(app); settled()
        val next = home()
        assertFalse(next.ghost); assertFalse(next.noLearning); assertTrue(next.messages.isEmpty())
        assertEquals("", next.draft); assertTrue(next.stagedAttachments.isEmpty()); assertEquals(0, next.submitted)
        assertTrue(previous.ghost); assertTrue(previous.noLearning)
        assertTrue(previous.messages.isEmpty()); assertEquals("", previous.draft); assertTrue(previous.stagedAttachments.isEmpty())
        assertFalse(previous.canExportFiles()); assertFalse(previous.send("Cannot revive"))
        assertNull(ChatHistoryStore.loadForMaintenance(app, id))
    }

    @Test fun ordinaryNewChatStillRequiresTheUserToResolvePendingAttachments(): Unit = onMain {
        val previous = home()
        assertTrue(previous.stageAttachment { LumoAttachment("Unsent ordinary file", text = "Keep this draft") })
        LumoSupport.resetHome(app); settled()
        assertSame(previous, home()); assertEquals(1, previous.stagedAttachments.size)
        assertNotNull(LumoSupport.homePersistenceError)
    }

    @Test fun processRestartDefaultsToOrdinaryWithoutPersistingGhostIdentity(): Unit = onMain {
        val previous = ghost()
        val id = requireNotNull(LumoSupport.currentHomeId())
        previous.messages += LumoMessage("user", "Never restore this")
        LumoSupport.flushHome(app)
        LumoSupport.clearHome()
        val next = home(); settled()
        assertFalse(home().ghost); assertTrue(home().messages.isEmpty()); assertEquals(0, next.submitted)
        assertNotEquals(id, LumoSupport.currentHomeId()); assertNull(ChatHistoryStore.loadForMaintenance(app, id))
        assertTrue(previous.noLearning); assertFalse(previous.canExportFiles())
    }

    @Test fun keepOnImmediatelyOpensGhostAndNewChatKeepsOnlyTheMode(): Unit = onMain {
        val ordinary = home()
        LumoSupport.setKeepGhostOn(app, true); settled()
        val previous = home()
        assertTrue(GhostPreferences.keepOn(app)); assertTrue(previous.ghost); assertNotSame(ordinary, previous)
        previous.messages += LumoMessage("user", "Discard this private context")
        LumoSupport.resetHome(app); settled()
        assertTrue(home().ghost); assertTrue(home().noLearning); assertTrue(home().messages.isEmpty())
        assertNotSame(previous, home()); assertFalse(previous.canExportFiles()); assertEquals(0, home().submitted)
    }

    @Test fun keepOnRestartOpensEmptyGhostAndLeavesOrdinaryHistoryAvailable(): Unit = onMain {
        val id = requireNotNull(LumoSupport.currentHomeId())
        home().messages += LumoMessage("user", "Saved ordinary history")
        LumoSupport.setKeepGhostOn(app, true); settled()
        assertNotNull(ChatHistoryStore.loadForMaintenance(app, id))
        home().messages += LumoMessage("user", "Private context must not survive")
        LumoSupport.clearHome()
        home(); settled()
        assertTrue(home().ghost); assertTrue(home().messages.isEmpty()); assertEquals(0, home().submitted)
        assertNotNull(ChatHistoryStore.loadForMaintenance(app, id))
    }

    @Test fun freshChatOverrideDoesNotDisableTheDefaultForNextChatOrRestart(): Unit = onMain {
        LumoSupport.setKeepGhostOn(app, true); settled()
        LumoSupport.setGhostHome(app, false); settled()
        assertFalse(home().ghost); assertTrue(GhostPreferences.keepOn(app))
        LumoSupport.transferHome(app, ChatProvider.LUMO); settled()
        assertFalse(home().ghost); assertEquals(ChatProvider.LUMO, home().provider)
        LumoSupport.resetHome(app); settled()
        assertTrue(home().ghost)
        LumoSupport.setGhostHome(app, false); settled()
        LumoSupport.clearHome(); home(); settled()
        assertTrue(home().ghost)
    }

    @Test fun turningDefaultOffNeverDeprivatizesTheCurrentGhost(): Unit = onMain {
        LumoSupport.setKeepGhostOn(app, true); settled()
        val previous = home()
        previous.messages += LumoMessage("user", "Still private")
        LumoSupport.setKeepGhostOn(app, false)
        assertFalse(GhostPreferences.keepOn(app)); assertSame(previous, home())
        assertTrue(previous.ghost); assertTrue(previous.noLearning); assertEquals("Still private", previous.messages.single().text)
        LumoSupport.flushHome(app); LumoSupport.refreshHistory(app)
        assertTrue(ChatHistoryStore.chats.value.isEmpty())
        LumoSupport.resetHome(app); settled()
        assertFalse(home().ghost); assertFalse(previous.canExportFiles()); assertTrue(previous.noLearning)
    }

    @Test fun taskExitDiscardsGhostAndReentryUsesTheDefaultWithoutTouchingIndependentOwners(): Unit = onMain {
        val assistant = LumoSupport.createAssistantSession(app)
        try {
            val independent = requireNotNull(LumoSupport.conversation(assistant))
            val previous = ghost()
            previous.messages += LumoMessage("user", "Discard on actual exit")
            LumoSupport.finishHomeTask(app)
            assertNull(LumoSupport.currentHomeId()); assertFalse(previous.canExportFiles()); assertTrue(previous.noLearning)
            assertSame(independent, LumoSupport.conversation(assistant)); assertTrue(independent.canExportFiles())
            LumoSupport.startFreshHomeTask(app); assertFalse(home().ghost)
            LumoSupport.setKeepGhostOn(app, true); settled()
            val persistent = home()
            persistent.messages += LumoMessage("user", "Mode only, not private contents")
            LumoSupport.finishHomeTask(app); LumoSupport.startFreshHomeTask(app)
            assertTrue(home().ghost); assertTrue(home().messages.isEmpty()); assertFalse(persistent.canExportFiles())
        } finally { LumoSupport.closeAssistant(assistant) }
    }

    @Test fun taskExitCancelsPendingGhostCreationWithoutDroppingOrdinaryHistory(): Unit = onMain {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val ordinary = home()
        val ordinaryId = requireNotNull(LumoSupport.currentHomeId())
        ordinary.messages += LumoMessage("user", "Keep ordinary content")
        LumoSupport.saveChat = { context, record -> entered.complete(Unit); release.await(); ChatHistoryStore.save(context, record) }
        LumoSupport.setKeepGhostOn(app, true)
        entered.await(); assertTrue(LumoSupport.homeLoading)
        LumoSupport.finishHomeTask(app)
        release.complete(Unit)
        withTimeout(10_000) {
            while (ChatHistoryStore.loadForMaintenance(app, ordinaryId) == null) delay(10)
        }
        assertSame(ordinary, home()); assertFalse(home().ghost); assertFalse(LumoSupport.homeLoading)
        assertTrue(GhostPreferences.keepOn(app))
        LumoSupport.startFreshHomeTask(app); settled(); assertTrue(home().ghost)
    }

    @Test fun nonFinishingAndStaleTaskCallbacksCannotDiscardTheCurrentPrivateOwner(): Unit = onMain {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val token = MainChatTaskSession.enter(activity, null)
            home()
            val previous = ghost()
            MainChatTaskSession.finish(activity, token)
            assertSame(previous, home()); assertTrue(previous.canExportFiles())
            activity.finish()
            MainChatTaskSession.finish(activity, "7abe1544-793a-433d-916d-cf919e4a185d")
            assertSame(previous, home()); assertTrue(previous.canExportFiles())
            MainChatTaskSession.finish(activity, token)
            assertNull(LumoSupport.currentHomeId()); assertFalse(previous.canExportFiles()); assertTrue(previous.noLearning)
            assertFalse(home().ghost)
            val newer = ghost()
            MainChatTaskSession.finish(activity, token)
            assertSame(newer, home()); assertTrue(newer.canExportFiles())
        } finally { controller.pause().stop().destroy() }
    }
}
