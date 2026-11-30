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

/** Physical QA59 CPU comparison: Automatic local tasking OFF versus ON over the same three synthetic
 * follow-up turns through the real Home conversation/provider pipeline. Records which models actually
 * loaded per request; it never forces an answer profile and never asserts the reload hypothesis. */
@RunWith(AndroidJUnit4::class)
class AutomaticTaskerReloadBuild59InstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun automaticTaskingOffVersusOnRecordsActualPerRequestModelLoads() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Explicit physical QA59 Automatic tasker reload opt-in is required",
            InstrumentationRegistry.getArguments().getString("b59AutomaticTaskerReload") == "qa59-explicit")
        val app = instrumentation.targetContext.applicationContext
        assertEquals("Never instrument the original application", "com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(135, BuildConfig.VERSION_CODE)
        assertTrue("Physical ARM64 only", Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        // Default requires a host-established offline device. A separate explicit flag admits a connected
        // device for this local-only synthetic fixture; it never writes radios and keeps helpers OFF.
        val onlineDeviceArgument = InstrumentationRegistry.getArguments().getString("b59AutomaticTaskerAllowOnlineDevice")
        require(onlineDeviceArgument == null || onlineDeviceArgument == "qa59-explicit")
        val onlineDeviceAllowed = onlineDeviceArgument == "qa59-explicit"
        var deviceNetworkPresent = false
        fun checkNetwork(phase: String) {
            val present = app.getSystemService(ConnectivityManager::class.java).activeNetwork != null
            if (present) deviceNetworkPresent = true
            if (!onlineDeviceAllowed) assertFalse("Host establishes offline state; this test never changes radios ($phase)", present)
        }
        checkNetwork("start")
        assertFalse("Do not overlap model transfers", ModelDownloadWork.hasWork())
        val original = app.getSharedPreferences("circle_custom", 0)
        val originalValues = original.all.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        assertTrue("Never clear a saved Stop or malformed setting", !originalValues.containsKey(STOP_KEY) || originalValues[STOP_KEY] == false)
        assertTrue("Do not disturb an existing diagnostic recording", originalValues[DEBUG_ENABLED] in listOf(null, false))
        assertTrue("Do not disturb an existing diagnostic recording", originalValues[DEBUG_RECORDING] in listOf(null, false))
        assertFalse(DebugDiagnostics.status.value.enabled)
        assertFalse(DebugDiagnostics.status.value.privateBlocked)
        val processes = app.getSystemService(ActivityManager::class.java)
        fun inferenceProcessAlive() = processes.runningAppProcesses.orEmpty().any {
            it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
        }
        assertFalse("Cold worker admission must not interrupt another QA owner", inferenceProcessAlive())
        val active = LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
        assertEquals("Exclusive local request lease required", 0L, active.get())
        val clientField = LocalVisionRuntime::class.java.getDeclaredField("inferenceClient").apply { isAccessible = true }
        val loadedModel = LocalVisionRuntime::class.java.getDeclaredField("loadedModel").apply { isAccessible = true }
            .get(LocalVisionRuntime) as java.util.concurrent.atomic.AtomicReference<*>
        // Successful joined CPU owner retirement clears the runtime's client and loaded-model record.
        // Android may still list a cached empty :inference process, so process presence is recorded, not asserted.
        fun assertOwnerRetired(phase: String) {
            assertEquals("No active local request lease ($phase)", 0L, active.get())
            assertNull("Runtime worker client must be cleared after joined retirement ($phase)", clientField.get(LocalVisionRuntime))
            assertNull("Loaded-model record must be cleared after joined retirement ($phase)", loadedModel.get())
        }
        assertOwnerRetired("start")
        // The runtime reads the Application backend; this test never writes it.
        assertTrue("CPU or saved Automatic policy only", LocalInferencePreferences.backend(app) in setOf(
            RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.AUTOMATIC))
        assertEquals(RustInferenceWorkerCache.DENSE, LocalInferencePreferences.cache(app))

        // Both packs must already be installed and verified by the existing manager; no downloads here.
        val fast = LocalModelCatalog.smallestProfile
        val quality = LocalModelCatalog.quality
        assertEquals("balanced", fast.id); assertEquals("quality", quality.id)
        assertTrue(fast.automaticEligible && quality.automaticEligible)
        val fastFiles = requireNotNull(LocalModelManager.installedModel(app, fast.id)) { "Install the pinned balanced (Fast) pack first; this test never downloads." }
        val qualityFiles = requireNotNull(LocalModelManager.installedModel(app, quality.id)) { "Install the pinned quality pack first; this test never downloads." }
        val fastBefore = installedSnapshot(app, fast, fastFiles)
        val qualityBefore = installedSnapshot(app, quality, qualityFiles)
        val parentBefore = managedParentInventory(app)
        val installedAutomaticIds = LocalModelCatalog.profiles.filter { it.automaticEligible && LocalModelManager.installedModel(app, it.id) != null }.map { it.id }
        LocalVisionRuntime.initialize(app)
        assertFalse("Never resume a stopped engine", LocalVisionRuntime.paused.value)

        val prefix = "tasker59-reload-${UUID.randomUUID()}-"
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
        var fixtureBase: Map<String, *>? = null
        val diagnosticRoot = File(app.noBackupFilesDir.canonicalFile, prefix + "journal")
        assertEquals(diagnosticRoot.absolutePath, diagnosticRoot.canonicalPath)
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
        val seenSequences = mutableSetOf<Int>()
        var journalOverflow = false
        var diagnosticOwned = false
        var diagnosticRestored = false
        var joined = false
        var originalPrefsPreserved = false
        var managedModelsRetained = false
        var fixtureRemoved = false
        var bodyPassed = false
        var primary: Throwable? = null
        try {
            assertTrue(prefs.edit().putBoolean(AUTOMATIC_KEY, true).putBoolean(FUSION_KEY, false)
                .putBoolean(STOP_KEY, false).putBoolean("chat_history_saving", false)
                .putBoolean("user_memory_enabled", false).putBoolean("user_memory_auto", false)
                .putBoolean(WorkspaceStore.ENABLED_KEY, false).putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
                .putBoolean(AssistantHelpSettings.LOCAL_KEY, false).putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
                .putBoolean(BackgroundResponseSettings.KEY, false).putBoolean(LocalAnswerStreaming.KEY, true)
                .putBoolean(LocalReplyLimitPreferences.THINKING_KEY, false)
                .putBoolean(LocalHeterogeneousPreferences.KEY, false)
                // Keep the multi-step request on the ordinary answer path, not the separate task-plan splitter.
                .putBoolean(MultiRequestPlanPreferences.KEY, false)
                .putBoolean(LocalAutomaticTaskingPreferences.KEY, false).commit())
            assertFalse(prefs.contains(LocalReplyLimitPreferences.LIMIT_KEY))
            assertTrue("Local-only routing is required on any network state", ChatRoutingSettings.localOnly(isolated))
            assertFalse(AssistantHelpSettings.localEnabled(isolated))
            assertFalse(AssistantHelpSettings.onlineEnabled(isolated))
            assertFalse(MultiRequestPlanPreferences.enabled(isolated))
            assertEquals(LocalReplyPolicy(300, false), LocalReplyLimitPreferences.capture(isolated))
            assertTrue(LocalModelManager.automatic(isolated))
            assertFalse(LocalFusion.enabled(isolated))
            assertFalse("The heterogeneous experiment must stay out of this CPU comparison", LocalHeterogeneousPreferences.enabled(isolated))
            assertEquals("Local Fast is the default tasking assistant", AutomaticTaskingAi.LocalFast, AutomaticTaskingAiPreferences.selection(isolated))
            OnlineMediaSettings.setMode(isolated, OnlineMediaMode.ERASE_METADATA)
            fixtureBase = prefs.all.toMap()
            val tasker = runBlocking { LocalModelManager.resolveAutomaticFastTasker(isolated) }
            assertEquals("The installed Fast pack must be admitted as the tasker", fast.id, tasker?.profile?.id)
            assertEquals(fastFiles, tasker?.files)
            val defaultAnswer = runBlocking { LocalModelManager.resolveForTask(isolated, LocalModelTask.CHAT) }
            assertTrue(diagnosticRoot.mkdir())
            assertTrue(diagnosticCache.mkdir())
            // Own only this new numeric journal; original diagnostics stay disabled and unopened.
            DebugDiagnostics.resetMemoryForTest()
            diagnosticOwned = true
            DebugDiagnostics.setEnabled(diagnosticContext, true)
            assertTrue(DebugDiagnostics.status.value.enabled && DebugDiagnostics.status.value.recording)
            assertFalse(DebugDiagnostics.status.value.privateBlocked)
            compose.runOnUiThread {
                compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            compose.setContent {
                CompositionLocalProvider(LocalContext provides isolated) {
                    MaterialTheme {
                        Surface(Modifier.fillMaxSize()) {
                            shown?.let { conversation -> key(conversation) {
                                LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null, home = true,
                                    conversationOverride = conversation, voiceActive = false, hostBraveWebsite = false)
                            } }
                        }
                    }
                }
            }

            for (tasking in COHORT_ORDER) {
                // Retain this cohort immediately; completed turns are appended before any strict check.
                val turns = JSONArray()
                val cohort = JSONObject().put("automaticTasking", tasking).put("turns", turns)
                    .put("inferenceProcessListedAtStart", inferenceProcessAlive())
                    .put("joinedRetirementAfterCohort", false)
                cohorts.put(cohort)
                assertTrue(prefs.edit().putBoolean(LocalAutomaticTaskingPreferences.KEY, tasking).commit())
                assertEquals(tasking, LocalAutomaticTaskingPreferences.enabled(isolated))
                val expectedFixture = requireNotNull(fixtureBase) + (LocalAutomaticTaskingPreferences.KEY to tasking)
                assertEquals(expectedFixture, prefs.all.toMap())
                assertOwnerRetired("cohort start")
                compose.runOnUiThread {
                    chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                        initiallyNoLearning = true)
                    shown = chat
                }
                val current = requireNotNull(chat)
                TURNS.forEachIndexed { index, question ->
                    val witnesses = linkedSetOf<String>()
                    var start = 0L
                    compose.runOnIdle {
                        assertTrue(!original.contains(STOP_KEY) || original.all[STOP_KEY] == false)
                        assertFalse(LocalVisionRuntime.paused.value)
                        assertFalse(current.busy)
                        assertEquals(index * 2, current.messages.size)
                        start = SystemClock.elapsedRealtime()
                        assertTrue("The synthetic ordinary turn must be accepted", current.send(question))
                    }
                    compose.waitUntil(TURN_BUDGET_MS) {
                        current.localModelExecution?.let { execution ->
                            if (witnesses.size < 8) witnesses += execution.phase.name + ":" + (LocalModelCatalog.profiles
                                .firstOrNull { it.files.first().name == execution.variant }?.id ?: "unknown")
                        }
                        !current.busy
                    }
                    val terminalMs = SystemClock.elapsedRealtime() - start
                    // Capture first, record the completed turn, then apply strict checks.
                    var turnError: String? = null
                    var answerSample = ""
                    var answerTools = -1
                    var lastRoles = emptyList<String>()
                    var leaseAfterTurn = -1L
                    compose.runOnIdle {
                        turnError = current.error
                        lastRoles = current.messages.takeLast(2).map { it.role }
                        current.messages.lastOrNull()?.takeIf { it.role == "assistant" }?.let {
                            answerSample = bounded(it.text); answerTools = it.tools.size
                        }
                        leaseAfterTurn = active.get()
                    }
                    val journalRead = runCatching { readJournal(diagnosticRoot) }
                    val rows = journalRead.getOrDefault(emptyList())
                    if (rows.size >= DiagnosticJournal.MAX_EVENTS) journalOverflow = true
                    val starts = rows.filter { it.event == DiagnosticEvent.INFERENCE_START && it.sequence !in seenSequences }
                    seenSequences += starts.map { it.sequence }
                    val inferences = starts.map { inference(rows, it) }
                    val lifecycleComplete = journalRead.isSuccess && !journalOverflow && inferences.isNotEmpty() &&
                        inferences.all { it.getBoolean("completeCpuLifecycle") }
                    val routingWitnessed = witnesses.any { it.startsWith(LocalModelExecutionPhase.ROUTING.name) }
                    val first = inferences.firstOrNull()
                    // Only exactly two complete requests whose first is a short FAST route count as a tasker turn.
                    val taskerInference = lifecycleComplete && inferences.size == 2 && first != null &&
                        first.getString("model") == DiagnosticModel.FAST.name &&
                        first.optInt("outputTokens", Int.MAX_VALUE) <= LocalTaskRouter.OUTPUT_TOKENS
                    val requestShape = when {
                        !lifecycleComplete -> "INCOMPLETE"
                        inferences.size == 1 -> "ANSWER_ONLY"
                        taskerInference -> "TASKER_THEN_ANSWER"
                        else -> "UNCLASSIFIED_${inferences.size}"
                    }
                    val answerInference = inferences.lastOrNull()
                    turns.put(JSONObject().put("turn", index + 1).put("question", question)
                        .put("terminalMs", terminalMs).put("nativeRequests", inferences.size)
                        .put("requestShape", requestShape).put("lifecycleComplete", lifecycleComplete)
                        .put("journalReadFailed", journalRead.isFailure)
                        .put("taskerInferenceObserved", taskerInference).put("routingPhaseWitnessed", routingWitnessed)
                        .put("executionWitnesses", JSONArray(witnesses.toList()))
                        .put("answerModel", answerInference?.getString("model") ?: JSONObject.NULL)
                        .put("answerLoadWindowMs", answerInference?.opt("loadWindowMs") ?: JSONObject.NULL)
                        .put("differentAnswerModelAfterTasker", taskerInference &&
                            answerInference?.getString("model") != DiagnosticModel.FAST.name)
                        .put("errorPresent", turnError != null)
                        .put("inferences", JSONArray(inferences)).put("answerSample", answerSample))
                    checkNetwork("turn ${index + 1}")
                    journalRead.getOrThrow()
                    assertNull("Real local completion must succeed without a helper; turn ${index + 1}", turnError)
                    assertEquals(listOf("user", "assistant"), lastRoles)
                    compose.runOnIdle {
                        assertEquals(question, current.messages[current.messages.size - 2].text)
                        assertEquals(0, current.messages.sumOf { it.attachments.size })
                        assertEquals(ChatProvider.LOCAL, current.provider)
                        assertNull(current.onlineConsentPending)
                    }
                    assertEquals("No tool or online handoff", 0, answerTools)
                    assertEquals("One local request at a time; none left active", 0L, leaseAfterTurn)
                    assertEquals("Isolated settings were not modified during inference", expectedFixture, prefs.all.toMap())
                }
                // Cohort boundary: close the owner, then require the successful joined CPU owner-retirement
                // contract (authenticated CLOSED inside withModelReleased; lease, client and loaded model cleared).
                compose.runOnUiThread { chat?.close(); shown = null }
                runBlocking { withTimeout(12_000) { LocalVisionRuntime.withModelReleased(fastFiles.modelPath, fastFiles.projectorPath) { Unit } } }
                assertOwnerRetired("cohort boundary")
                chat = null
                cohort.put("joinedRetirementAfterCohort", true)
                    .put("inferenceProcessListedAfterRetirement", inferenceProcessAlive())
                if (!tasking) assertTrue("The OFF control must never run the tasker", (0 until turns.length()).all { i ->
                    turns.getJSONObject(i).let { !it.getBoolean("taskerInferenceObserved") && !it.getBoolean("routingPhaseWitnessed") &&
                        it.getString("requestShape") == "ANSWER_ONLY" }
                })
            }
            joined = true
            bodyPassed = true
            instrumentation.sendStatus(2, Bundle().apply {
                putString("ripple59AutomaticTaskerReloadSetup", JSONObject().put("schema", 1).put("syntheticOnly", true)
                    .put("installedAutomaticProfiles", JSONArray(installedAutomaticIds))
                    .put("taskerProfile", fast.id).put("defaultChatProfileBeforeTurns", defaultAnswer?.profile?.id ?: JSONObject.NULL)
                    .toString())
            })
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
                compose.runOnUiThread { chat?.close(); shown = null }
                runBlocking { withTimeout(12_000) { LocalVisionRuntime.withModelReleased(fastFiles.modelPath, fastFiles.projectorPath) { Unit } } }
                assertOwnerRetired("cleanup")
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
                assertTrue("Never inspect global restoration while native retirement is unknown", joined)
                restoreOwnQaResumeBookkeeping(original, originalValues)
                assertEquals("Every original QA preference remains exact", originalValues, original.all.toMap())
                originalPrefsPreserved = true
            }
            cleanup {
                assertEquals(fastFiles, LocalModelManager.installedModel(app, fast.id))
                assertEquals(qualityFiles, LocalModelManager.installedModel(app, quality.id))
                assertEquals(fastBefore, installedSnapshot(app, fast, fastFiles))
                assertEquals(qualityBefore, installedSnapshot(app, quality, qualityFiles))
                assertEquals(parentBefore, managedParentInventory(app))
                managedModelsRetained = true
                checkNetwork("cleanup")
                assertTrue("Retain fixtures if native retirement or logger restoration is unconfirmed", joined && diagnosticRestored)
                listOf(File(diagnosticCache, "diagnostics"), File(diagnosticRoot, "diagnostics"), diagnosticCache).forEach { directory ->
                    assertEquals(directory.absolutePath, directory.canonicalPath)
                    if (directory.exists()) { assertTrue(directory.isDirectory && directory.list()!!.isEmpty()); assertTrue(directory.delete()) }
                }
                if (diagnosticRoot.exists()) { assertTrue(diagnosticRoot.list()!!.isEmpty()); assertTrue(diagnosticRoot.delete()) }
                val ownedNames = synchronized(names) { names.toList() }
                ownedNames.forEach {
                    assertTrue(it.startsWith(prefix))
                    assertTrue(app.getSharedPreferences(it, 0).edit().commit())
                }
                ownedNames.forEach {
                    assertTrue(app.deleteSharedPreferences(it))
                    val xml = File(app.dataDir.canonicalFile, "shared_prefs/$it.xml")
                    assertEquals(xml.absolutePath, xml.canonicalPath)
                    assertFalse("Owned preference XML must be absent", xml.exists())
                    assertFalse("Owned preference backup must be absent", File(xml.path + ".bak").exists())
                }
                fixtureRemoved = true
            }
            instrumentation.sendStatus(2, Bundle().apply {
                putString("ripple59AutomaticTaskerReload", JSONObject().put("schema", 1).put("syntheticOnly", true)
                    .put("bodyPassed", bodyPassed).put("cohortOrder", JSONArray(COHORT_ORDER))
                    .put("cohorts", cohorts).put("contrast", contrast(cohorts, journalOverflow))
                    .put("backend", "cpu").put("cache", "dense").put("homeChat", true).put("thinking", false)
                    .put("localOnly", true).put("helpersEnabled", false).put("multiRequestPlans", false)
                    .put("onlineDeviceAllowed", onlineDeviceAllowed).put("deviceNetworkPresent", deviceNetworkPresent)
                    .put("strictOfflineQualified", !onlineDeviceAllowed && !deviceNetworkPresent)
                    .put("journalOverflow", journalOverflow)
                    .put("finishReasonAvailable", false).put("thinkingLengthAvailable", false)
                    .put("observationGap", "DiagnosticRow carries no finish reason or thinking length; no production hook was added")
                    .put("hypothesisAsserted", false).put("pageCacheControlled", false)
                    .put("joinedRetirement", joined).put("originalQaPreferencesPreserved", originalPrefsPreserved)
                    .put("managedModelsRetained", managedModelsRetained).put("fixtureRemoved", fixtureRemoved)
                    .put("originalDisabledDiagnosticsRestored", diagnosticRestored).put("turnBudgetMs", TURN_BUDGET_MS)
                    .put("scope", "Matched QA59 real Home conversation, Automatic CPU, tasking OFF then ON; numeric load rows; no phone-speed, Fusion, NPU or model-quality claim")
                    .put("requiresJUnitAndHostStatePass", true).toString())
            })
            cleanupFailure?.let { failure ->
                if (primary != null) primary.addSuppressed(failure) else throw AssertionError("Owned fixture cleanup failed", failure)
            }
        }
    }

    /** Every cohort is reported; a missing or invalid contrast is stated, never skipped or implied. */
    private fun contrast(cohorts: JSONArray, journalOverflow: Boolean): JSONObject {
        val all = (0 until cohorts.length()).map { cohorts.getJSONObject(it) }
        fun turns(cohort: JSONObject) = cohort.getJSONArray("turns").let { array -> (0 until array.length()).map { array.getJSONObject(it) } }
        val on = all.filter { it.getBoolean("automaticTasking") }.flatMap { turns(it) }
        val off = all.filter { !it.getBoolean("automaticTasking") }.flatMap { turns(it) }
        val reasons = mutableListOf<String>()
        if (all.size != COHORT_ORDER.size || all.any { !it.getBoolean("joinedRetirementAfterCohort") }) reasons += "COHORT_INCOMPLETE"
        if (on.size != TURNS.size || off.size != TURNS.size) reasons += "TURNS_INCOMPLETE"
        if (journalOverflow) reasons += "JOURNAL_OVERFLOW"
        if ((on + off).any { !it.getBoolean("lifecycleComplete") || it.getBoolean("errorPresent") }) reasons += "LIFECYCLE_INCOMPLETE"
        if (off.any { it.getString("requestShape") != "ANSWER_ONLY" }) reasons += "OFF_NOT_ANSWER_ONLY"
        // ON with 0, 1 or more than 2 requests, or 2 without a short FAST route, is not a tasker reload sample.
        if (on.any { it.getString("requestShape") != "TASKER_THEN_ANSWER" }) reasons += "ON_NOT_TASKER_THEN_ANSWER"
        val valid = reasons.isEmpty()
        val answerModels = (on + off).map { it.optString("answerModel") }
        fun followUpLoads(rows: List<JSONObject>) = JSONArray(rows.filter { it.getInt("turn") > 1 }.map { it.opt("answerLoadWindowMs") ?: JSONObject.NULL })
        return JSONObject().put("cohortsReported", all.size).put("validReloadContrast", valid)
            .put("invalidReasons", JSONArray(reasons))
            .put("onRequestShapes", JSONArray(on.map { it.getString("requestShape") }))
            .put("offRequestShapes", JSONArray(off.map { it.getString("requestShape") }))
            .put("noReloadContrast", if (valid) answerModels.all { it == DiagnosticModel.FAST.name } else JSONObject.NULL)
            .put("onTurnsWithDifferentAnswerModelAfterTasker", if (valid) on.count { it.getBoolean("differentAnswerModelAfterTasker") } else JSONObject.NULL)
            .put("onFollowUpAnswerLoadWindowMs", followUpLoads(on))
            .put("offFollowUpAnswerLoadWindowMs", followUpLoads(off))
            .put("loadWindowsAreRawNotConclusions", true)
    }

    private fun inference(all: List<DiagnosticRow>, start: DiagnosticRow): JSONObject {
        val rows = all.filter { it.inferenceSequence == start.sequence }
        fun first(event: DiagnosticEvent) = rows.firstOrNull { it.event == event }
        val dispatch = first(DiagnosticEvent.INFERENCE_DISPATCH)
        val loadStart = first(DiagnosticEvent.INFERENCE_LOAD_START)
        val loadEnd = first(DiagnosticEvent.INFERENCE_LOAD_END)
        val generate = first(DiagnosticEvent.INFERENCE_GENERATE_START)
        val end = first(DiagnosticEvent.INFERENCE_END)
        // Interpretable only with every lifecycle row, CPU dispatch/load evidence and positive token counts.
        val complete = dispatch != null && loadStart != null && loadEnd != null && generate != null && end != null &&
            dispatch.requestedBackend == DiagnosticBackend.CPU && loadEnd.loadedBackend == DiagnosticLoadedBackend.CPU &&
            end.outcome == DiagnosticOutcome.SUCCESS && (end.promptTokens ?: 0) > 0 && (end.outputTokens ?: 0) > 0 &&
            loadStart.elapsedMs <= loadEnd.elapsedMs && loadEnd.elapsedMs <= generate.elapsedMs && generate.elapsedMs <= end.elapsedMs
        return JSONObject().put("inferenceSequence", start.sequence).put("completeCpuLifecycle", complete)
            .put("model", (dispatch?.model ?: DiagnosticModel.NONE).name)
            .put("requestedBackend", (dispatch?.requestedBackend ?: DiagnosticBackend.NONE).name)
            .put("loadedBackend", (loadEnd?.loadedBackend ?: DiagnosticLoadedBackend.NONE).name)
            .put("loadStartElapsedMs", loadStart?.elapsedMs ?: JSONObject.NULL)
            .put("loadEndElapsedMs", loadEnd?.elapsedMs ?: JSONObject.NULL)
            .put("loadWindowMs", if (loadStart != null && loadEnd != null) loadEnd.elapsedMs - loadStart.elapsedMs else JSONObject.NULL)
            .put("loadDurationMs", loadEnd?.durationMs ?: JSONObject.NULL)
            .put("generateStartElapsedMs", generate?.elapsedMs ?: JSONObject.NULL)
            .put("firstAnswerDelta", first(DiagnosticEvent.INFERENCE_FIRST_ANSWER_DELTA) != null)
            .put("endElapsedMs", end?.elapsedMs ?: JSONObject.NULL)
            .put("endSinceRequestMs", end?.durationMs ?: JSONObject.NULL)
            .put("outcome", (end?.outcome ?: DiagnosticOutcome.NONE).name)
            .put("promptTokens", end?.promptTokens ?: JSONObject.NULL)
            .put("outputTokens", end?.outputTokens ?: JSONObject.NULL)
            .put("eventOrder", JSONArray(rows.map { it.event.name }))
    }

    private fun readJournal(root: File): List<DiagnosticRow> {
        DebugDiagnostics.awaitDiskForTest()
        val saved = File(root, "diagnostics/events-v1.bin")
        assertEquals(saved.absolutePath, saved.canonicalPath)
        assertTrue(saved.isFile && saved.length() in 16..DiagnosticJournal.MAX_STORED_BYTES.toLong())
        val journal = DiagnosticJournal()
        assertTrue("Actual numeric journal must decode", journal.restore(saved.readBytes()))
        return journal.snapshot()
    }

    private fun bounded(text: String): String =
        text.substring(0, text.offsetByCodePoints(0, minOf(300, text.codePointCount(0, text.length))))

    private fun installedSnapshot(app: Context, profile: LocalModelProfile, files: LocalModelFiles): List<String> {
        val directory = File(app.noBackupFilesDir.canonicalFile, "local-vision/${profile.directoryName}")
        assertEquals(directory.absolutePath, directory.canonicalPath)
        assertEquals(profile.files.map { it.name }.toSet() + "installed.txt", directory.listFiles()!!.map { it.name }.toSet())
        val expected = profile.revision + "\n" + profile.files.joinToString("\n") { "${it.name}:${it.size}:${it.sha256}" }
        val result = profile.files.flatMap { pin ->
            val file = File(directory, pin.name)
            assertEquals(file.absolutePath, file.canonicalPath)
            assertTrue(file.isFile)
            assertEquals(pin.size, file.length())
            listOf(file.canonicalPath, file.length().toString(), file.lastModified().toString())
        }
        assertEquals(File(directory, profile.files[0].name).canonicalFile, File(files.modelPath).canonicalFile)
        assertEquals(File(directory, profile.files[1].name).canonicalFile, File(files.projectorPath).canonicalFile)
        val marker = File(directory, "installed.txt")
        assertEquals(marker.absolutePath, marker.canonicalPath)
        assertTrue(marker.isFile && marker.length() in 1..4096)
        assertEquals(expected, marker.readText(Charsets.UTF_8))
        return result + listOf(marker.canonicalPath, marker.lastModified().toString(), expected)
    }

    private fun managedParentInventory(app: Context): List<String> {
        val directory = File(app.noBackupFilesDir.canonicalFile, "local-vision")
        assertEquals(directory.absolutePath, directory.canonicalPath)
        return directory.listFiles()!!.map {
            assertEquals(it.absolutePath, it.canonicalPath)
            it.name + ":" + it.isDirectory
        }.sorted()
    }

    private fun restoreOwnQaResumeBookkeeping(prefs: SharedPreferences, before: Map<String, *>) {
        val after = prefs.all.toMap()
        if (!before.containsKey(STOP_KEY) && after.containsKey(STOP_KEY)) {
            // A real Send may materialize default false. Never erase a true Stop or overwrite other changes.
            assertEquals("Never erase a new user Stop", false, after[STOP_KEY])
            assertEquals(before, after - STOP_KEY)
            assertTrue(prefs.edit().remove(STOP_KEY).commit())
        }
        assertEquals(before, prefs.all.toMap())
    }

    private companion object {
        const val TURN_BUDGET_MS = 120_000L
        // OFF first, then ON; each cohort starts after joined worker retirement. File page cache is not controlled.
        val COHORT_ORDER = listOf(false, true)
        // Ordinary synthetic multi-step planning text and two adjustments: not greetings or tiny arithmetic;
        // no places, dates, calendar/clock commands, memory, files or online facts. Routing is left to production.
        val TURNS = listOf(
            "Help me plan a relaxed day at home with four activities. Put them in a sensible order, explain why each one comes where it does, and keep the total under eight hours.",
            "Adjust that plan so the quietest activity moves to the end, and explain how the rest of the order changes.",
            "Now shorten it to three activities and give a one-line reason for the activity you removed.")
        const val AUTOMATIC_KEY = "local_ai_automatic_model"
        const val FUSION_KEY = "local_ai_fusion"
        const val STOP_KEY = "local_ai_stopped"
        const val DEBUG_ENABLED = "debug_diagnostics_enabled"
        const val DEBUG_RECORDING = "debug_diagnostics_recording"
    }
}
