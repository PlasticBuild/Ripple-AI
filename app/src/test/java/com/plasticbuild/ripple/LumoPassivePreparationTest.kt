package com.plasticbuild.ripple

import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class LumoPassivePreparationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun onMain(block: () -> Unit) = runBlocking {
        val owner = SupervisorJob()
        val result = CoroutineScope(owner + Dispatchers.Main.immediate).async { block() }
        try { await { result.isCompleted }; result.await() }
        finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun await(check: () -> Boolean) = runBlocking {
        withTimeout(5_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
        }
    }

    @Test fun pausedUnseenReplyRetriesSameUserTurnAndPreservesDraftWithoutImplicitResume() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit(); ForegroundReplyFixture.pin(app)
        val entered = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val historySizes = mutableListOf<Int>()
        val chat = LumoConversation(app, "Synthetic text", null, "Summarize the synthetic text",
            completion = ChatCompletionBackend { _, history, _, _, update ->
                synchronized(historySizes) { historySizes += history.size }
                if (calls.incrementAndGet() == 1) {
                    update("Unseen partial")
                    entered.complete(Unit)
                    awaitCancellation()
                }
                "Complete synthetic answer"
            })
        val owner = CapturePreparationOwner(true)
        try {
            onMain {
                assertTrue(owner.claimBackground(Job()))
                chat.start()
                owner.ownBackground(chat::pausePassivePreparation)
            }
            await { entered.isCompleted && chat.streaming.isNotEmpty() }
            onMain { chat.draft = "Unsent follow-up"; owner.pause() }
            await { !chat.busy }
            assertEquals("Background analysis paused. Tap Retry to continue.", chat.retryNotice)
            assertEquals(1, chat.submitted)
            assertEquals(listOf("user"), chat.messages.map { it.role })
            assertTrue(chat.streaming.isEmpty())
            onMain { owner.resume(); chat.start() }
            assertEquals(1, calls.get())
            onMain { chat.retry(explicitOnline = true) }
            await { !chat.busy && calls.get() == 2 }
            assertEquals(1, chat.submitted)
            assertEquals(listOf(1, 1), historySizes)
            assertEquals(listOf("user", "assistant"), chat.messages.map { it.role })
            assertEquals("Complete synthetic answer", chat.messages.last().text)
            assertEquals("Unsent follow-up", chat.draft)
            assertNull(chat.retryNotice)
        } finally { onMain { owner.close(); chat.close() } }
    }

    @Test fun completedPassiveResultIsRetainedUnchangedOnHome() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit(); ForegroundReplyFixture.pin(app)
        val chat = LumoConversation(app, "Synthetic text", null, "Summarize it",
            completion = ChatCompletionBackend { _, _, _, _, _ -> "Already complete" })
        val owner = CapturePreparationOwner(true)
        try {
            onMain {
                assertTrue(owner.claimBackground(Job()))
                chat.start(); owner.ownBackground(chat::pausePassivePreparation)
            }
            await { chat.messages.any { it.role == "assistant" } && !chat.busy }
            val before = chat.messages.toList()
            onMain { owner.pause(); owner.resume() }
            assertEquals(before, chat.messages.toList())
            assertNull(chat.retryNotice)
            assertEquals(1, chat.submitted)
        } finally { onMain { owner.close(); chat.close() } }
    }

    @Test fun viewedReplyAndExplicitFollowUpLeavePassiveOwnership() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit(); ForegroundReplyFixture.pin(app)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val chat = LumoConversation(app, "Synthetic text", null, "Summarize it",
            completion = ChatCompletionBackend { _, _, _, _, _ -> entered.complete(Unit); release.await(); "Visible answer" })
        val owner = CapturePreparationOwner(true)
        try {
            onMain {
                assertTrue(owner.claimBackground(Job()))
                chat.start(); owner.ownBackground(chat::pausePassivePreparation)
            }
            await { entered.isCompleted }
            onMain { owner.promoteBackground(); owner.pause() }
            assertTrue(chat.busy)
            assertNull(chat.retryNotice)
            release.complete(Unit)
            await { !chat.busy }
            assertEquals("Visible answer", chat.messages.last().text)
        } finally { release.complete(Unit); onMain { owner.close(); chat.close() } }
    }
}
