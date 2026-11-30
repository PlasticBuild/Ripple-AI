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

/** Build 60: the recovery preview is display-only. It never enters history, saves, Stop or the final reply. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class Build60RecoveryPreviewConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val kept = "Apples grow on trees."
    private val answer = "An apple is a fruit."
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).commit()
        ForegroundReplyFixture.pin(app)
    }

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val task = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(20_000) { while (!task.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) } }
            task.await()
        } finally { scope.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun until(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(1) }

    /** Emulates the recovery path: the failed local answer's candidate is published while a helper waits. */
    private fun chat(release: CompletableDeferred<Unit>, captured: CompletableDeferred<LocalRecoveryPreview>) =
        LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, update ->
                val preview = requireNotNull(currentCoroutineContext()[LocalRecoveryPreview]) { "Owner must install a preview" }
                captured.complete(preview)
                preview.offer(kept); preview.publish()
                try { release.await() } finally { preview.clear() }
                update(answer); answer
            })

    private fun LumoConversation.anywhere(text: String) =
        messages.any { it.text.contains(text) } || historyMessages().any { it.text.contains(text) } || streaming.contains(text)

    @Test fun previewIsVisibleWhileWaitingButNeverSavedAndTheVerifiedAnswerReplacesIt() = onMain {
        val release = CompletableDeferred<Unit>(); val captured = CompletableDeferred<LocalRecoveryPreview>()
        val owner = chat(release, captured)
        try {
            assertTrue(owner.send("What is an apple?"))
            until { owner.recoveryPreview.isNotEmpty() }
            assertEquals(kept, owner.recoveryPreview); assertTrue(owner.busy)
            assertFalse("History, periodic saves and transfer read historyMessages()", owner.anywhere(kept))
            release.complete(Unit); until { !owner.busy }
            assertEquals(answer, owner.messages.last().text)
            assertEquals("", owner.recoveryPreview); assertFalse(owner.anywhere(kept))
        } finally { owner.close() }
    }

    @Test fun stopDropsThePreviewInsteadOfFreezingItAsAReplyAndLateCallbacksAreIgnored() = onMain {
        val release = CompletableDeferred<Unit>(); val captured = CompletableDeferred<LocalRecoveryPreview>()
        val owner = chat(release, captured)
        try {
            assertTrue(owner.send("What is an apple?"))
            until { owner.recoveryPreview.isNotEmpty() }
            owner.stop()
            assertEquals("", owner.recoveryPreview)
            assertTrue(owner.messages.none { it.role == "assistant" })
            assertFalse(owner.anywhere(kept))
            // A late publish from the superseded turn cannot bring it back.
            captured.await().apply { offer(kept); publish() }
            shadowOf(Looper.getMainLooper()).idle(); delay(10)
            assertEquals("", owner.recoveryPreview); assertFalse(owner.anywhere(kept))
        } finally { owner.close() }
    }

    @Test fun closingTheChatForHandoffOrSwitchKeepsNoPreview() = onMain {
        val release = CompletableDeferred<Unit>(); val captured = CompletableDeferred<LocalRecoveryPreview>()
        val owner = chat(release, captured)
        assertTrue(owner.send("What is an apple?"))
        until { owner.recoveryPreview.isNotEmpty() }
        val transferred = owner.historyMessages()
        owner.close()
        assertTrue(transferred.none { it.text.contains(kept) })
        assertEquals("", owner.recoveryPreview)
    }
}
