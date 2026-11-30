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
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class FunModeConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun setup() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        runBlocking { ProviderRegistry.refresh(app) }
    }
    private fun owner() = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
        completion = ChatCompletionBackend { _, _, _, _, _ -> error("Synchronous draft clarification must not infer") }).also {
        LumoConversation::class.java.getDeclaredField("funModeSession").apply { isAccessible = true }
            .set(it, FunModeSession { 0 })
    }
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val parent = SupervisorJob(); val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(10_000) {
            while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            work.await()
        } } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    /** Observe the real preference callback and suspend so queued Main.immediate work can run. */
    private suspend fun awaitPreferenceRetirement(chat: LumoConversation, change: () -> Unit) {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val keys = mutableListOf<String?>()
        val witness = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> keys += key }
        prefs.registerOnSharedPreferenceChangeListener(witness)
        try {
            change()
            withTimeout(5_000) {
                yield()
                while (keys.none { it == null || it == FunModePreferences.KEY } || chat.funModeNotice != null) delay(10)
            }
        } catch (timeout: TimeoutCancellationException) {
            throw AssertionError("Preference callback did not retire the notice: targetSdk=${app.applicationInfo.targetSdkVersion}, " +
                "callbackKeys=$keys, selected=${FunModePreferences.selection(app)}, noticePresent=${chat.funModeNotice != null}", timeout)
        } finally { prefs.unregisterOnSharedPreferenceChangeListener(witness) }
    }
    private fun send(owner: LumoConversation, voice: Boolean = false) {
        assertTrue(owner.send("add an appointment in 3 days", fromVoice = voice)); assertFalse(owner.busy)
    }
    @Test fun actualTypedAndVoiceMessagesCountOnceAndOldSingletonDismissCannotClearNewEvent() = onMain {
        FunModePreferences.save(app, FunMode.JJ)
        val chat = owner()
        try {
            send(chat); assertNull(chat.funModeNotice)
            send(chat, voice = true); assertNull(chat.funModeNotice)
            send(chat); val first = requireNotNull(chat.funModeNotice)
            assertSame(FunModeNotice.PretendTip, first.notice)
            chat.retry(); assertSame(first, chat.funModeNotice)
            send(chat); send(chat); send(chat)
            val second = requireNotNull(chat.funModeNotice)
            assertNotSame(first, second); assertSame(first.notice, second.notice)
            chat.dismissFunModeNotice(first); assertSame(second, chat.funModeNotice)
            chat.dismissFunModeNotice(second); assertNull(chat.funModeNotice)
        } finally { chat.close() }
    }
    @Test fun selectionChangeStopAndNewConversationRetireRamOnlyNotices() = onMain {
        FunModePreferences.save(app, FunMode.JJ)
        val chat = owner(); val fresh = owner()
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        try {
            repeat(3) { send(chat) }; assertNotNull(chat.funModeNotice)
            awaitPreferenceRetirement(chat) { FunModePreferences.save(app, FunMode.OFF) }
            assertNull(chat.funModeNotice)
            awaitPreferenceRetirement(chat) { FunModePreferences.save(app, FunMode.JJ) }
            send(chat); send(chat); assertNull(chat.funModeNotice)
            send(chat); assertNotNull(chat.funModeNotice)
            chat.stop(); assertNull(chat.funModeNotice)
            send(fresh); send(fresh); assertNull(fresh.funModeNotice)
            assertEquals(before, app.getSharedPreferences("circle_custom", 0).all)
        } finally { chat.close(); fresh.close() }
    }
    @Test fun restoredRowsDoNotCountTowardNewConversationSession() = onMain {
        FunModePreferences.save(app, FunMode.JJ)
        val chat = owner()
        try {
            chat.restore(listOf(LumoMessage("user", "old one"), LumoMessage("assistant", "old answer"),
                LumoMessage("user", "old two"), LumoMessage("assistant", "old answer two")), "")
            send(chat); send(chat); assertNull(chat.funModeNotice)
            send(chat); assertNotNull(chat.funModeNotice)
        } finally { chat.close() }
    }
    @Test fun clearingAllSettingsRetiresAnAlreadyVisibleNotice() = onMain {
        FunModePreferences.save(app, FunMode.JJ)
        val chat = owner()
        try {
            repeat(3) { send(chat) }; assertNotNull(chat.funModeNotice)
            awaitPreferenceRetirement(chat) { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
            assertEquals(FunMode.OFF, FunModePreferences.selection(app))
            assertNull(chat.funModeNotice)
        } finally { chat.close() }
    }
    @Test fun acceptedOrdinaryAnswerReceivesStyleButRetryDoesNotCountAnotherUserMessage() = onMain {
        FunModePreferences.save(app, FunMode.JOHN_JOHN)
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean("assistant_help_enabled", false).commit()
        val prompts = mutableListOf<String>()
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, prompt, _, update ->
                prompts += prompt; update("Known answer."); "Known answer."
            })
        try {
            assertTrue(chat.send("Discuss why stories have endings"))
            withTimeout(10_000) { while (chat.busy) delay(10) }
            assertTrue(prompts.single().contains("Optional final-answer character style"))
            assertTrue(prompts.single().contains("pigeon analogy"))
            assertEquals(1, chat.messages.count { it.role == "user" })
            chat.retry()
            withTimeout(10_000) { while (chat.busy) delay(10) }
            assertEquals(1, chat.messages.count { it.role == "user" })
        } finally { chat.close() }
    }
}
