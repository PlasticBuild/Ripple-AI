package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real installed Fast -> ordinary conversation -> shared chat UI; no synthetic completion. */
@RunWith(AndroidJUnit4::class)
class LocalAnswerStreamingInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun installedFastRendersAGenuinePartialBeforeTheCompletedReply() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Explicit physical QA58 streaming opt-in is required",
            InstrumentationRegistry.getArguments().getString("b58LocalStreamingUi") == "qa58-explicit")
        val app = instrumentation.targetContext.applicationContext
        assertTrue(BuildConfig.DEBUG)
        assertEquals("Never instrument the original application", "com.plasticbuild.ripple.qa58", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa58.test", instrumentation.context.packageName)
        assertTrue("Physical ARM64 only", Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertNull("Host establishes offline state; this fixture never changes radios",
            app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse("Do not overlap model transfers", ModelDownloadWork.hasWork())
        val original = app.getSharedPreferences("circle_custom", 0)
        val originalValues = original.all.toMap()
        assertEquals("Local AI must already be running; do not alter Stop", false, originalValues["local_ai_stopped"])
        assertEquals("This fixture measures the installed CPU path", RustInferenceWorkerBackend.CPU, LocalInferencePreferences.backend(app))
        assertEquals(RustInferenceWorkerCache.DENSE, LocalInferencePreferences.cache(app))
        val active = LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
        assertEquals("Exclusive local request lease required", 0L, active.get())
        val profile = LocalModelCatalog.smallestProfile
        val files = requireNotNull(LocalModelManager.installedModel(app, profile.id)) {
            "Install the public Fast pack explicitly before this test; no downloads are started."
        }
        LocalVisionRuntime.initialize(app)
        assertFalse("Do not resume a stopped engine", LocalVisionRuntime.paused.value)

        val prefix = "stream-ui-${UUID.randomUUID()}-"
        val names = mutableSetOf<String>()
        val isolated = object : ContextWrapper(compose.activity) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(names) { names += name }
                return app.getSharedPreferences(prefix + name, mode)
            }
        }
        val prefs = isolated.getSharedPreferences("circle_custom", 0)
        assertTrue(prefs.edit().putString("local_ai_model_profile", profile.id)
            .putBoolean("local_ai_automatic_model", false).putBoolean("local_ai_fusion", false)
            .putBoolean("local_ai_stopped", false).putBoolean("chat_history_saving", false)
            .putBoolean("user_memory_enabled", false).putBoolean("user_memory_auto", false)
            .putBoolean(WorkspaceStore.ENABLED_KEY, false).putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean(AssistantHelpSettings.LOCAL_KEY, false).putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
            .putBoolean(BackgroundResponseSettings.KEY, false).putBoolean(LocalAnswerStreaming.KEY, true)
            .putBoolean(LocalReplyLimitPreferences.THINKING_KEY, true).commit())
        OnlineMediaSettings.setMode(isolated, OnlineMediaMode.ERASE_METADATA)
        val fixtureValues = prefs.all.toMap()
        var chat: LumoConversation? = null
        var partial = ""
        var partialMs = -1L
        var terminalMs = -1L
        var partialObservedWhileBusy = false
        var joined = false
        var passed = false
        var primary: Throwable? = null
        val start = SystemClock.elapsedRealtime()
        try {
            compose.runOnUiThread {
                chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                    initiallyNoLearning = true)
            }
            val current = requireNotNull(chat)
            compose.setContent {
                CompositionLocalProvider(LocalContext provides isolated) {
                    MaterialTheme {
                        Surface(Modifier.fillMaxSize()) {
                            LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null,
                                conversationOverride = current, voiceActive = false, hostBraveWebsite = false)
                        }
                    }
                }
            }
            compose.runOnIdle { current.send(QUESTION) }
            compose.waitUntil(remaining(start)) { current.streaming.isNotBlank() || !current.busy }
            compose.runOnIdle {
                assertTrue("A genuine partial must arrive before terminal completion", current.busy)
                assertNull("The public local request must succeed without helper fallback", current.error)
                assertTrue(current.messages.none { it.role == "assistant" })
                assertTrue("The native runtime owner must still be active at prefix capture", active.get() > 0L)
                partial = current.streaming
                assertTrue(partial.isNotBlank())
                assertEquals(LocalModelExecutionPhase.ANSWER, current.localModelExecution?.phase)
                assertEquals(profile.revision, current.localModelExecution?.revision)
                partialMs = SystemClock.elapsedRealtime() - start
            }
            val renderedPrefix = lumoLinkedText(partial, Color.Unspecified) { }.text
            assertTrue(renderedPrefix.isNotBlank())
            compose.onNode(hasText(renderedPrefix, substring = true) and hasAnyAncestor(hasTestTag("chat-response")),
                useUnmergedTree = true).assertIsDisplayed()
            compose.runOnIdle {
                // This second live check makes a final-only render insufficient to pass.
                assertTrue("The rendered prefix must be witnessed while generation is still active", current.busy)
                assertTrue(current.messages.none { it.role == "assistant" })
                assertTrue("The rendered prefix must precede native request retirement", active.get() > 0L)
                partialObservedWhileBusy = true
            }
            compose.waitUntil(remaining(start)) { !current.busy }
            compose.runOnIdle {
                terminalMs = SystemClock.elapsedRealtime() - start
                assertNull("Native completion must succeed, not just clear busy", current.error)
                val final = current.messages.single { it.role == "assistant" }.text
                assertTrue("Completed answer must retain the actual rendered prefix", final.startsWith(partial))
                assertTrue("A final-only render cannot count as a partial", final.length > partial.length)
                assertEquals("No attachment or tool operation was requested", 0, current.messages.sumOf { it.attachments.size })
                assertEquals("No provider switch", ChatProvider.LOCAL, current.provider)
                assertEquals("No online helper approval", null, current.onlineConsentPending)
                assertTrue(current.braveWebsite.pending == null)
            }
            passed = true
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            var cleanupFailure: Throwable? = null
            try {
                compose.runOnUiThread { chat?.close() }
                // Exact model owner cancellation and worker join precede fixture deletion.
                runBlocking { withTimeout(12_000) { LocalVisionRuntime.withModelReleased(files.modelPath, files.projectorPath) { Unit } } }
                joined = true
                assertEquals(0L, active.get())
                assertEquals("Installed Fast pack is untouched", files, LocalModelManager.installedModel(app, profile.id))
                assertEquals("Original QA preferences remain exact", originalValues, original.all.toMap())
                assertEquals("Isolated settings were not modified during inference", fixtureValues, prefs.all.toMap())
                assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
                synchronized(names) { names.toList() }.forEach { app.deleteSharedPreferences(prefix + it) }
            } catch (failure: Throwable) { cleanupFailure = failure }
            instrumentation.sendStatus(2, Bundle().apply {
                putString("ripple58LocalStreamingUi", JSONObject().put("schema", 1).put("syntheticOnly", true)
                    .put("bodyPassed", passed).put("partialRenderedWhileBusy", partialObservedWhileBusy)
                    .put("partialCharacters", partial.length).put("partialMs", partialMs).put("terminalMs", terminalMs)
                    .put("joinedRetirement", joined).put("backend", "cpu").put("cache", "dense")
                    .put("profile", "fast").put("requestBudgetMillis", BUDGET_MS)
                    .put("requiresJUnitAndHostStatePass", true).toString())
            })
            cleanupFailure?.let { failure ->
                if (primary != null) primary.addSuppressed(failure) else throw AssertionError("Streaming fixture cleanup failed", failure)
            }
        }
    }

    private fun remaining(start: Long): Long = (BUDGET_MS - (SystemClock.elapsedRealtime() - start)).also {
        assertTrue("The actual conversation must finish inside the 90-second budget", it > 0)
    }

    private companion object {
        const val BUDGET_MS = 90_000L
        const val QUESTION = "Describe the water cycle in one paragraph of about 120 words."
    }
}
