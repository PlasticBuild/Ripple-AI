package com.plasticbuild.ripple

import android.os.Looper
import kotlinx.coroutines.*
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ReplySourceConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun prepare() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
    }
    private suspend fun pumpUntil(condition: () -> Boolean) = withTimeout(10_000) {
        while (!condition()) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
    }
    private fun <T> onMain(block: suspend () -> T): T = runBlocking {
        val owner = SupervisorJob()
        val task = CoroutineScope(owner + Dispatchers.Main.immediate).async { block() }
        try { pumpUntil { task.isCompleted }; task.await() }
        finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun await(condition: () -> Boolean) = runBlocking { pumpUntil(condition) }

    @Test fun streamingStopAndLaterModelSelectionKeepTheOriginalReplyHeader() {
        LumoModelSettings.set(app, LumoModel.MAX)
        val calls = AtomicInteger()
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LUMO,
            completion = ChatCompletionBackend { _, _, _, _, update ->
                if (calls.incrementAndGet() == 1) {
                    update("Synthetic first sentence.")
                    awaitCancellation()
                }
                "Synthetic second answer."
            })
        try {
            assertTrue(onMain { chat.send("Explain a synthetic topic") })
            await { chat.streaming.isNotBlank() }
            assertEquals(ReplySource.lumo(LumoModel.MAX), chat.streamingReplySource)
            onMain { LumoModelSettings.set(app, LumoModel.LITE) }
            assertEquals(ReplySource.lumo(LumoModel.MAX), chat.historyMessages().last().replySource)
            onMain { chat.stop() }
            assertEquals(ReplySource.lumo(LumoModel.MAX), chat.messages.last().replySource)
            assertTrue(onMain { chat.send("Explain the synthetic follow-up") })
            await { !chat.busy }
            val replies = chat.messages.filter { it.role == "assistant" }
            assertEquals(listOf(ReplySource.lumo(LumoModel.MAX), ReplySource.lumo(LumoModel.LITE)), replies.map { it.replySource })
        } finally { onMain { chat.close() } }
    }
    @Test fun aNewDispatchCannotRelabelOldDisplayedTextAndAStaleDispatchCannotRenameTheNextTurn() {
        LumoModelSettings.set(app, LumoModel.MAX)
        val calls = AtomicInteger()
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LUMO,
            completion = ChatCompletionBackend { _, _, _, _, update ->
                if (calls.incrementAndGet() == 1) { update("Displayed text from the first dispatch."); awaitCancellation() }
                "Completed second dispatch."
            })
        // Exercise the actual request-generation guard and text/source pairing, with no transport or model.
        val generation = LumoConversation::class.java.getDeclaredField("generation").apply { isAccessible = true }
        val report = LumoConversation::class.java.getDeclaredMethod("recordReplySource", java.lang.Long.TYPE, ReplySource::class.java)
            .apply { isAccessible = true }
        try {
            assertTrue(onMain { chat.send("Explain this synthetic example") })
            await { chat.streaming.isNotBlank() }
            val firstTurn = generation.getLong(chat)
            onMain { report.invoke(chat, firstTurn, ReplySource.BRAVE) }
            assertEquals("The new dispatch has not supplied replacement text", ReplySource.lumo(LumoModel.MAX), chat.streamingReplySource)
            assertEquals(ReplySource.lumo(LumoModel.MAX), chat.historyMessages().last().replySource)
            onMain { chat.stop(); LumoModelSettings.set(app, LumoModel.LITE) }
            assertEquals(ReplySource.lumo(LumoModel.MAX), chat.messages.last().replySource)
            assertTrue(onMain { chat.send("Continue the synthetic example") })
            await { !chat.busy }
            onMain { report.invoke(chat, firstTurn, ReplySource.BRAVE) }
            assertEquals(ReplySource.lumo(LumoModel.LITE), chat.messages.last().replySource)
            assertEquals(ReplySource.lumo(LumoModel.LITE), chat.streamingReplySource)
        } finally { onMain { chat.close() } }
    }

    @Test fun explicitRetryCapturesItsActualNewDispatchWithoutRelabellingEarlierReplies() {
        LumoModelSettings.set(app, LumoModel.MAX)
        val calls = AtomicInteger()
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LUMO,
            completion = ChatCompletionBackend { _, _, _, _, _ ->
                if (calls.incrementAndGet() == 1) throw IOException("Synthetic first attempt failed")
                "Synthetic retry answer."
            })
        val original = LumoMessage("assistant", "Synthetic earlier local reply",
            replySource = ReplySource("local", "Local AI", "fast.gguf", "Fast model"))
        try {
            onMain { chat.restore(listOf(original), "") }
            assertTrue(onMain { chat.send("Explain another synthetic topic") })
            await { !chat.busy }; assertNotNull(chat.error)
            onMain { LumoModelSettings.set(app, LumoModel.LITE); chat.retry() }
            await { !chat.busy && calls.get() == 2 }
            assertNull(chat.error)
            assertEquals(original, chat.messages.first())
            assertEquals(ReplySource.lumo(LumoModel.LITE), chat.messages.last().replySource)
        } finally { onMain { chat.close() } }
    }
}
