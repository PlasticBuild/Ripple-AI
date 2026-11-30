package com.plasticbuild.ripple

import android.app.Activity
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException

import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE,shadows=[HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainChatTaskSessionTest {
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
    private suspend fun waitUntil(ready:()->Boolean) {
        withTimeout(10_000) { while (!ready()) delay(10) }
    }
    private suspend fun settled() = waitUntil { !LumoSupport.homeLoading }
    @Before fun setup(): Unit = onMain {
        LumoSupport.clearHome()
        app.getSharedPreferences("circle_custom",0).edit().clear().commit()
        LocalAiPreferences.setSelectedProvider(app,"local")
        LumoSupport.saveChat={context,chat -> ChatHistoryStore.save(context,chat)}
        run { ProviderRegistry.refresh(app); LumoSupport.resetHome(app,ChatProvider.LOCAL) }
    }
    @After fun cleanup(): Unit = onMain {
        LumoSupport.saveChat={context,chat -> ChatHistoryStore.save(context,chat)}
        run { LumoSupport.clearHome() }
    }

    @Test fun newTaskArchivesOldMessagesAndDraftButOpensAnEmptyUnsentChat(): Unit = onMain {
        val oldUrl=LumoSupport.homeUrl(app)
        val oldId=requireNotNull(LumoSupport.currentHomeId())
        val old=requireNotNull(LumoSupport.conversation(oldUrl))
        run {
            old.messages.add(LumoMessage("user","Tell me about the coast"))
            old.messages.add(LumoMessage("assistant","A coast borders the sea."))
            old.draft="An unfinished follow-up"
            LumoSupport.startFreshHomeTask(app)
        }
        settled()
        val next=requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        assertNotEquals(oldUrl,LumoSupport.homeUrl(app));assertTrue(next.messages.isEmpty())
        assertEquals("",next.draft);assertEquals(0,next.submitted);assertFalse(next.busy)
        val saved=requireNotNull(ChatHistoryStore.load(app,oldId))
        assertEquals(listOf("Tell me about the coast","A coast borders the sea."),saved.messages.map { it.text })
        assertEquals("An unfinished follow-up",saved.draft)
        assertFalse(old.send("Closed task cannot send"))
    }

    @Test fun processAlreadyGoneNewTaskDoesNotLoadOldHistoryAutomatically(): Unit = onMain {
        val oldId=requireNotNull(LumoSupport.currentHomeId())
        val old=requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        run { old.messages.add(LumoMessage("user","Archived chat remains available")); LumoSupport.flushHome(app) }
        withTimeout(10_000) { while (ChatHistoryStore.load(app,oldId)==null) { delay(10) } }
        run { LumoSupport.clearHome();LumoSupport.startFreshHomeTask(app) }
        val next=requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        settled();assertTrue(next.messages.isEmpty());assertNotEquals(oldId,LumoSupport.currentHomeId())
        assertNotNull(ChatHistoryStore.load(app,oldId))
        assertFalse(LumoSupport.homeLoading)
    }

    @Test fun acceptedDraftAttachmentStaysInItsOldChatAndNeverEntersTheFreshComposer(): Unit = onMain {
        val oldUrl=LumoSupport.homeUrl(app)
        val oldId=requireNotNull(LumoSupport.currentHomeId())
        val old=requireNotNull(LumoSupport.conversation(oldUrl))
        run { assertTrue(old.stageAttachment { LumoAttachment("Unsent private file",text="PRIVATE DRAFT") }) }
        run { LumoSupport.startFreshHomeTask(app) }
        settled()
        val nextUrl=LumoSupport.homeUrl(app)
        val next=requireNotNull(LumoSupport.conversation(nextUrl))
        assertNotEquals(oldUrl,nextUrl);assertNotSame(old,next)
        assertTrue(next.stagedAttachments.isEmpty());assertTrue(next.messages.isEmpty())
        assertEquals("",next.draft);assertEquals(0,next.submitted);assertFalse(next.busy)
        assertTrue(old.stagedAttachments.isEmpty());assertFalse(old.send("Don't revive"))
        val retained=requireNotNull(ChatHistoryStore.load(app,oldId))
        assertEquals(oldId,retained.id)
        assertTrue(retained.messages.isEmpty())
        assertEquals(listOf("PRIVATE DRAFT"),retained.draftAttachments.map { it.text })
    }

    @Test fun failedArchiveKeepsOriginalForRetryInsteadOfLosingHistory(): Unit = onMain {
        val oldUrl=LumoSupport.homeUrl(app)
        val old=requireNotNull(LumoSupport.conversation(oldUrl))
        run { old.messages.add(LumoMessage("user","Keep this if disk is full")) }
        LumoSupport.saveChat={_,_->throw IOException("Synthetic disk failure")}
        run { LumoSupport.startFreshHomeTask(app) };settled()
        assertEquals(oldUrl,LumoSupport.homeUrl(app));assertSame(old,LumoSupport.conversation(oldUrl))
        assertEquals("Keep this if disk is full",old.messages.single().text)
        assertNotNull(LumoSupport.homePersistenceError);assertEquals(0,old.submitted)
    }

    @Test fun firstRunProviderChoiceIsAppliedBeforeEmptyConversationIsCreated(): Unit = onMain {
        run { LumoSupport.clearHome();LumoSupport.startFreshHomeTask(app) }
        assertNull(LumoSupport.currentHomeId())
        LocalAiPreferences.setSelectedProvider(app,"lumo")
        val next=requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        assertEquals(ChatProvider.LUMO,next.provider);assertTrue(next.messages.isEmpty());assertEquals(0,next.submitted)
    }

    @Test fun newMainTaskDoesNotCloseIndependentScreenSearchOrAssistant(): Unit = onMain {
        val assistant=run { LumoSupport.createAssistantSession(app) }
        try {
            LumoSupport.prepareText(app,"Independent screen search")
            val screen=LumoSupport.currentUrl()
            val screenChat=requireNotNull(LumoSupport.conversation(screen))
            val assistantChat=requireNotNull(LumoSupport.conversation(assistant))
            run { LumoSupport.startFreshHomeTask(app) }
            assertSame(screenChat,LumoSupport.conversation(screen))
            assertSame(assistantChat,LumoSupport.conversation(assistant))
            assertEquals(0,screenChat.submitted);assertEquals(0,assistantChat.submitted)
        } finally { run { LumoSupport.closeAssistant(assistant);LumoSupport.endSession() } }
    }

    @Test fun newTaskKeepsTheExactProtectedOrdinaryResponseWithoutReplayingItsSend(): Unit = onMain {
        BackgroundResponseWork.initialize(app)
        BackgroundResponseSettings.setEnabled(app, true)
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var calls = 0
        LumoSupport.resetHome(app, ChatProvider.LUMO)
        settled()
        val url = LumoSupport.homeUrl(app)
        val chat = requireNotNull(LumoSupport.conversation(url))
        // Reuse the model-free completion injection pattern; the real Send, Work,
        // task policy and conversation are production paths, not fabricated busy/permit flags.
        val field = LumoConversation::class.java.getDeclaredField("completion").apply { isAccessible = true }
        val previous = field.get(chat)
        field.set(chat, ChatCompletionBackend { _, _, _, _, _ ->
            calls++; entered.complete(Unit); release.await(); "Completed original synthetic reply"
        })
        try {
            assertTrue(chat.send("Explain this synthetic topic"))
            waitUntil { entered.isCompleted }
            assertTrue(LumoSupport.hasProtectedHomeResponse(app))
            // A marker for a task that no longer exists forces the real fresh-task branch.
            app.getSharedPreferences("main_chat_task", 0).edit().putInt("task_id", Int.MAX_VALUE)
                .putString("session_token", java.util.UUID.randomUUID().toString()).putInt("boot_count", -1).commit()
            MainChatTaskSession.enter(host.get(), null)
            assertEquals(url, LumoSupport.homeUrl(app)); assertSame(chat, LumoSupport.conversation(url))
            assertEquals(1, calls); assertEquals(1, chat.submitted); assertTrue(chat.busy)
            release.complete(Unit)
            waitUntil { !chat.busy }
            assertEquals("Completed original synthetic reply", chat.messages.last().text)
            assertEquals(1, calls); assertFalse(LumoSupport.hasProtectedHomeResponse(app))
        } finally {
            release.complete(Unit); chat.stop(); field.set(chat, previous)
            BackgroundResponseWork.cancelAll("Task continuation fixture finished")
            host.pause().stop().destroy()
            app.getSharedPreferences("main_chat_task", 0).edit().clear().commit()
        }
    }
}
