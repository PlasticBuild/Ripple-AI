package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Physical QA59 CPU check that the real Home conversation passes the visible-reply token budget to
 * native generation: default 300-character cohort, then Thinking cohort, on the manual Fast pack. */
@RunWith(AndroidJUnit4::class)
class LocalReplyTokenBudgetBuild59InstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun defaultVisibleReplyBoundsActualNativeOutputTokensWhileThinkingKeepsDefault() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit physical QA59 reply token budget opt-in is required",
            args.getString("b59LocalReplyTokenBudget") == "qa59-explicit")
        val onlineArgument = args.getString("b59LocalReplyTokenBudgetAllowOnlineDevice")
        require(onlineArgument == null || onlineArgument == "qa59-explicit")
        val onlineDeviceAllowed = onlineArgument == "qa59-explicit"
        val app = instrumentation.targetContext.applicationContext
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(135, BuildConfig.VERSION_CODE)
        assertTrue("Physical ARM64 only", Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        var deviceNetworkPresent = false
        fun checkNetwork(phase: String) {
            val present = app.getSystemService(ConnectivityManager::class.java).activeNetwork != null
            if (present) deviceNetworkPresent = true
            if (!onlineDeviceAllowed) assertFalse("Host establishes offline state ($phase)", present)
        }
        checkNetwork("start")
        assertFalse(ModelDownloadWork.hasWork())
        val original = app.getSharedPreferences("circle_custom", 0)
        val originalValues = original.all.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        assertTrue(!originalValues.containsKey(STOP_KEY) || originalValues[STOP_KEY] == false)
        assertTrue(originalValues[DEBUG_ENABLED] in listOf(null, false))
        assertTrue(originalValues[DEBUG_RECORDING] in listOf(null, false))
        assertFalse(DebugDiagnostics.status.value.enabled)
        val processes = app.getSystemService(ActivityManager::class.java)
        assertFalse("Do not interrupt another QA inference owner", processes.runningAppProcesses.orEmpty().any {
            it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
        })
        val active = LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
        assertEquals(0L, active.get())
        val clientField = LocalVisionRuntime::class.java.getDeclaredField("inferenceClient").apply { isAccessible = true }
        val loadedModel = LocalVisionRuntime::class.java.getDeclaredField("loadedModel").apply { isAccessible = true }
            .get(LocalVisionRuntime) as java.util.concurrent.atomic.AtomicReference<*>
        fun ownerPresent() = active.get() != 0L || clientField.get(LocalVisionRuntime) != null || loadedModel.get() != null
        assertFalse("Start with no runtime worker owner", ownerPresent())
        assertTrue(LocalInferencePreferences.backend(app) in setOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.AUTOMATIC))
        val fast = LocalModelCatalog.smallestProfile
        val fastFiles = requireNotNull(LocalModelManager.installedModel(app, fast.id)) { "Install the pinned Fast pack first; this test never downloads." }
        // Joined release only when a runtime owner exists. withModelReleased never preloads, but an
        // ownerless failure needs no release call; either way the retired contract is then asserted.
        var releaseCalls = 0
        fun releaseOwner() {
            if (ownerPresent()) {
                releaseCalls++
                runBlocking { withTimeout(12_000) { LocalVisionRuntime.withModelReleased(fastFiles.modelPath, fastFiles.projectorPath) { Unit } } }
            }
            assertFalse("Runtime lease, client and loaded-model record must be clear after release", ownerPresent())
        }
        val installedBefore = installedSnapshot(app, fast, fastFiles)
        LocalVisionRuntime.initialize(app)
        assertFalse(LocalVisionRuntime.paused.value)

        val prefix = "reply59-budget-${UUID.randomUUID()}-"
        val names = mutableSetOf<String>()
        val isolated = object : ContextWrapper(compose.activity) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val owned = prefix + name
                synchronized(names) { names += owned }
                return app.getSharedPreferences(owned, mode)
            }
        }
        val prefs = isolated.getSharedPreferences("circle_custom", 0)
        val diagnosticRoot = File(app.noBackupFilesDir.canonicalFile, prefix + "journal")
        assertFalse(diagnosticRoot.exists())
        val diagnosticCache = File(diagnosticRoot, "cache")
        val diagnosticContext = object : ContextWrapper(isolated) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = diagnosticRoot
            override fun getCacheDir(): File = diagnosticCache
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val owned = prefix + "journal-" + name
                synchronized(names) { names += owned }
                return app.getSharedPreferences(owned, mode)
            }
        }
        var shown by mutableStateOf<LumoConversation?>(null)
        var chat: LumoConversation? = null
        val cohorts = JSONArray()
        val seen = mutableSetOf<Int>()
        var diagnosticOwned = false
        var diagnosticRestored = false
        var joined = false
        var bodyPassed = false
        var primary: Throwable? = null
        try {
            assertTrue(prefs.edit().putString("local_ai_model_profile", fast.id).putBoolean("local_ai_automatic_model", false)
                .putBoolean("local_ai_fusion", false).putBoolean(STOP_KEY, false).putBoolean("chat_history_saving", false)
                .putBoolean("user_memory_enabled", false).putBoolean("user_memory_auto", false)
                .putBoolean(WorkspaceStore.ENABLED_KEY, false).putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
                .putBoolean(AssistantHelpSettings.LOCAL_KEY, false).putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
                .putBoolean(BackgroundResponseSettings.KEY, false).putBoolean(LocalAnswerStreaming.KEY, true)
                .putBoolean(MultiRequestPlanPreferences.KEY, false).commit())
            assertFalse(prefs.contains(LocalReplyLimitPreferences.LIMIT_KEY))
            assertFalse(LocalModelManager.automatic(isolated))
            assertEquals(fast.id, LocalModelManager.selectedProfile(isolated).id)
            assertTrue(diagnosticRoot.mkdir()); assertTrue(diagnosticCache.mkdir())
            DebugDiagnostics.resetMemoryForTest()
            diagnosticOwned = true
            DebugDiagnostics.setEnabled(diagnosticContext, true)
            assertTrue(DebugDiagnostics.status.value.enabled && DebugDiagnostics.status.value.recording)
            compose.setContent {
                CompositionLocalProvider(LocalContext provides isolated) {
                    MaterialTheme { Surface(Modifier.fillMaxSize()) {
                        shown?.let { conversation -> key(conversation) {
                            LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null, home = true,
                                conversationOverride = conversation, voiceActive = false, hostBraveWebsite = false)
                        } }
                    } }
                }
            }
            for ((thinking, question) in listOf(false to QUESTION, true to QUESTION, false to MAP_REGRESSION_QUESTION)) {
                assertTrue(prefs.edit().putBoolean(LocalReplyLimitPreferences.THINKING_KEY, thinking).commit())
                val policy = LocalReplyLimitPreferences.capture(isolated)
                assertEquals(LocalReplyPolicy(if (thinking) null else LocalReplyLimitPreferences.DEFAULT_LIMIT, thinking), policy)
                val expectedCap = if (thinking) LocalReplyTokenBudget.DEFAULT else 182
                val cohort = JSONObject().put("thinking", thinking).put("question", question).put("expectedOutputTokenCap", expectedCap)
                cohorts.put(cohort)
                compose.runOnUiThread {
                    chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL, initiallyNoLearning = true)
                    shown = chat
                }
                val current = requireNotNull(chat)
                var start = 0L
                compose.runOnIdle { start = SystemClock.elapsedRealtime(); assertTrue(current.send(question)) }
                compose.waitUntil(TURN_BUDGET_MS) { !current.busy }
                val terminalMs = SystemClock.elapsedRealtime() - start
                var error: String? = null
                var answer = ""
                compose.runOnIdle {
                    error = current.error
                    answer = current.messages.lastOrNull()?.takeIf { it.role == "assistant" }?.text.orEmpty()
                    assertFalse("Ordinary synthetic requests must not invoke Maps", current.messages.lastOrNull()?.tools.orEmpty().contains("Maps"))
                }
                val rows = readJournal(diagnosticRoot)
                val starts = rows.filter { it.event == DiagnosticEvent.INFERENCE_START && it.sequence !in seen }
                seen += starts.map { it.sequence }
                val ends = starts.mapNotNull { start -> rows.firstOrNull { it.inferenceSequence == start.sequence && it.event == DiagnosticEvent.INFERENCE_END } }
                val dispatches = starts.mapNotNull { start -> rows.firstOrNull { it.inferenceSequence == start.sequence && it.event == DiagnosticEvent.INFERENCE_DISPATCH } }
                cohort.put("terminalMs", terminalMs).put("errorPresent", error != null)
                    .put("errorSample", error?.take(160) ?: JSONObject.NULL)
                    // Internal decisions (e.g. the Maps classifier) are not journaled; a live runtime
                    // owner after the turn shows native work even when nativeRequests is 0.
                    .put("runtimeOwnerAfterTurn", ownerPresent())
                    .put("nativeRequests", starts.size).put("journalEvents", rows.size)
                    .put("requestedOutputTokens", JSONArray(dispatches.map { it.requestedOutputTokens ?: JSONObject.NULL }))
                    .put("models", JSONArray(dispatches.map { it.model.name }))
                    .put("outcomes", JSONArray(ends.map { it.outcome.name }))
                    .put("promptTokens", JSONArray(ends.map { it.promptTokens ?: JSONObject.NULL }))
                    .put("outputTokens", JSONArray(ends.map { it.outputTokens ?: JSONObject.NULL }))
                    .put("visibleCharacters", answer.codePointCount(0, answer.length))
                    .put("answerSample", answer.substring(0, answer.offsetByCodePoints(0, minOf(300, answer.codePointCount(0, answer.length)))))
                checkNetwork("thinking=$thinking")
                assertNull("Real local completion must succeed", error)
                assertTrue(rows.size < DiagnosticJournal.MAX_EVENTS)
                assertEquals("One manual native answer request", 1, starts.size)
                assertEquals(DiagnosticModel.FAST, dispatches.single().model)
                assertEquals(DiagnosticBackend.CPU, dispatches.single().requestedBackend)
                // The admitted native request itself carries the limit: 182 for the default visible
                // reply, the unchanged 256 for Thinking. A naturally short answer cannot pass this.
                val requested = requireNotNull(dispatches.single().requestedOutputTokens) { "Dispatch must record the admitted output limit" }
                assertEquals("Admitted native output limit", expectedCap, requested)
                val end = ends.single()
                assertEquals(DiagnosticOutcome.SUCCESS, end.outcome)
                val outputTokens = requireNotNull(end.outputTokens)
                assertTrue(outputTokens > 0 && requireNotNull(end.promptTokens) > 0)
                assertTrue("Actual native output tokens $outputTokens must not exceed the admitted $requested", outputTokens <= requested)
                if (!thinking) assertTrue(answer.codePointCount(0, answer.length) <= LocalReplyLimitPreferences.DEFAULT_LIMIT)
                compose.runOnUiThread { current.close(); shown = null }
                releaseOwner()
                chat = null
            }
            bodyPassed = true
        } catch (failure: Throwable) {
            primary = failure; throw failure
        } finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
                }
            }
            cleanup {
                compose.runOnUiThread { chat?.close(); shown = null }
                releaseOwner()
                joined = true
            }
            cleanup {
                if (diagnosticOwned) {
                    DebugDiagnostics.setEnabled(diagnosticContext, false)
                    DebugDiagnostics.awaitDiskForTest()
                    assertFalse(File(diagnosticRoot, "diagnostics/events-v1.bin").exists())
                    DebugDiagnostics.resetMemoryForTest()
                    DebugDiagnostics.initialize(app)
                    assertFalse(DebugDiagnostics.status.value.enabled)
                }
                diagnosticRestored = true
            }
            cleanup {
                assertTrue(joined)
                restoreOwnQaResumeBookkeeping(original, originalValues)
                assertEquals("Every original QA preference remains exact", originalValues, original.all.toMap())
            }
            cleanup {
                assertEquals(fastFiles, LocalModelManager.installedModel(app, fast.id))
                assertEquals(installedBefore, installedSnapshot(app, fast, fastFiles))
                checkNetwork("cleanup")
                assertTrue(joined && diagnosticRestored)
                listOf(File(diagnosticCache, "diagnostics"), File(diagnosticRoot, "diagnostics"), diagnosticCache).forEach { directory ->
                    if (directory.exists()) { assertTrue(directory.isDirectory && directory.list()!!.isEmpty()); assertTrue(directory.delete()) }
                }
                if (diagnosticRoot.exists()) { assertTrue(diagnosticRoot.list()!!.isEmpty()); assertTrue(diagnosticRoot.delete()) }
                val owned = synchronized(names) { names.toList() }
                owned.forEach { assertTrue(it.startsWith(prefix)); assertTrue(app.getSharedPreferences(it, 0).edit().commit()) }
                owned.forEach { assertTrue(app.deleteSharedPreferences(it)) }
            }
            instrumentation.sendStatus(2, Bundle().apply {
                putString("ripple59LocalReplyTokenBudget", JSONObject().put("schema", 1).put("syntheticOnly", true)
                    .put("bodyPassed", bodyPassed).put("question", QUESTION).put("profile", fast.id).put("backend", "cpu")
                    .put("cohorts", cohorts).put("joinedRetirement", joined).put("originalDisabledDiagnosticsRestored", diagnosticRestored)
                    .put("onlineDeviceAllowed", onlineDeviceAllowed).put("deviceNetworkPresent", deviceNetworkPresent)
                    .put("finishReasonAvailable", false).put("releaseCalls", releaseCalls)
                    .put("internalDecisionsJournaled", false)
                    .put("scope", "Manual Fast CPU Home conversation; native output-token cap only, no quality or speed claim")
                    .put("requiresJUnitAndHostStatePass", true).toString())
            })
            cleanupFailure?.let { failure ->
                if (primary != null) primary.addSuppressed(failure) else throw AssertionError("Owned fixture cleanup failed", failure)
            }
        }
    }

    private fun readJournal(root: File): List<DiagnosticRow> {
        DebugDiagnostics.awaitDiskForTest()
        val saved = File(root, "diagnostics/events-v1.bin")
        assertTrue(saved.isFile && saved.length() in 16..DiagnosticJournal.MAX_STORED_BYTES.toLong())
        val journal = DiagnosticJournal()
        assertTrue("Actual numeric journal must decode", journal.restore(saved.readBytes()))
        return journal.snapshot()
    }

    private fun installedSnapshot(app: Context, profile: LocalModelProfile, files: LocalModelFiles): List<String> {
        val directory = File(app.noBackupFilesDir.canonicalFile, "local-vision/${profile.directoryName}")
        assertEquals(profile.files.map { it.name }.toSet() + "installed.txt", directory.listFiles()!!.map { it.name }.toSet())
        assertEquals(File(directory, profile.files[0].name).canonicalFile, File(files.modelPath).canonicalFile)
        return (profile.files.map { File(directory, it.name) } + File(directory, "installed.txt")).flatMap {
            assertTrue(it.isFile)
            listOf(it.canonicalPath, it.length().toString(), it.lastModified().toString())
        }
    }

    private fun restoreOwnQaResumeBookkeeping(prefs: SharedPreferences, before: Map<String, *>) {
        val after = prefs.all.toMap()
        if (!before.containsKey(STOP_KEY) && after.containsKey(STOP_KEY)) {
            assertEquals("Never erase a new user Stop", false, after[STOP_KEY])
            assertEquals(before, after - STOP_KEY)
            assertTrue(prefs.edit().remove(STOP_KEY).commit())
        }
        assertEquals(before, prefs.all.toMap())
    }

    private companion object {
        const val TURN_BUDGET_MS = 120_000L
        // Unambiguous ordinary explanation likely to exceed 182 tokens; no place, home, tool or date words.
        // QA27 r1: the earlier "relaxed day at home" planning text was routed to the Maps place classifier
        // ("Name the place in your question…") before any answer request; tracked as a separate core bug.
        const val QUESTION = "Explain, step by step, how to wash, core, slice and eat an apple. Give a short reason for each step and mention two common mistakes to avoid."
        const val MAP_REGRESSION_QUESTION = "Help me plan a relaxed day at home with four activities. Put them in a sensible order, explain why each one comes where it does, and keep the total under eight hours."
        const val STOP_KEY = "local_ai_stopped"
        const val DEBUG_ENABLED = "debug_diagnostics_enabled"
        const val DEBUG_RECORDING = "debug_diagnostics_recording"
    }
}
