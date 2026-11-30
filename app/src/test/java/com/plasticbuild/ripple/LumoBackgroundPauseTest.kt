package com.plasticbuild.ripple

import android.app.Application
import android.content.ComponentCallbacks2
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
class LumoBackgroundPauseTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    // Robolectric replaces RuntimeEnvironment's Application between test methods,
    // while this production singleton can remain initialized in a reused sandbox.
    // Dispatch synthetic memory events through the Application that actually owns
    // the real callbacks. Read ownership only: do not reset the runtime, register
    // duplicate callbacks, or invoke its request gate directly. The conversations
    // and policy preferences still use this test's current Application.
    private val runtimeApplication: Application by lazy {
        LocalVisionRuntime.initialize(app)
        val field = LocalVisionRuntime::class.java.getDeclaredField("application")
            .apply { isAccessible = true }
        val registered = field.get(LocalVisionRuntime) as? Application
            ?: throw AssertionError("Runtime did not register an Application owner")
        println("LOCAL_PAUSE_CALLBACK_OWNER sameApplication=${registered === app}")
        registered
    }
    private fun <T> onMain(block: suspend () -> T): T = runBlocking {
        val owner = SupervisorJob()
        val result = CoroutineScope(owner + Dispatchers.Main.immediate).async { block() }
        try {
            pumpUntil { result.isCompleted }
            result.await()
        } finally {
            owner.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private suspend fun pumpUntil(check: () -> Boolean) {
        // Host clock, independent of Main's paused scheduler; cancellation is drained by onMain.
        withTimeout(10_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
        }
    }
    private fun awaitCondition(stage: String, state: () -> String = { "" }, check: () -> Boolean) = runBlocking {
        println("LOCAL_PAUSE_STAGE start: $stage")
        try { pumpUntil(check) }
        catch (timeout: TimeoutCancellationException) {
            throw AssertionError("Timed out at $stage; ${state()}", timeout)
        }
        println("LOCAL_PAUSE_STAGE passed: $stage")
    }
    private fun state(chat: LumoConversation) = "busy=${chat.busy}, preparing=${chat.preparing}, error=${chat.error}, notice=${chat.retryNotice}, submitted=${chat.submitted}, messages=${chat.messages.size}"

    /** Actual registered runtime callbacks and conversation ownership, with no model/network. */
    @Test fun localPauseRetriesExactlyOnceAndIntentionalCancellationsStayQuiet() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().clear().commit()
        // This covers Local AI's foreground-exit pause, not background replies.
        ForegroundReplyFixture.pin(app)
        val calls = AtomicInteger()
        val histories = mutableListOf<List<LumoMessage>>()
        val entered = CompletableDeferred<Unit>()
        val attachment = LumoAttachment("Synthetic note", text = "Synthetic reference only")
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, history, _, _, _ ->
                synchronized(histories) { histories += history }
                if (calls.incrementAndGet() == 1) { entered.complete(Unit); awaitCancellation() }
                "Completed synthetic answer"
            })
        try {
            assertTrue(onMain { chat.stageAttachment { attachment } })
            assertTrue(onMain { chat.send("Summarize this synthetic note") })
            awaitCondition("first completion entered", { state(chat) }) { entered.isCompleted }
            onMain { runtimeApplication.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) }
            awaitCondition("first Home cancellation unwound", { state(chat) }) { !chat.busy }
            assertEquals("Paused when the app went into the background. Tap Retry to continue.", chat.retryNotice)
            assertNull("A lifecycle pause must not be classified as a model failure", chat.error)
            assertFalse(chat.preparing); assertNull(chat.progressMessage)
            assertEquals(1, chat.submitted); assertEquals(1, chat.messages.size)
            assertSame(attachment, chat.messages.single().attachments.single())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Returning/idle never retries automatically", 1, calls.get())

            onMain { chat.draft = "A separate unsent follow-up"; chat.retry(explicitOnline = true) }
            awaitCondition("explicit retry completed", { state(chat) }) { !chat.busy }
            assertEquals(2, calls.get()); assertEquals(1, chat.submitted)
            assertEquals(listOf("user", "assistant"), chat.messages.map { it.role })
            assertEquals("Completed synthetic answer", chat.messages.last().text)
            assertEquals("A separate unsent follow-up", chat.draft)
            assertNull(chat.retryNotice)
            // Retry starts a new request-status record; the submitted payload
            // and original attachment must still be identical.
            assertEquals(histories[0].map { it.copy(request = null) }, histories[1].map { it.copy(request = null) })
        } finally { onMain { chat.close() } }

        // All events go to the real registered callback owner, including when
        // earlier test classes initialized it with another Robolectric Application.
        for (action in listOf("conversation-stop", "close", "runtime-stop", "home-then-stop", "home-then-memory",
            "consent-change", "home-then-consent", "local-only-change", "settled-home-then-stop", "settled-home-then-memory", "settled-home-then-conversation-stop")) {
            val active = CompletableDeferred<Unit>()
            val attempts = AtomicInteger()
            val current = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                completion = ChatCompletionBackend { _, _, _, _, _ -> attempts.incrementAndGet(); active.complete(Unit); awaitCancellation() })
            try {
                assertTrue(onMain { current.send("Another synthetic request") })
                awaitCondition("$action: completion entered", { state(current) }) { active.isCompleted }
                if (action.startsWith("settled-")) {
                    onMain { runtimeApplication.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) }
                    awaitCondition("$action: Home pause settled", { state(current) }) { !current.busy }
                    assertNotNull(current.retryNotice)
                }
                onMain {
                    when (action) {
                        "conversation-stop" -> current.stop()
                        "close" -> current.close()
                        "runtime-stop" -> LocalVisionRuntime.stop(app)
                        "home-then-stop" -> { runtimeApplication.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN); LocalVisionRuntime.stop(app) }
                        "home-then-memory" -> { runtimeApplication.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN); runtimeApplication.onLowMemory() }
                        "consent-change" -> AssistantHelpSettings.setOnlineEnabled(app, true)
                        "home-then-consent" -> { runtimeApplication.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN); AssistantHelpSettings.setOnlineEnabled(app, true) }
                        "local-only-change" -> ChatRoutingSettings.setLocalOnly(app, true)
                        "settled-home-then-stop" -> LocalVisionRuntime.stop(app)
                        "settled-home-then-memory" -> runtimeApplication.onLowMemory()
                        "settled-home-then-conversation-stop" -> current.stop()
                    }
                }
                awaitCondition("$action: cancellation unwound", { state(current) }) { !current.busy }
                assertNull("$action must not offer lifecycle Retry", current.retryNotice)
                assertEquals("$action must not auto-resume", 1, attempts.get())
                if (action == "close" || action.startsWith("settled-")) {
                    onMain { current.retry(explicitOnline = true) }
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(1, attempts.get())
                    if (action == "close") assertTrue(current.messages.isEmpty())
                }
            } finally {
                onMain { current.close(); AssistantHelpSettings.setOnlineEnabled(app, false); ChatRoutingSettings.setLocalOnly(app, false) }
            }
        }
        val oldEntered = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val oldFinished = CompletableDeferred<Unit>()
        val replaceCalls = AtomicInteger()
        val replaced = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, _ ->
                if (replaceCalls.incrementAndGet() == 1) {
                    oldEntered.complete(Unit)
                    try { withContext(NonCancellable) { releaseOld.await() } }
                    finally { oldFinished.complete(Unit) }
                }
                "Fresh answer"
            })
        try {
            onMain { replaced.send("Old request") }
            awaitCondition("replacement: old completion entered", { state(replaced) }) { oldEntered.isCompleted }
            onMain {
                runtimeApplication.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                replaced.stop()
                assertTrue(replaced.send("New request"))
            }
            awaitCondition("replacement: new completion settled", { state(replaced) }) { !replaced.busy }
            releaseOld.complete(Unit)
            awaitCondition("replacement: old completion released", { state(replaced) }) { oldFinished.isCompleted }
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("An old lifecycle cancellation cannot overwrite the new turn", replaced.retryNotice)
            assertEquals(listOf("Old request", "New request", "Fresh answer"), replaced.messages.map { it.text })
        } finally { releaseOld.complete(Unit); onMain { replaced.close() } }

        // An online chat can own private/local help, but this UX change grants it no retry status/consent.
        val onlineEntered = CompletableDeferred<Unit>()
        onMain { AssistantHelpSettings.setLocalEnabled(app, true) }
        val online = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LUMO,
            completion = ChatCompletionBackend { _, _, _, _, _ -> onlineEntered.complete(Unit); awaitCancellation() })
        try {
            assertTrue(onMain { online.send("Synthetic online request", explicitOnline = true) })
            awaitCondition("online helper: completion entered", { state(online) }) { onlineEntered.isCompleted }
            onMain { runtimeApplication.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) }
            awaitCondition("online helper: Home cancellation unwound", { state(online) }) { !online.busy }
            assertNull(online.retryNotice)
        } finally { onMain { online.close(); AssistantHelpSettings.setLocalEnabled(app, false) } }
    }
}
