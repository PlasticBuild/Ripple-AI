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
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.Closeable
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Root-owned public QA only; every method is one independent fresh host lease. */
@RunWith(AndroidJUnit4::class)
class ProductionHeterogeneous59InstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun ordinaryAutomaticOffIsAnUnforcedProductionRegressionControl() = runCase(Case.OFF)
    @Test fun experimentalAutomaticOnUsesConstrainedRouteAndBothActualDeaths() = runCase(Case.ANSWER)
    @Test fun experimentalComposerStopRejectsThirdRequestAndRetiresBoth() = runCase(Case.STOP)
    @Test fun experimentalHostHomeRejectsThirdRequestAndRetiresBoth() = runCase(Case.HOME)
    @Test fun experimentalMemoryGateSignalRejectsThirdRequestAndRetiresBoth() = runCase(Case.MEMORY)
    @Test fun ghostPublicControlCannotEnterTheExperimentalPair() = runCase(Case.GHOST)
    @Test fun fusionPublicControlCannotEnterTheExperimentalPair() = runCase(Case.FUSION)

    private enum class Case { OFF, ANSWER, STOP, HOME, MEMORY, GHOST, FUSION }
    private fun runCase(case: Case) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Explicit physical production experiment opt-in required",
            InstrumentationRegistry.getArguments().getString("b59ProductionHeterogeneous") == "qa59-explicit")
        val app = instrumentation.targetContext.applicationContext
        assertTrue(BuildConfig.DEBUG); assertEquals(135, BuildConfig.VERSION_CODE); assertEquals("Build 59", BuildConfig.VERSION_NAME)
        assertEquals(QA, app.packageName); assertEquals(QA + ".test", instrumentation.context.packageName)
        assertEquals(10494, app.applicationInfo.uid); assertEquals(10489, instrumentation.context.applicationInfo.uid)
        assertEquals(10494, Process.myUid())
        assertTrue(Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse(ModelDownloadWork.hasWork()); assertTrue(GenieXRuntimePack.supportedDevice())
        assertTrue(GenieXRuntimePack.installed(app)); assertFalse(LocalExperimentDiagnostics.attached)
        assertNull("The fixed public plan must use the actual classifier", LocalTaskRouter.deterministic(QUESTION))
        val expectedExperiment = case in setOf(Case.ANSWER, Case.STOP, Case.HOME, Case.MEMORY)
        if (expectedExperiment) assertTrue("Real resource admission must pass; never force it in a test",
            LocalHeterogeneousPolicy.resourcesAllow(LocalDeviceResources.read(app)))
        val active = LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
        assertEquals(0L, active.get()); assertTrue(workerProcesses(app).isEmpty())
        LocalVisionRuntime.initialize(app); assertFalse(LocalVisionRuntime.paused.value)
        val profiles = LocalModelCatalog.standardProfiles + LocalModelCatalog.qwen35Q4Text
        val packs = profiles.associateWith { requireNotNull(LocalModelManager.installedModel(app, it.id)) }
        val managedBefore = managedInventory(app)
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val original = frozenMap(prefs)
        assertTrue("Never clear a newer Stop or malformed value", original[STOP_KEY] in listOf(null, false))
        assertTrue(original["debug_diagnostics_enabled"] in listOf(null, false))
        assertTrue(original["debug_diagnostics_recording"] in listOf(null, false))
        assertFalse(DebugDiagnostics.status.value.enabled)
        val prefix = "production-overlap59-${UUID.randomUUID()}-"
        val names = mutableSetOf<String>()
        val isolated = object : ContextWrapper(compose.activity) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                if (name == "circle_custom") return prefs
                val owned = prefix + name
                synchronized(names) { names += owned }
                return app.getSharedPreferences(owned, mode)
            }
        }
        val events = CopyOnWriteArrayList<LocalExperimentDebugEvent>()
        var observer: Closeable? = null
        var expected: Map<String, Any?>? = null
        var chat: LumoConversation? = null
        var conversationJob: Job? = null
        var primary: Throwable? = null
        var bodyPassed = false; var joined = false; var prefsRestored = false; var fixtureRemoved = false
        var thirdRefused = false; var partialVisible = false; var partialAtMs = -1L
        var terminalMs = -1L; var cancelAtNs = -1L; var answer = ""; var finalVisible = false
        var began = 0L
        try {
            val editor = prefs.edit()
            val configured = mapOf<String, Any>(
                DeveloperOptions.KEY to true, LocalHeterogeneousPreferences.KEY to (case != Case.OFF),
                "local_ai_model_profile" to "balanced", "local_ai_automatic_model" to true,
                "local_ai_fusion" to (case == Case.FUSION), LocalAutomaticTaskingPreferences.KEY to true,
                AutomaticTaskingAiPreferences.KEY to "fast", "rust_inference_backend" to "CPU",
                STOP_KEY to false, "chat_history_saving" to false, "user_memory_enabled" to false,
                "user_memory_auto" to false, WorkspaceStore.ENABLED_KEY to false,
                ChatRoutingSettings.LOCAL_ONLY_KEY to true, AssistantHelpSettings.LOCAL_KEY to false,
                AssistantHelpSettings.ONLINE_KEY to false, BackgroundResponseSettings.KEY to false,
                LocalAnswerStreaming.KEY to true, LocalReplyLimitPreferences.THINKING_KEY to false)
            assertEquals(CONFIGURED_KEYS, configured.keys)
            val planned = original.toMutableMap().apply { putAll(configured); remove(LocalReplyLimitPreferences.LIMIT_KEY) }
            configured.forEach { (key, value) -> put(editor, key, value) }
            editor.remove(LocalReplyLimitPreferences.LIMIT_KEY)
            for (scope in listOf(AssistantPromptContext.GENERAL, AssistantPromptContext.CHAT)) {
                for (provider in listOf("shared", "local")) {
                    val key = "assistant_prompt_v1_${scope.key}_$provider"
                    val value = AssistantPromptSettings.default(scope)
                    planned[key] = value; editor.putString(key, value)
                }
            }
            expected = planned.toMap()
            assertTrue(editor.commit()); assertEquals(expected, frozenMap(prefs))
            assertEquals(original.filterKeys { it !in OWNED_KEYS }, expected!!.filterKeys { it !in OWNED_KEYS })
            assertEquals(LocalReplyPolicy(300, false), LocalReplyLimitPreferences.capture(app))
            assertEquals(case != Case.OFF, LocalHeterogeneousPreferences.enabled(app))
            observer = LocalExperimentDiagnostics.attach { events += it }
            compose.runOnUiThread {
                compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                    ghost = case == Case.GHOST, initiallyNoLearning = false)
            }
            val current = requireNotNull(chat)
            val scope = LumoConversation::class.java.getDeclaredField("scope").apply { isAccessible = true }
                .get(current) as CoroutineScope
            conversationJob = requireNotNull(scope.coroutineContext[Job])
            compose.setContent {
                CompositionLocalProvider(LocalContext provides isolated) {
                    MaterialTheme { Surface(Modifier.fillMaxSize()) {
                        LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null, home = true,
                            conversationOverride = current, voiceActive = false, hostBraveWebsite = false)
                    } }
                }
            }
            compose.onNode(hasSetTextAction()).performTextInput(QUESTION)
            compose.onNodeWithContentDescription("Send message").assertIsEnabled()
            compose.runOnIdle { assertTrue(current.messages.isEmpty()); began = SystemClock.elapsedRealtime() }
            compose.onNodeWithContentDescription("Send message").performClick()
            if (case in setOf(Case.STOP, Case.HOME, Case.MEMORY)) {
                compose.waitUntil(20_000) {
                    events.any { it.phase == LocalExperimentDebugPhase.TASKER_DISPATCH } &&
                        events.none { it.phase == LocalExperimentDebugPhase.ANSWER_DISPATCH } && workerProcesses(app).size == 2
                }
                var thirdEntered = false
                runBlocking {
                    try { LocalVisionRuntime.userRequest(app) { thirdEntered = true } }
                    catch (_: CancellationException) { thirdRefused = true }
                }
                assertTrue(thirdRefused); assertFalse(thirdEntered)
                assertTrue("Cancellation must be requested before answer dispatch, never credited after natural completion",
                    events.none { it.phase == LocalExperimentDebugPhase.ANSWER_DISPATCH })
                cancelAtNs = SystemClock.elapsedRealtimeNanos()
                when (case) {
                    Case.STOP -> compose.onNodeWithContentDescription("Stop response").performClick()
                    Case.HOME -> compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                    Case.MEMORY -> {
                        // The real memory gate signal is simulated; this does not create OS memory pressure.
                        val gate = LocalVisionRuntime::class.java.getDeclaredField("requests").apply { isAccessible = true }
                            .get(LocalVisionRuntime) as LocalAiRequestGate
                        gate.cancelForMemoryPressure(); LocalVisionRuntime.release()
                    }
                    else -> error("Closed cancellation case")
                }
                runBlocking { withTimeout(15_000) {
                    while (active.get() != 0L || workerProcesses(app).isNotEmpty()) delay(10)
                } }
                if (case == Case.HOME) compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntil(5_000) { !current.busy }
                compose.runOnIdle { terminalMs = SystemClock.elapsedRealtime() - began; assertFalse(current.busy) }
                assertTrue(events.none { it.phase == LocalExperimentDebugPhase.ANSWER_DISPATCH && it.atNanos >= cancelAtNs })
                assertTrue(events.none { it.phase == LocalExperimentDebugPhase.ANSWER_COMPLETE })
                assertTrue(events.any { it.phase == LocalExperimentDebugPhase.RETIRED })
                assertDeaths(events)
            } else {
                compose.waitUntil(135_000) {
                    if (!partialVisible && current.busy && active.get() > 0L && current.streaming.isNotBlank()) {
                        val text = lumoLinkedText(current.streaming, Color.Blue) {}.text
                        if (runCatching { compose.onNode(hasText(text, substring = true) and
                                hasAnyAncestor(hasTestTag("chat-response")), useUnmergedTree = true).assertIsDisplayed() }.isSuccess) {
                            partialVisible = true; partialAtMs = SystemClock.elapsedRealtime() - began
                        }
                    }
                    !current.busy
                }
                compose.runOnIdle {
                    terminalMs = SystemClock.elapsedRealtime() - began
                    assertNull("No hidden helper/fallback completion", current.error)
                    val message = current.messages.single { it.role == "assistant" }
                    answer = message.text
                    assertEquals(listOf("user", "assistant"), current.messages.map { it.role })
                    assertEquals(QUESTION, current.messages.first().text)
                    assertTrue(message.tools.isEmpty()); assertTrue(message.attachments.isEmpty())
                    assertNull(current.onlineConsentPending); assertNull(current.braveWebsite.pending)
                }
                emitPublicAnswer(instrumentation, case, answer)
                if (expectedExperiment) assertOrderedProduction(events) else assertTrue("The ordinary/private/Fusion control cannot enter the pair", events.isEmpty())
                assertPlan(answer)
                val message = current.messages.single { it.role == "assistant" }
                val matcher = hasText(lumoLinkedText(message.text, Color.Blue) {}.text) and
                    hasAnyAncestor(hasTestTag("chat-message-${message.id}"))
                compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-message-${message.id}"))
                compose.waitUntil(5_000) { runCatching { compose.onNode(matcher, useUnmergedTree = true).assertIsDisplayed() }.isSuccess }
                compose.onNode(matcher, useUnmergedTree = true).assertIsDisplayed(); finalVisible = true
            }
            bodyPassed = true
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) { try { action() } catch (failure: Throwable) {
                if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
            } }
            cleanup {
                if (compose.activityRule.scenario.state == Lifecycle.State.CREATED)
                    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                compose.runOnUiThread { chat?.close() }
                runBlocking { withTimeout(15_000) {
                    conversationJob?.join(); assertTrue(conversationJob == null || conversationJob!!.isCompleted)
                    profiles.forEach { profile -> packs.getValue(profile).let { files ->
                        LocalVisionRuntime.withModelReleased(files.modelPath, files.projectorPath) { Unit }
                    } }
                } }
                assertEquals(0L, active.get())
                assertTrue(workerProcesses(app).none { it.processName == QA + ":overlap_tasker" })
                if (expectedExperiment) assertTrue(workerProcesses(app).isEmpty())
                if (expectedExperiment && events.isNotEmpty()) {
                    assertTrue("Retain fixture/settings if exclusive owner was not retired", events.any { it.phase == LocalExperimentDebugPhase.RETIRED })
                }
                joined = true
            }
            cleanup { observer?.close(); assertFalse(LocalExperimentDiagnostics.attached) }
            cleanup {
                assertTrue("No restoration before exact conversation/native retirement", joined)
                assertEquals(managedBefore, managedInventory(app))
                profiles.forEach { assertEquals(packs.getValue(it), LocalModelManager.installedModel(app, it.id)) }
                expected?.let { state ->
                    assertEquals("Concurrent preference changes are never overwritten", state, frozenMap(prefs))
                    val editor = prefs.edit()
                    OWNED_KEYS.forEach { key -> if (original.containsKey(key)) put(editor, key, original.getValue(key)) else editor.remove(key) }
                    assertTrue(editor.commit()); assertEquals(original, frozenMap(prefs))
                }
                prefsRestored = true
                synchronized(names) { names.toList() }.forEach { name ->
                    assertTrue(name.startsWith(prefix)); assertTrue(app.getSharedPreferences(name, 0).edit().commit())
                    assertTrue(app.deleteSharedPreferences(name))
                    val xml = File(app.dataDir.canonicalFile, "shared_prefs/$name.xml")
                    assertEquals(xml.absolutePath, xml.canonicalPath); assertFalse(xml.exists()); assertFalse(File(xml.path + ".bak").exists())
                }
                fixtureRemoved = true
                assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
            }
            cleanup { instrumentation.sendStatus(2, Bundle().apply { putString("ripple59ProductionHeterogeneous", JSONObject()
                .put("schema", 1).put("case", case.name).put("syntheticOnly", true).put("bodyPassed", bodyPassed)
                .put("question", QUESTION).put("experimentalExpected", expectedExperiment).put("automatic", true)
                .put("fusion", case == Case.FUSION).put("ghost", case == Case.GHOST).put("thinking", false)
                .put("localOnly", true).put("helpersEnabled", false).put("terminalMs", terminalMs)
                .put("partialRenderedWhileNativeActive", partialVisible).put("partialMs", partialAtMs)
                .put("cancelRequestedNs", cancelAtNs).put("thirdRequestRefused", thirdRefused)
                .put("publicAnswerCharacters", answer.codePointCount(0, answer.length)).put("finalShownAfterExplicitScroll", finalVisible)
                .put("joined", joined).put("qaPreferencesRestored", prefsRestored).put("ownedFixtureRemoved", fixtureRemoved)
                .put("observerDetached", !LocalExperimentDiagnostics.attached).put("events", JSONArray(events.map(::jsonEvent)))
                .put("memorySignalSimulated", case == Case.MEMORY).put("osMemoryPressureProven", false)
                .put("normalIdleCpuProcessDeathRequired", false)
                .put("sameWeightsSpeedComparison", false).put("operatorExecutionProven", false)
                .put("requiresJUnitAndExactHostState", true).toString()) }) }
            cleanupFailure?.let { if (primary != null) primary!!.addSuppressed(it) else throw AssertionError("Owned cleanup failed", it) }
        }
    }

    private fun assertOrderedProduction(events: List<LocalExperimentDebugEvent>) {
        assertTrue(events.isNotEmpty()); assertEquals(1, events.map { it.owner }.toSet().size); assertTrue(events.first().owner > 0)
        fun one(phase: LocalExperimentDebugPhase) = events.single { it.phase == phase }
        val route = one(LocalExperimentDebugPhase.TASKER_COMPLETE)
        // This short request admits either tier; classifier accuracy remains unqualified.
        assertTrue(route.tier in setOf(AutomaticTaskTier.SIMPLE, AutomaticTaskTier.COMPLEX))
        assertEquals(AutomaticAppContext.NONE, route.context)
        assertEquals(LocalExperimentDebugFinish.STOP, route.finish); assertTrue(requireNotNull(route.outputTokens) in 1..32)
        assertTrue(requireNotNull(route.promptTokens) > 0)
        assertEquals(RustInferenceLoadedBackend.CPU, one(LocalExperimentDebugPhase.TASKER_LOAD).loadedBackend)
        val answer = one(LocalExperimentDebugPhase.ANSWER_COMPLETE)
        assertEquals(LocalExperimentDebugFinish.EOS, answer.finish); assertTrue(requireNotNull(answer.outputTokens) in 1..256)
        assertTrue(requireNotNull(answer.promptTokens) in 1..RustInferenceNpuPolicy.CONTEXT)
        assertEquals(RustInferenceLoadedBackend.QUALCOMM_NPU, one(LocalExperimentDebugPhase.ANSWER_LOAD).loadedBackend)
        val dispatch = one(LocalExperimentDebugPhase.ANSWER_DISPATCH)
        assertTrue(route.atNanos <= one(LocalExperimentDebugPhase.TASKER_DEAD).atNanos)
        assertTrue(one(LocalExperimentDebugPhase.TASKER_DEAD).atNanos <= dispatch.atNanos)
        assertTrue(one(LocalExperimentDebugPhase.PREPARED).atNanos <= dispatch.atNanos)
        assertTrue(dispatch.atNanos <= one(LocalExperimentDebugPhase.ANSWER_GENERATE).atNanos)
        assertTrue(one(LocalExperimentDebugPhase.ANSWER_GENERATE).atNanos <= one(LocalExperimentDebugPhase.ANSWER_FIRST_DELTA).atNanos)
        assertTrue(one(LocalExperimentDebugPhase.ANSWER_FIRST_DELTA).atNanos <= answer.atNanos)
        assertTrue(answer.atNanos <= one(LocalExperimentDebugPhase.ANSWER_DEAD).atNanos)
        assertTrue(one(LocalExperimentDebugPhase.ANSWER_DEAD).atNanos <= one(LocalExperimentDebugPhase.RETIRED).atNanos)
        assertDeaths(events)
    }
    private fun assertDeaths(events: List<LocalExperimentDebugEvent>) {
        for (phase in listOf(LocalExperimentDebugPhase.TASKER_DEAD, LocalExperimentDebugPhase.ANSWER_DEAD)) {
            val death = requireNotNull(events.single { it.phase == phase }.death)
            assertTrue(death.pid > 0 && death.pid != Process.myPid()); assertTrue(death.binderDeath && death.processAbsent)
        }
    }
    private fun workerProcesses(app: Context) = app.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
        .filter { it.uid == Process.myUid() && it.processName in setOf(QA + ":inference", QA + ":overlap_tasker") }
    private fun managedInventory(app: Context): List<String> {
        val roots = listOf(File(app.noBackupFilesDir.canonicalFile, "local-vision"), File(app.noBackupFilesDir.canonicalFile, "local-backends/geniex/${GenieXRuntimePack.VERSION}/${GenieXRuntimePack.MANIFEST_SHA}"))
        return roots.flatMap { root ->
            assertEquals(root.absolutePath, root.canonicalPath); assertTrue(root.isDirectory)
            root.walkTopDown().map { file ->
                assertEquals(file.absolutePath, file.canonicalPath)
                val metadata = file.isFile && (file.name.endsWith(".json") || file.name == "installed.txt")
                val hash = if (metadata) { assertTrue(file.length() <= 256 * 1024); sha(file.readBytes()) } else ""
                listOf(file.canonicalPath, file.isDirectory, if (file.isFile) file.length() else 0, file.lastModified(), hash).joinToString(":")
            }.toList()
        }.sorted()
    }
    private fun assertPlan(answer: String) {
        val sample = publicSample(answer)
        assertTrue("Completed three-step public fractions plan required; answer=" + JSONObject.quote(sample),
            answer.codePointCount(0, answer.length) in 40..300 && completeThreeStepPlan(answer) &&
                Regex("\\bfractions?\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer) &&
                Regex("\\b(practice|learn|understand|start|review|solve|example|numerator|denominator)\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer))
        assertFalse("No hidden/native/tool/routing output", "<|" in answer || "<think>" in answer || "</think>" in answer ||
            Regex("(SIMPLE|COMPLEX)\\|", RegexOption.IGNORE_CASE).containsMatchIn(answer) || Regex("ripple_[a-z]", RegexOption.IGNORE_CASE).containsMatchIn(answer))
        assertFalse('\uFFFD' in answer)
    }
    private fun emitPublicAnswer(instrumentation: android.app.Instrumentation, case: Case, answer: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("ripple59ProductionHeterogeneousPublicAnswer", JSONObject()
            .put("schema", 1).put("syntheticOnly", true).put("case", case.name).put("question", QUESTION)
            .put("sample", publicSample(answer)).put("acceptedAsPass", false).toString()) })
    }
    private fun jsonEvent(event: LocalExperimentDebugEvent) = JSONObject().put("owner", event.owner).put("phase", event.phase.name)
        .put("atNanos", event.atNanos).put("tier", event.tier?.name ?: JSONObject.NULL).put("context", event.context?.name ?: JSONObject.NULL)
        .put("backend", event.backend?.name ?: JSONObject.NULL).put("loadedBackend", event.loadedBackend?.name ?: JSONObject.NULL)
        .put("promptTokens", event.promptTokens ?: JSONObject.NULL).put("outputTokens", event.outputTokens ?: JSONObject.NULL)
        .put("finish", event.finish?.name ?: JSONObject.NULL).put("death", event.death?.let {
            JSONObject().put("pid", it.pid).put("binderDeath", it.binderDeath).put("processAbsent", it.processAbsent)
        } ?: JSONObject.NULL)
    private fun frozenMap(prefs: SharedPreferences): Map<String, Any?> = prefs.all.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
    private fun put(editor: SharedPreferences.Editor, key: String, value: Any?) {
        when (value) {
            is Boolean -> editor.putBoolean(key, value); is String -> editor.putString(key, value)
            is Int -> editor.putInt(key, value); is Long -> editor.putLong(key, value); is Float -> editor.putFloat(key, value)
            is Set<*> -> { require(value.all { it is String }); @Suppress("UNCHECKED_CAST") editor.putStringSet(key, value as Set<String>) }
            else -> error("Unsupported typed QA preference")
        }
    }
    companion object {
        private const val QA = "com.plasticbuild.ripple.qa59"
        private const val QUESTION = "Give a three-step plan for learning fractions."
        private const val STOP_KEY = "local_ai_stopped"
        private val CONFIGURED_KEYS = setOf(DeveloperOptions.KEY, LocalHeterogeneousPreferences.KEY, "local_ai_model_profile",
            "local_ai_automatic_model", "local_ai_fusion", LocalAutomaticTaskingPreferences.KEY, AutomaticTaskingAiPreferences.KEY,
            "rust_inference_backend", STOP_KEY, "chat_history_saving", "user_memory_enabled", "user_memory_auto", WorkspaceStore.ENABLED_KEY,
            ChatRoutingSettings.LOCAL_ONLY_KEY, AssistantHelpSettings.LOCAL_KEY, AssistantHelpSettings.ONLINE_KEY,
            BackgroundResponseSettings.KEY, LocalAnswerStreaming.KEY, LocalReplyLimitPreferences.THINKING_KEY)
        private val OWNED_KEYS = CONFIGURED_KEYS + LocalReplyLimitPreferences.LIMIT_KEY + setOf(
            "assistant_prompt_v1_general_shared", "assistant_prompt_v1_general_local", "assistant_prompt_v1_chat_shared", "assistant_prompt_v1_chat_local")
        private fun publicSample(value: String) = value.substring(0, value.offsetByCodePoints(0, minOf(300, value.codePointCount(0, value.length))))
        private fun sha(raw: ByteArray) = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it.toInt() and 255) }
        internal fun completeThreeStepPlan(answer: String): Boolean {
            val lines = answer.trim().lines().map(String::trim).filter(String::isNotEmpty)
            if (lines.size != 3 || answer.trim().split(Regex("\\s+")).size > 60) return false
            if ("..." in answer || '\u2026' in answer || Regex("[`*#<>]").containsMatchIn(answer)) return false
            return lines.withIndex().all { (index, line) ->
                val prefix = "${index + 1}. "
                if (!line.startsWith(prefix)) false else line.removePrefix(prefix).let { body ->
                    body.split(Regex("\\s+")).size >= 3 && body.lastOrNull() in listOf('.', '!', '?') &&
                        Regex("[A-Za-z]").containsMatchIn(body) && !Regex("(?:^|\\s)[0-9]+[.)]\\s").containsMatchIn(body)
                }
            }
        }
    }
}
