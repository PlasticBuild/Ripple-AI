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
import android.view.WindowManager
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
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real installed public Qwen -> ordinary conversation -> shared chat UI; no fake completion. */
@RunWith(AndroidJUnit4::class)
class QwenConversationStreamingBuild59InstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun installedQwenRendersAGenuinePartialThenACompleteEatingInstruction() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Explicit physical QA59 Qwen conversation opt-in is required",
            InstrumentationRegistry.getArguments().getString("b59QwenConversationUi") == "qa59-explicit")
        val costArgument = InstrumentationRegistry.getArguments().getString("b59QwenNativeCost")
        require(costArgument == null || costArgument == "qa59-explicit")
        val captureNativeCost = costArgument == "qa59-explicit"
        val latencyCohort = InstrumentationRegistry.getArguments().getString("b59QwenSharedClock")
        require(latencyCohort == null || latencyCohort in setOf("cold", "warm"))
        require(latencyCohort == null || captureNativeCost) { "Shared-clock capture also requires the existing numeric native-cost capture" }
        val app = instrumentation.targetContext.applicationContext
        assertTrue(BuildConfig.DEBUG)
        assertEquals("Never instrument the original application", "com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertTrue("Physical ARM64 only", Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertNull("Host establishes offline state; this fixture never changes radios",
            app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse("Do not overlap model transfers", ModelDownloadWork.hasWork())
        val original = app.getSharedPreferences("circle_custom", 0)
        val originalValues = original.all.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        if (captureNativeCost) {
            assertTrue("Do not disturb an existing diagnostic recording", originalValues[DEBUG_ENABLED] in listOf(null, false))
            assertTrue("Do not disturb an existing diagnostic recording", originalValues[DEBUG_RECORDING] in listOf(null, false))
            assertFalse(DebugDiagnostics.status.value.enabled)
            assertFalse(DebugDiagnostics.status.value.privateBlocked)
        }
        assertTrue("Never clear a saved Stop or malformed setting",
            !originalValues.containsKey(STOP_KEY) || originalValues[STOP_KEY] == false)
        val manager = app.getSystemService(ActivityManager::class.java)
        assertFalse("Do not interrupt another QA inference owner", manager.runningAppProcesses.orEmpty().any {
            it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
        })
        val savedBackend = LocalInferencePreferences.backend(app)
        assertTrue("CPU or saved Automatic policy only", savedBackend in setOf(
            RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.AUTOMATIC))
        assertEquals(RustInferenceWorkerCache.DENSE, LocalInferencePreferences.cache(app))
        val active = LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
        assertEquals("Exclusive local request lease required", 0L, active.get())
        val profile = LocalModelCatalog.qwen35Text
        assertTrue(profile.optionalLarge && !profile.automaticEligible && !profile.supportsImages)
        val files = requireNotNull(LocalModelManager.installedModel(app, profile.id)) {
            "Install the exact public managed Qwen pack explicitly before this test; no downloads are started."
        }
        assertEquals("Text-only Qwen has no projector", "", files.projectorPath)
        val installedBefore = installedSnapshot(app, profile, files)
        // Only this explicit QA fixture owns these three real Application selection keys.
        // Preserve absence/type/value; the full map is compared, never broadly restored.
        assertTrue(!originalValues.containsKey(MODEL_KEY) || originalValues[MODEL_KEY] is String)
        listOf(AUTOMATIC_KEY, FUSION_KEY).forEach { key ->
            assertTrue(!originalValues.containsKey(key) || originalValues[key] is Boolean)
        }
        val globalManualValues = originalValues + mapOf(MODEL_KEY to profile.id,
            AUTOMATIC_KEY to false, FUSION_KEY to false)
        LocalVisionRuntime.initialize(app)
        assertFalse("Do not resume a stopped engine", LocalVisionRuntime.paused.value)

        val prefix = "qwen59-stream-ui-${UUID.randomUUID()}-"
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
            .putBoolean(OptionalModelSettings.KEY, true)
            .putBoolean(LocalReplyLimitPreferences.THINKING_KEY, false).commit())
        // Default limit is exercised by absence of the limit key, not a custom prompt.
        assertFalse(prefs.contains(LocalReplyLimitPreferences.LIMIT_KEY))
        assertEquals(LocalReplyPolicy(300, false), LocalReplyLimitPreferences.capture(isolated))
        assertFalse(LocalModelManager.automatic(isolated))
        assertFalse(LocalFusion.enabled(isolated))
        assertTrue(OptionalModelSettings.enabled(isolated))
        assertEquals(profile.id, LocalModelManager.selectedProfile(isolated).id)

        OnlineMediaSettings.setMode(isolated, OnlineMediaMode.ERASE_METADATA)
        val fixtureValues = prefs.all.toMap()
        val diagnosticRoot = File(app.noBackupFilesDir.canonicalFile, prefix + "journal")
        assertEquals(diagnosticRoot.absolutePath, diagnosticRoot.canonicalPath)
        assertFalse(diagnosticRoot.exists())
        val diagnosticCache = File(diagnosticRoot, "cache")
        val diagnosticContext = object : ContextWrapper(isolated) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = diagnosticRoot
            override fun getCacheDir(): File = diagnosticCache
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val owned = "journal-" + name
                synchronized(names) { names += owned }
                return app.getSharedPreferences(prefix + owned, mode)
            }
        }
        val admissionRows = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
        var admissionObserver: java.io.Closeable? = null
        var admissionOverflow = false
        var latency: QaLocalAnswerLatency.Capture? = null
        var latencyValidated = false
        var warmupJoined = false
        var warmupPid = 0
        var warmupMs = -1L
        var diagnosticOwned = false
        var diagnosticRestored = false
        var nativeCost: JSONObject? = null
        var failurePhaseRows = JSONArray()
        var failurePhaseCapture = "NOT_STARTED"
        var chat: LumoConversation? = null
        var partial = ""
        var partialMs = -1L
        var terminalMs = -1L
        var finalCharacters = 0
        var finalInstructionPassed = false
        var originalPrefsPreserved = false
        var globalManualOwned = false
        var fixturePrefsRemoved = false
        var managedModelRetained = false
        var partialObservedWhileBusy = false
        var joined = false
        var passed = false
        var primary: Throwable? = null
        var start = SystemClock.elapsedRealtime()
        try {
            assertEquals("Refuse a concurrent QA preference change before ownership", originalValues, original.all.toMap())
            globalManualOwned = true // A failed synchronous disk commit still changes the in-memory map.
            assertTrue(original.edit().putString(MODEL_KEY, profile.id)
                .putBoolean(AUTOMATIC_KEY, false).putBoolean(FUSION_KEY, false).commit())
            assertEquals(globalManualValues, original.all.toMap())
            assertFalse(LocalModelManager.automatic(app))
            assertFalse(LocalFusion.enabled(app))
            assertEquals(profile.id, LocalModelManager.selectedProfile(app).id)
            if (latencyCohort == "warm") {
                val warmStart = SystemClock.elapsedRealtime()
                // One joined CPU warm-up keeps only these same model weights; the next native request resets its state.
                val warm = runBlocking { withTimeout(60_000L) {
                    LocalVisionRuntime.generate(files.modelPath, files.projectorPath, "Answer briefly.",
                        listOf(LocalVisionMessage("user", QUESTION)), maxOutputTokens = 32) { }
                } }
                assertTrue("Warm-up must return actual answer text", warm.isNotBlank())
                assertEquals("Warm-up must join before the measured Send", 0L, active.get())
                warmupPid = manager.runningAppProcesses.orEmpty().single {
                    it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
                }.pid
                assertTrue(warmupPid > 0)
                warmupMs = SystemClock.elapsedRealtime() - warmStart
                warmupJoined = true
            }
            if (latencyCohort != null) admissionObserver = LocalVisionRuntime.observeTextAdmissionForTest(app) { phase, decision ->
                synchronized(admissionRows) {
                    if (admissionRows.size >= 16) admissionOverflow = true else admissionRows += JSONObject()
                        .put("phase", phase.name).put("reason", decision.reason.name).put("accepted", decision.accepted)
                        .put("sameModel", decision.sameModel).put("availableBytes", decision.availableBytes ?: JSONObject.NULL)
                        .put("coldRequiredBytes", decision.coldRequiredBytes ?: JSONObject.NULL)
                        .put("requiredBytes", decision.requiredBytes ?: JSONObject.NULL)
                        .put("lowMemory", decision.lowMemory).put("thermalStatus", decision.thermalStatus)
                }
            }
            if (captureNativeCost) {
                assertTrue(diagnosticRoot.mkdir())
                assertTrue(diagnosticCache.mkdir())
                // Own only this new numeric journal; original diagnostics stay disabled and unopened.
                DebugDiagnostics.resetMemoryForTest()
                diagnosticOwned = true
                DebugDiagnostics.setEnabled(diagnosticContext, true)
                assertTrue(DebugDiagnostics.status.value.enabled && DebugDiagnostics.status.value.recording)
                assertFalse(DebugDiagnostics.status.value.privateBlocked)
            }
            if (latencyCohort != null) latency = QaLocalAnswerLatency.attach(app)
            val resolved = runBlocking { requireNotNull(LocalModelManager.resolveForTask(isolated, LocalModelTask.CHAT)) }
            assertEquals(profile.id, resolved.profile.id)
            assertFalse(resolved.fusion)
            assertEquals(files, resolved.files)
            val concrete = runBlocking {
                val assets = RustInferenceModelAssets.resolve(app, files.modelPath, files.projectorPath)
                LocalComputePolicy.resolve(RustInferenceWorkerModel(assets.profile, files.modelPath,
                    files.projectorPath, assets.originalAssets, savedBackend, LocalInferencePreferences.cache(app)),
                    LocalModelManager.automatic(app), LocalFusion.enabled(app))
            }
            assertEquals(RustInferenceWorkerProfile.QWEN35_TEXT, concrete.profile)
            assertEquals("The measured Qwen descriptor must resolve to CPU", RustInferenceWorkerBackend.CPU, concrete.backend)
            compose.runOnUiThread {
                // Match production MainActivity before content or input; do not hide the IME.
                compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                assertEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                    compose.activity.window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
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
            compose.runOnIdle {
                assertTrue("Stop takes precedence immediately before the synthetic Send",
                    !original.contains(STOP_KEY) || original.all[STOP_KEY] == false)
                assertFalse(LocalVisionRuntime.paused.value)
                assertTrue(current.noLearning)
                assertTrue(current.messages.isEmpty())
                if (latencyCohort != null) start = SystemClock.elapsedRealtime()
                latency?.let { QaLocalAnswerLatency.mark(it.token, QaLocalAnswerLatency.Stage.SEND) }
                current.send(QUESTION)
            }
            compose.waitUntil(remaining(start)) { current.streaming.isNotBlank() || !current.busy }
            compose.runOnIdle {
                assertNull("The public local request must succeed without helper fallback", current.error)
                assertTrue("A genuine partial must arrive before terminal completion", current.busy)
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
            // A real positive Compose display assertion on the shared clock; an upper-bound witness, not frame presentation time.
            latency?.let { QaLocalAnswerLatency.mark(it.token, QaLocalAnswerLatency.Stage.COMPOSE_DISPLAY_WITNESS) }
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
                latency?.let { QaLocalAnswerLatency.mark(it.token, QaLocalAnswerLatency.Stage.CONVERSATION_TERMINAL) }
                assertNull("Native completion must succeed, not just clear busy", current.error)
                val final = current.messages.single { it.role == "assistant" }.text
                assertTrue("Completed answer must retain the actual rendered prefix", final.startsWith(partial))
                assertEatingInstruction(final)
                finalCharacters = final.codePointCount(0, final.length)
                assertTrue("The ordinary default visible limit applies", finalCharacters <= 300)
                finalInstructionPassed = true
                assertEquals(listOf("user", "assistant"), current.messages.map { it.role })
                assertEquals(QUESTION, current.messages.first().text)
                assertTrue("No tool or online handoff", current.messages.single { it.role == "assistant" }.tools.isEmpty())
                assertTrue("A final-only render cannot count as a partial", final.length > partial.length)
                assertEquals("No attachment or tool operation was requested", 0, current.messages.sumOf { it.attachments.size })
                assertEquals("No provider switch", ChatProvider.LOCAL, current.provider)
                assertEquals("No online helper approval", null, current.onlineConsentPending)
                assertTrue(current.braveWebsite.pending == null)
            }
            if (captureNativeCost) {
                DebugDiagnostics.awaitDiskForTest()
                val saved = File(diagnosticRoot, "diagnostics/events-v1.bin")
                assertEquals(saved.absolutePath, saved.canonicalPath)
                assertTrue(saved.isFile && saved.length() in 16..DiagnosticJournal.MAX_STORED_BYTES.toLong())
                val journal = DiagnosticJournal()
                assertTrue("Actual numeric journal must decode", journal.restore(saved.readBytes()))
                nativeCost = nativeTimeline(journal.snapshot())
            }
            latency?.let { trace ->
                val stamps = trace.snapshot()
                val stages = QaLocalAnswerLatency.Stage.values().toList()
                assertEquals("Every real shared-clock boundary is required", stages.toSet(), stamps.keys)
                assertTrue(stages.zipWithNext().all { (a, b) -> requireNotNull(stamps[a]) <= requireNotNull(stamps[b]) })
                assertTrue(trace.workerPid > 0)
                if (latencyCohort == "warm") {
                    assertTrue(warmupJoined)
                    assertEquals("Warm cohort must retain the actual warmed worker", warmupPid, trace.workerPid)
                }
                val observed = synchronized(admissionRows) { admissionRows.toList() }
                assertFalse("Admission observation must not overflow", admissionOverflow)
                assertEquals("Actual Application manual selection must exercise both admission boundaries",
                    setOf("PREFLIGHT", "DISPATCH"), observed.map { it.getString("phase") }.toSet())
                assertEquals("One measured generation must have one under-mutex dispatch recheck", 1,
                    observed.count { it.getString("phase") == "DISPATCH" })
                assertTrue(observed.all { it.getBoolean("accepted") && it.getString("reason") == "READY" })
                assertTrue("Only a joined same-model warm cohort may claim resident admission credit",
                    observed.all { it.getBoolean("sameModel") == (latencyCohort == "warm") })
                latencyValidated = true
            }
            passed = true
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
                }
            }
            cleanup {
                compose.runOnUiThread { chat?.close() }
                // Exact model owner cancellation and worker join precede fixture deletion.
                runBlocking { withTimeout(12_000) { LocalVisionRuntime.withModelReleased(files.modelPath, files.projectorPath) { Unit } } }
                joined = true
                assertEquals(0L, active.get())
            }
            cleanup { latency?.close() }
            cleanup { admissionObserver?.close() }
            cleanup {
                assertTrue("Never restore global selection while native retirement is unknown", joined)
                assertEquals(0L, active.get())
                if (globalManualOwned) {
                    // Refuse all concurrent changes, including a new Stop; never overwrite them.
                    restoreOwnQaResumeBookkeeping(original, globalManualValues)
                    val editor = original.edit()
                    listOf(MODEL_KEY, AUTOMATIC_KEY, FUSION_KEY).forEach { key ->
                        if (!originalValues.containsKey(key)) editor.remove(key)
                        else when (val value = originalValues[key]) {
                            is String -> editor.putString(key, value)
                            is Boolean -> editor.putBoolean(key, value)
                            else -> error("Owned QA selection type changed")
                        }
                    }
                    assertTrue(editor.commit())
                    globalManualOwned = false
                }
                assertEquals("Every original QA preference remains exact", originalValues, original.all.toMap())
                originalPrefsPreserved = true
            }
            if (captureNativeCost && !passed && diagnosticOwned) {
                failurePhaseCapture = "CAPTURE_FAILED"
                cleanup {
                    DebugDiagnostics.awaitDiskForTest()
                    val saved = File(diagnosticRoot, "diagnostics/events-v1.bin")
                    assertEquals(saved.absolutePath, saved.canonicalPath)
                    assertTrue(saved.isFile && saved.length() in 16..DiagnosticJournal.MAX_STORED_BYTES.toLong())
                    val journal = DiagnosticJournal()
                    assertTrue("Actual failure-side numeric journal must decode", journal.restore(saved.readBytes()))
                    failurePhaseRows = failureNativePhases(journal.snapshot())
                    failurePhaseCapture = "CAPTURED"
                }
            }
            // Independently retire the journal even if native cleanup failed; never delete beneath queued writes.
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
                assertEquals("Installed public Qwen pack is untouched", files, LocalModelManager.installedModel(app, profile.id))
                assertEquals(installedBefore, installedSnapshot(app, profile, files))
                managedModelRetained = true
                assertEquals("Isolated settings were not modified during inference", fixtureValues, prefs.all.toMap())
                assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
                assertTrue("Retain fixtures unless native and journal retirement are confirmed", joined && diagnosticRestored)
                listOf(File(diagnosticCache, "diagnostics"), File(diagnosticRoot, "diagnostics"), diagnosticCache).forEach { directory ->
                    assertEquals(directory.absolutePath, directory.canonicalPath)
                    if (directory.exists()) { assertTrue(directory.isDirectory && directory.list()!!.isEmpty()); assertTrue(directory.delete()) }
                }
                if (diagnosticRoot.exists()) { assertTrue(diagnosticRoot.list()!!.isEmpty()); assertTrue(diagnosticRoot.delete()) }
                val ownedNames = synchronized(names) { names.toList().map { prefix + it } }
                ownedNames.forEach {
                    assertTrue(it.startsWith(prefix))
                    // Join earlier apply() writes before deleting this fixture's preferences.
                    assertTrue(app.getSharedPreferences(it, 0).edit().commit())
                }
                ownedNames.forEach {
                    assertTrue("Delete only this fixture's isolated preferences", app.deleteSharedPreferences(it))
                    val xml = File(app.dataDir.canonicalFile, "shared_prefs/$it.xml")
                    assertEquals(xml.absolutePath, xml.canonicalPath)
                    assertFalse("Owned preference XML must be absent", xml.exists())
                    assertFalse("Owned preference backup must be absent", File(xml.path + ".bak").exists())
                }
                fixturePrefsRemoved = true
            }
            instrumentation.sendStatus(2, Bundle().apply {
                if (captureNativeCost && !passed) putString("ripple59QwenFailurePhases", JSONObject()
                    .put("schema", 1).put("syntheticOnly", true).put("acceptedAsPass", false)
                    .put("captureState", failurePhaseCapture).put("sampledAfterNativeRetirement", joined)
                    .put("rows", failurePhaseRows).put("completeNativeTimelineProven", false)
                    .put("requiresJUnitAndHostStatePass", true).toString())
                if (latencyCohort != null) putString("ripple59QwenAdmission", JSONObject().put("schema", 1).put("syntheticOnly", true)
                    .put("cohort", latencyCohort).put("sampledAfterWarmup", warmupJoined)
                    .put("overflow", admissionOverflow).put("rows", synchronized(admissionRows) { JSONArray(admissionRows.toList()) })
                    .put("policyEstimateIsMeasuredRecoveredRam", false).put("requiresJUnitAndHostStatePass", true).toString())
                putString("ripple59QwenConversationUi", JSONObject().put("schema", 1).put("syntheticOnly", true)
                    .put("bodyPassed", passed).put("partialRenderedWhileBusy", partialObservedWhileBusy)
                    .put("partialCharacters", partial.length).put("partialMs", partialMs).put("terminalMs", terminalMs)
                    .put("joinedRetirement", joined).put("backend", "cpu").put("cache", "dense")
                    .put("profile", profile.id).put("revision", profile.revision)
                    .put("question", QUESTION).put("thinking", false).put("visibleCharacterLimit", 300)
                    .put("finalCharacters", finalCharacters).put("finalEatingInstructionPassed", finalInstructionPassed)
                    .put("originalQaPreferencesPreserved", originalPrefsPreserved)
                    .put("fixturePreferencesRemoved", fixturePrefsRemoved)
                    .put("managedModelRetained", managedModelRetained)
                    .put("requestBudgetMillis", BUDGET_MS)
                    .put("scope", "Actual QA59 Qwen conversation and shared chat UI; no full Launcher or Private AI parity claim")
                    .put("requiresJUnitAndHostStatePass", true).toString())
                latency?.let { trace ->
                    putString("ripple59QwenSharedClock", JSONObject().put("schema", 1).put("syntheticOnly", true)
                        .put("bodyPassed", passed).put("boundariesValidated", latencyValidated)
                        .put("cohort", latencyCohort).put("workerPid", trace.workerPid)
                        .put("warmupJoined", warmupJoined).put("warmupPid", warmupPid).put("warmupMs", warmupMs)
                        .put("sameBootClock", "elapsedRealtimeNanos")
                        .put("timestampsNs", JSONObject().apply { trace.snapshot().forEach { (key, value) -> put(key.name, value) } })
                        .put("displayWitnessIsUpperBound", true).put("exactPresentedFrameMeasured", false)
                        .put("coldFilesystemClaim", false).put("pureNativeTokenTimer", false)
                        .put("requiresJUnitAndHostStatePass", true).toString())
                }
                if (captureNativeCost) putString("ripple59QwenNativeCost", JSONObject().put("schema", 1).put("syntheticOnly", true)
                    .put("bodyPassed", passed).put("phaseCapturePassed", nativeCost != null)
                    .put("profile", profile.id).put("revision", profile.revision).put("backend", "cpu").put("cache", "dense")
                    .put("native", nativeCost ?: JSONObject.NULL).put("joinedRetirement", joined)
                    .put("originalDisabledDiagnosticsRestored", diagnosticRestored)
                    .put("requiresJUnitAndHostStatePass", true).toString())
            })
            cleanupFailure?.let { failure ->
                if (primary != null) primary.addSuppressed(failure) else throw AssertionError("Streaming fixture cleanup failed", failure)
            }
        }
    }

    private fun failureNativePhases(all: List<DiagnosticRow>): JSONArray {
        val allowed = setOf(DiagnosticEvent.INFERENCE_START, DiagnosticEvent.INFERENCE_DISPATCH,
            DiagnosticEvent.INFERENCE_LOAD_START, DiagnosticEvent.INFERENCE_LOAD_END,
            DiagnosticEvent.INFERENCE_GENERATE_START, DiagnosticEvent.INFERENCE_FIRST_ANSWER_DELTA,
            DiagnosticEvent.INFERENCE_END)
        val rows = all.filter { it.event in allowed }
        assertTrue("Failure-side numeric phase rows must stay bounded", rows.size <= 16)
        return JSONArray(rows.map { row -> JSONObject()
            .put("sequence", row.sequence).put("inferenceSequence", row.inferenceSequence ?: JSONObject.NULL)
            .put("event", row.event.name).put("outcome", row.outcome.name)
            .put("elapsedMs", row.elapsedMs).put("durationMs", row.durationMs ?: JSONObject.NULL)
            .put("model", row.model.name).put("requestedBackend", row.requestedBackend.name)
            .put("loadedBackend", row.loadedBackend.name)
            .put("promptTokens", row.promptTokens ?: JSONObject.NULL).put("outputTokens", row.outputTokens ?: JSONObject.NULL)
        })
    }

    private fun nativeTimeline(all: List<DiagnosticRow>): JSONObject {
        val starts = all.filter { it.event == DiagnosticEvent.INFERENCE_START }
        assertEquals("The Qwen conversation must make one real native generation", 1, starts.size)
        val sequence = starts.single().sequence
        val rows = all.filter { it.inferenceSequence == sequence }
        fun one(event: DiagnosticEvent) = rows.single { it.event == event }
        val dispatch = one(DiagnosticEvent.INFERENCE_DISPATCH)
        assertEquals(DiagnosticModel.QWEN35_TEXT, dispatch.model)
        assertEquals(DiagnosticBackend.CPU, dispatch.requestedBackend)
        val loadStarted = one(DiagnosticEvent.INFERENCE_LOAD_START)
        val load = one(DiagnosticEvent.INFERENCE_LOAD_END)
        assertEquals(DiagnosticLoadedBackend.CPU, load.loadedBackend)
        val generated = one(DiagnosticEvent.INFERENCE_GENERATE_START)
        val first = one(DiagnosticEvent.INFERENCE_FIRST_ANSWER_DELTA)
        val end = one(DiagnosticEvent.INFERENCE_END)
        assertEquals(DiagnosticOutcome.SUCCESS, end.outcome)
        assertTrue(requireNotNull(end.promptTokens) > 0)
        assertTrue(requireNotNull(end.outputTokens) > 0)
        assertTrue(dispatch.elapsedMs <= loadStarted.elapsedMs && loadStarted.elapsedMs <= load.elapsedMs)
        assertTrue(load.elapsedMs <= generated.elapsedMs && generated.elapsedMs <= first.elapsedMs && first.elapsedMs <= end.elapsedMs)
        return JSONObject().put("inferenceSequence", sequence).put("actualNativeGenerations", starts.size)
            .put("dispatchMs", dispatch.durationMs).put("loadMs", load.durationMs)
            .put("dispatchElapsedMs", dispatch.elapsedMs).put("loadStartElapsedMs", loadStarted.elapsedMs).put("loadEndElapsedMs", load.elapsedMs)
            .put("generateStartElapsedMs", generated.elapsedMs).put("firstAnswerElapsedMs", first.elapsedMs).put("endElapsedMs", end.elapsedMs)
            .put("postGenerateToFirstAnswerMs", first.elapsedMs - generated.elapsedMs).put("firstAnswerToEndMs", end.elapsedMs - first.elapsedMs)
            .put("firstAnswerSinceRequestMs", first.durationMs).put("endSinceRequestMs", end.durationMs)
            .put("promptTokens", end.promptTokens).put("outputTokens", end.outputTokens)
            .put("tokenCountForced", false).put("purePrefillOrDecodeMeasurement", false)
            .put("eventOrder", JSONArray(rows.map { it.event.name }))
    }

    private fun remaining(start: Long): Long = (BUDGET_MS - (SystemClock.elapsedRealtime() - start)).also {
        assertTrue("The actual conversation must finish inside the 90-second budget", it > 0)
    }

    private fun installedSnapshot(app: Context, profile: LocalModelProfile, files: LocalModelFiles): List<String> {
        val root = app.noBackupFilesDir.canonicalFile
        val directory = File(root, "local-vision/${profile.directoryName}")
        assertEquals(directory.absolutePath, directory.canonicalPath)
        val pin = profile.files.single()
        assertEquals(setOf(pin.name, "installed.txt"), directory.listFiles()!!.map { it.name }.toSet())
        val model = File(files.modelPath)
        assertEquals(File(app.noBackupFilesDir, "local-vision/${profile.directoryName}/${pin.name}").absolutePath, files.modelPath)
        assertEquals(File(directory, pin.name), model.canonicalFile)
        assertEquals(directory, model.canonicalFile.parentFile)
        assertTrue(model.isFile)
        assertEquals(pin.size, model.length())
        val marker = File(directory, "installed.txt")
        assertEquals(marker.absolutePath, marker.canonicalPath)
        assertTrue(marker.isFile && marker.length() in 1..4096)
        val expected = profile.revision + "\n" + "${pin.name}:${pin.size}:${pin.sha256}"
        assertEquals(expected, marker.readText(Charsets.UTF_8))
        return listOf(model.canonicalPath, model.length().toString(), model.lastModified().toString(),
            marker.canonicalPath, marker.lastModified().toString(), expected)
    }

    private fun restoreOwnQaResumeBookkeeping(prefs: SharedPreferences, before: Map<String, *>) {
        val after = prefs.all.toMap()
        if (!before.containsKey(STOP_KEY) && after.containsKey(STOP_KEY)) {
            // Real explicit Send may materialize default false. Never erase a true Stop,
            // and never restore over any unrelated concurrent preference change.
            assertEquals("A user Stop must be retained", false, after[STOP_KEY])
            assertEquals(before, after - STOP_KEY)
            assertTrue(prefs.edit().remove(STOP_KEY).commit())
        }
        assertEquals("Original QA preferences remain exact", before, prefs.all.toMap())
    }

    private fun assertEatingInstruction(answer: String) {
        assertTrue("A complete practical instruction, not a one-word label or question echo",
            answer.length >= 20 && Regex("\\bapple\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer) &&
                EATING_ACTION.containsMatchIn(answer))
        assertTrue("The visible instruction must be complete", answer.trim().last() in ".!?")
        assertFalse("No model protocol or hidden reasoning", "<|" in answer || "<think>" in answer || "</think>" in answer ||
            answer.trimStart().startsWith('{') || answer.trimStart().startsWith('['))
        assertFalse("Valid Unicode, no replacement characters", invalidUnicode(answer))
    }

    private fun invalidUnicode(text: String): Boolean {
        if ('\uFFFD' in text) return true
        var index = 0
        while (index < text.length) {
            val ch = text[index++]
            if (Character.isHighSurrogate(ch)) {
                if (index == text.length || !Character.isLowSurrogate(text[index++])) return true
            } else if (Character.isLowSurrogate(ch)) return true
        }
        return false
    }

    private companion object {
        const val BUDGET_MS = 90_000L
        const val QUESTION = "How do you eat an apple?"
        const val STOP_KEY = "local_ai_stopped"
        const val MODEL_KEY = "local_ai_model_profile"
        const val AUTOMATIC_KEY = "local_ai_automatic_model"
        const val FUSION_KEY = "local_ai_fusion"
        const val DEBUG_ENABLED = "debug_diagnostics_enabled"
        const val DEBUG_RECORDING = "debug_diagnostics_recording"
        val EATING_ACTION = Regex("\\b(wash|washed|washing|rinse|rinsing|bite|bites|biting|slice|slices|slicing|chew|chewing|cut|cuts|cutting|peel|peels|peeled|peeling)\\b", RegexOption.IGNORE_CASE)
    }
}
