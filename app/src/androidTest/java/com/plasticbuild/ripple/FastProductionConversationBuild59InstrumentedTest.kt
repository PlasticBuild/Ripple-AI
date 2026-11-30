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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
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

/** Physical QA59 QA4 composer fixture compiled with the matched application and test APK. */
@RunWith(AndroidJUnit4::class)
class FastProductionConversationBuild59InstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun publicAppleUsesRealHomeConversationAndRecordsActualNativePromptCost() {
        runPublicConversation(QUESTION)
    }

    @Test fun publicNpuAppleUsesRealHomeConversationAndRecordsActualNativePromptCost() {
        runPublicConversation(QUESTION, npu = true)
    }

    @Test fun publicNpuWarOf1812UsesRealHomeConversationAndReturnsFactualAnswer() {
        assumeTrue("Explicit public War of 1812 case opt-in is required",
            InstrumentationRegistry.getArguments().getString("b59WarOf1812ProductionConversation") == "qa59-explicit")
        runPublicConversation(WAR_QUESTION, npu = true)
    }

    @Test fun publicWarOf1812UsesRealHomeConversationAndReturnsFactualAnswer() {
        assumeTrue("Explicit public War of 1812 case opt-in is required",
            InstrumentationRegistry.getArguments().getString("b59WarOf1812ProductionConversation") == "qa59-explicit")
        runPublicConversation(WAR_QUESTION)
    }

    private fun runPublicConversation(question: String, npu: Boolean = false) {
        require(question == QUESTION || question == WAR_QUESTION)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Explicit physical QA59 QA4 test opt-in is required",
            InstrumentationRegistry.getArguments().getString(if (npu) "b59NpuProductionConversation" else "b59FastProductionConversation") == "qa59-r4-explicit")
        val app = instrumentation.targetContext.applicationContext
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(135, BuildConfig.VERSION_CODE)
        assertEquals("Build 59", BuildConfig.VERSION_NAME)
        assertTrue("Physical ARM64 only", Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertNull("Host establishes offline state; this test never changes radios",
            app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse("Do not overlap public-model transfers", ModelDownloadWork.hasWork())
        val original = app.getSharedPreferences("circle_custom", 0)
        val originalValues = original.all.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        assertTrue("Never clear a saved Stop or malformed setting", !originalValues.containsKey(STOP_KEY) || originalValues[STOP_KEY] == false)
        assertTrue("Do not disturb an existing diagnostic recording", originalValues[DEBUG_ENABLED] in listOf(null, false))
        assertTrue("Do not disturb an existing diagnostic recording", originalValues[DEBUG_RECORDING] in listOf(null, false))
        val processes = app.getSystemService(ActivityManager::class.java)
        assertFalse("Cold worker admission must not interrupt another QA owner", processes.runningAppProcesses.orEmpty().any {
            it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
        })
        val active = LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
        assertEquals(0L, active.get())
        val savedBackend = LocalInferencePreferences.backend(app)
        if (!npu) assertTrue("CPU or saved Automatic policy only", savedBackend in setOf(
            RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.AUTOMATIC))
        else {
            assertTrue("The NPU backend key must have a restorable exact type/value", !originalValues.containsKey(BACKEND_KEY) ||
                originalValues[BACKEND_KEY] in RustInferenceWorkerBackend.entries.map { it.name })
            assertTrue("The verified NPU runtime must already be installed on the supported phone", GenieXRuntimePack.supportedDevice() && GenieXRuntimePack.installed(app))
        }
        assertEquals("DENSE", LocalInferencePreferences.cache(app).name)
        assertFalse(DebugDiagnostics.status.value.enabled)
        assertFalse(DebugDiagnostics.status.value.privateBlocked)
        val profile = if (npu) LocalModelCatalog.qwen35Q4Text else LocalModelCatalog.smallestProfile
        val expectedFiles = if (npu) NPU_FILES else FAST_FILES
        assertEquals(if (npu) "qwen35_08b_q4_0_text" else "balanced", profile.id)
        assertEquals(if (npu) NPU_REVISION else FAST_REVISION, profile.revision)
        assertEquals(expectedFiles.keys, profile.files.map { it.name }.toSet())
        profile.files.forEach { pin -> assertEquals(expectedFiles.getValue(pin.name), pin.size to pin.sha256) }
        if (npu) {
            assertFalse(profile.supportsImages)
            assertEquals(RustInferenceNpuPolicy.DIRECTORY, profile.directoryName)
        }
        val files = requireNotNull(LocalModelManager.installedModel(app, profile.id)) {
            if (npu) "Explicitly install the pinned managed public Q4_0 pack first; this test never downloads models."
            else "Explicitly install the pinned managed public Fast pair first; this test never downloads models."
        }
        val installedBefore = installedSnapshot(app, profile, files, npu)
        val modelParentBefore = managedParentInventory(app)
        // Own the three selection keys and, only for NPU, the backend; retain every other key exactly.
        assertTrue(!originalValues.containsKey(MODEL_KEY) || originalValues[MODEL_KEY] is String)
        listOf(AUTOMATIC_KEY, FUSION_KEY).forEach { key ->
            assertTrue(!originalValues.containsKey(key) || originalValues[key] is Boolean)
        }
        val selectionKeys = listOf(MODEL_KEY, AUTOMATIC_KEY, FUSION_KEY) + if (npu) listOf(BACKEND_KEY) else emptyList()
        val globalSelectionValues = originalValues + mapOf(MODEL_KEY to profile.id,
            AUTOMATIC_KEY to false, FUSION_KEY to false) + if (npu) mapOf(BACKEND_KEY to RustInferenceWorkerBackend.QUALCOMM_NPU.name) else emptyMap()
        LocalVisionRuntime.initialize(app)
        assertFalse("Never resume a stopped engine", LocalVisionRuntime.paused.value)

        val prefix = (if (npu) "npu59-production-" else "fast59-production-") + "${UUID.randomUUID()}-"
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
        var fixtureValues: Map<String, *>? = null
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
        var chat: LumoConversation? = null
        var partialRenderedWhileNativeActive = false
        var partialCharacters = 0
        var partialMs = -1L
        var terminalMs = -1L
        var finalCharacters = 0
        var finalEatingInstructionPassed = false
        var finalWarOf1812AnswerPassed = false
        var finalRenderedAfterExplicitScroll = false
        var joined = false
        var originalPrefsPreserved = false
        var globalSelectionOwned = false
        var fixtureRemoved = false
        var managedModelsRetained = false
        var diagnosticRestored = false
        var diagnosticOwned = false
        var bodyPassed = false
        var timeline = JSONObject()
        val terminalRenderDiagnostics = JSONObject()
        var primary: Throwable? = null
        var start = 0L
        try {
            assertEquals("Refuse a concurrent QA preference change before ownership", originalValues, original.all.toMap())
            globalSelectionOwned = true // A failed synchronous commit still changes the in-memory map.
            assertTrue(original.edit().putString(MODEL_KEY, profile.id)
                .putBoolean(AUTOMATIC_KEY, false).putBoolean(FUSION_KEY, false)
                .apply { if (npu) putString(BACKEND_KEY, RustInferenceWorkerBackend.QUALCOMM_NPU.name) }.commit())
            assertEquals(globalSelectionValues, original.all.toMap())
            assertEquals(false, LocalModelManager.automatic(app))
            assertEquals(false, LocalFusion.enabled(app))
            assertEquals(profile.id, LocalModelManager.selectedProfile(app).id)
            if (npu) assertEquals(RustInferenceWorkerBackend.QUALCOMM_NPU, LocalInferencePreferences.backend(app))
            assertTrue(prefs.edit().putString("local_ai_model_profile", profile.id)
                .putBoolean("local_ai_automatic_model", false).putBoolean("local_ai_fusion", false)
                .putBoolean(STOP_KEY, false).putBoolean("chat_history_saving", false)
                .putBoolean("user_memory_enabled", false).putBoolean("user_memory_auto", false)
                .putBoolean(WorkspaceStore.ENABLED_KEY, false).putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
                .putBoolean(AssistantHelpSettings.LOCAL_KEY, false).putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
                .putBoolean(BackgroundResponseSettings.KEY, false).putBoolean(LocalAnswerStreaming.KEY, true)
                .putBoolean(LocalReplyLimitPreferences.THINKING_KEY, false)
                .apply { if (npu) putString(BACKEND_KEY, RustInferenceWorkerBackend.QUALCOMM_NPU.name) }.commit())
            assertFalse(prefs.contains(LocalReplyLimitPreferences.LIMIT_KEY))
            assertEquals(LocalReplyPolicy(300, false), LocalReplyLimitPreferences.capture(isolated))
            assertFalse(LocalModelManager.automatic(isolated))
            assertFalse(LocalFusion.enabled(isolated))
            assertEquals(profile.id, LocalModelManager.selectedProfile(isolated).id)
            if (npu) assertEquals(RustInferenceWorkerBackend.QUALCOMM_NPU, LocalInferencePreferences.backend(isolated))
            OnlineMediaSettings.setMode(isolated, OnlineMediaMode.ERASE_METADATA)
            fixtureValues = prefs.all.toMap()
            assertTrue(diagnosticRoot.mkdir())
            assertTrue(diagnosticCache.mkdir())
            // Only the new fixture's journal is enabled. Existing QA diagnostic files are not opened or cleared.
            DebugDiagnostics.resetMemoryForTest()
            diagnosticOwned = true
            DebugDiagnostics.setEnabled(diagnosticContext, true)
            assertTrue(DebugDiagnostics.status.value.enabled && DebugDiagnostics.status.value.recording)
            assertFalse(DebugDiagnostics.status.value.privateBlocked)
            val resolved = runBlocking { requireNotNull(LocalModelManager.resolveForTask(isolated, LocalModelTask.CHAT)) }
            assertEquals(profile.id, resolved.profile.id)
            assertFalse(resolved.fusion)
            assertEquals(files, resolved.files)
            val concrete = runBlocking {
                val assets = RustInferenceModelAssets.resolve(app, resolved.files.modelPath, resolved.files.projectorPath)
                LocalComputePolicy.resolve(RustInferenceWorkerModel(assets.profile, resolved.files.modelPath,
                    resolved.files.projectorPath, assets.originalAssets, if (npu) RustInferenceWorkerBackend.QUALCOMM_NPU else savedBackend, LocalInferencePreferences.cache(app)),
                    LocalModelManager.automatic(app), LocalFusion.enabled(app))
            }.let { it.copy(model = RustInferenceNpuPolicy.modelPath(it.backend, it.model)) }
            assertEquals("The measured descriptor must resolve to the explicitly selected backend",
                if (npu) RustInferenceWorkerBackend.QUALCOMM_NPU else RustInferenceWorkerBackend.CPU, concrete.backend)
            if (npu) {
                assertEquals(RustInferenceWorkerProfile.QWEN35_TEXT, concrete.profile)
                RustInferenceNpuPolicy.validate(concrete)
            }
            compose.runOnUiThread {
                // Match MainActivity before input; an unspecified test host can pan the whole chat under the IME.
                compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                assertEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                    compose.activity.window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
                chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                    ghost = false, initiallyNoLearning = false)
            }
            val current = requireNotNull(chat)
            compose.setContent {
                CompositionLocalProvider(LocalContext provides isolated) {
                    MaterialTheme {
                        Surface(Modifier.fillMaxSize()) {
                            LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null, home = true,
                                conversationOverride = current, voiceActive = false, hostBraveWebsite = false)
                        }
                    }
                }
            }
            compose.onNode(hasSetTextAction()).performTextInput(question)
            compose.onNodeWithContentDescription("Send message").assertIsEnabled()
            compose.runOnIdle {
                assertTrue(!original.contains(STOP_KEY) || original.all[STOP_KEY] == false)
                assertFalse(LocalVisionRuntime.paused.value)
                assertFalse(current.ghost)
                assertFalse(current.noLearning)
                assertTrue(current.messages.isEmpty())
                start = SystemClock.elapsedRealtime()
            }
            compose.onNodeWithContentDescription("Send message").performClick()
            // Compose semantics only: no accessibility dump, screenshot, CTS lifecycle query or browser action during inference.
            compose.waitUntil(BUDGET_MS) {
                if (!partialRenderedWhileNativeActive && current.busy && active.get() > 0L && current.streaming.isNotBlank()) {
                    val candidate = current.streaming
                    val displayed = runCatching {
                        compose.onNode(hasText(lumoLinkedText(candidate, Color.Blue) {}.text, substring = true) and hasAnyAncestor(hasTestTag("chat-response")),
                            useUnmergedTree = true).assertIsDisplayed()
                    }.isSuccess
                    if (displayed && current.busy && active.get() > 0L && current.messages.none { it.role == "assistant" }) {
                        partialRenderedWhileNativeActive = true
                        partialCharacters = candidate.codePointCount(0, candidate.length)
                        partialMs = SystemClock.elapsedRealtime() - start
                    }
                }
                !current.busy
            }
            compose.runOnIdle {
                terminalMs = SystemClock.elapsedRealtime() - start
                assertNull("Real local completion must succeed without a helper", current.error)
                val answer = current.messages.single { it.role == "assistant" }
                finalCharacters = answer.text.codePointCount(0, answer.text.length)
            }
            DebugDiagnostics.awaitDiskForTest()
            val saved = File(diagnosticRoot, "diagnostics/events-v1.bin")
            assertEquals(saved.absolutePath, saved.canonicalPath)
            assertTrue(saved.isFile && saved.length() in 16..DiagnosticJournal.MAX_STORED_BYTES.toLong())
            val journal = DiagnosticJournal()
            assertTrue("Actual numeric journal must decode", journal.restore(saved.readBytes()))
            timeline = nativeTimeline(journal.snapshot(), npu)
            compose.runOnIdle {
                val answer = current.messages.single { it.role == "assistant" }
                when (question) {
                    QUESTION -> {
                        val sample = answer.text.substring(0, answer.text.offsetByCodePoints(0,
                            minOf(300, answer.text.codePointCount(0, answer.text.length))))
                        instrumentation.sendStatus(2, Bundle().apply {
                            putString("ripple59ApplePublicAnswer", JSONObject().put("schema", 1)
                                .put("syntheticOnly", true).put("question", QUESTION).put("answer", sample)
                                .put("sampleUnicodeCharacters", sample.codePointCount(0, sample.length))
                                .put("acceptedAsPass", false).toString())
                        })
                        assertEatingInstruction(answer.text)
                        if (npu) {
                            assertFalse("No truncated public answer", answer.text.trimEnd().endsWith("...") || answer.text.trimEnd().endsWith('\u2026'))
                            assertFalse("No observed nonsensical seed/tongue advice", NPU_SEED_TONGUE.containsMatchIn(answer.text))
                        }
                        finalEatingInstructionPassed = true
                    }
                    WAR_QUESTION -> {
                        val sample = answer.text.substring(0, answer.text.offsetByCodePoints(0,
                            minOf(300, answer.text.codePointCount(0, answer.text.length))))
                        instrumentation.sendStatus(2, Bundle().apply {
                            putString("ripple59WarOf1812PublicAnswer", JSONObject().put("schema", 1)
                                .put("syntheticOnly", true).put("question", WAR_QUESTION).put("answer", sample)
                                .put("sampleTruncated", sample.length != answer.text.length)
                                .put("acceptedAsPass", false).toString())
                        })
                        assertWarOf1812Answer(answer.text); finalWarOf1812AnswerPassed = true
                    }
                }
                assertTrue(finalCharacters <= 300)
                assertEquals(listOf("user", "assistant"), current.messages.map { it.role })
                assertEquals(question, current.messages.first().text)
                assertTrue(answer.tools.isEmpty())
                assertEquals(0, current.messages.sumOf { it.attachments.size })
                assertEquals(ChatProvider.LOCAL, current.provider)
                assertNull(current.onlineConsentPending)
                assertNull(current.braveWebsite.pending)
            }
            // Explicit post-completion viewport operation: timing above excludes this scroll and visibility wait.
            // This proves the answer can be shown after scrolling, not automatic terminal visibility.
            val finalMessage = current.messages.single { it.role == "assistant" }
            val finalText = hasText(lumoLinkedText(finalMessage.text, Color.Blue) {}.text) and
                hasAnyAncestor(hasTestTag("chat-message-${finalMessage.id}"))
            val expectedFinalText = lumoLinkedText(finalMessage.text, Color.Blue) {}.text
            terminalRenderDiagnostics.put("beforeScroll", finalRenderSample(current, finalMessage, expectedFinalText))
            try {
                compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-message-${finalMessage.id}"))
                terminalRenderDiagnostics.put("scrollReturned", true)
                compose.waitUntil(5_000) {
                    runCatching { compose.onNode(finalText, useUnmergedTree = true).assertIsDisplayed() }.isSuccess
                }
                compose.onNode(finalText, useUnmergedTree = true).assertIsDisplayed()
                finalRenderedAfterExplicitScroll = true
            } finally {
                terminalRenderDiagnostics.put("afterScroll", finalRenderSample(current, finalMessage, expectedFinalText))
            }
            bodyPassed = true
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
                runBlocking { withTimeout(12_000) { LocalVisionRuntime.withModelReleased(files.modelPath, files.projectorPath) { Unit } } }
                assertEquals(0L, active.get())
                if (npu) runBlocking {
                    withTimeout(3_000) {
                        while (processes.runningAppProcesses.orEmpty().any {
                            it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
                        }) delay(10)
                    }
                }
                joined = true
            }
            // Restore the logger independently even if native retirement or a state assertion fails.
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
                assertTrue("Never restore global selection while native retirement is unknown", joined)
                assertEquals(0L, active.get())
                if (globalSelectionOwned) {
                    // Refuse unrelated concurrent changes or a new Stop; restore only the owned selection keys.
                    restoreOwnQaResumeBookkeeping(original, globalSelectionValues)
                    val editor = original.edit()
                    selectionKeys.forEach { key ->
                        if (!originalValues.containsKey(key)) editor.remove(key)
                        else when (val value = originalValues[key]) {
                            is String -> editor.putString(key, value)
                            is Boolean -> editor.putBoolean(key, value)
                            else -> error("Owned QA selection type changed")
                        }
                    }
                    assertTrue(editor.commit())
                    globalSelectionOwned = false
                }
                assertEquals("Every original QA preference remains exact", originalValues, original.all.toMap())
                originalPrefsPreserved = true
            }
            cleanup {
                assertEquals(files, LocalModelManager.installedModel(app, profile.id))
                assertEquals(installedBefore, installedSnapshot(app, profile, files, npu))
                assertEquals(modelParentBefore, managedParentInventory(app))
                managedModelsRetained = true
                fixtureValues?.let { assertEquals(it, prefs.all.toMap()) }
                assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
                assertTrue("Retain fixtures if native retirement or logger restoration is unconfirmed", joined && diagnosticRestored)
                // Refuse unknown files; remove only empty directories owned by this exact fresh fixture.
                listOf(File(diagnosticCache, "diagnostics"), File(diagnosticRoot, "diagnostics"), diagnosticCache).forEach { directory ->
                    assertEquals(directory.absolutePath, directory.canonicalPath)
                    if (directory.exists()) { assertTrue(directory.isDirectory && directory.list()!!.isEmpty()); assertTrue(directory.delete()) }
                }
                if (diagnosticRoot.exists()) { assertTrue(diagnosticRoot.list()!!.isEmpty()); assertTrue(diagnosticRoot.delete()) }
                val ownedNames = synchronized(names) { names.toList() }
                ownedNames.forEach {
                    assertTrue(it.startsWith(prefix))
                    // Join earlier apply() writes before deleting this fixture's preferences.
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
                putString(if (npu) "ripple59NpuProductionConversation" else "ripple59FastProductionConversation", JSONObject().put("schema", 1).put("syntheticOnly", true)
                    .put("bodyPassed", bodyPassed).put("question", question).put("homeChat", true).put("ghost", false)
                    .put("profile", profile.id).put("revision", profile.revision).put("backend", if (npu) "qualcomm_npu" else "cpu").put("cache", "dense")
                    .put("manualModel", true).put("thinking", false).put("localOnly", true).put("helpersEnabled", false)
                    .put("defaultVisibleCharacterLimit", 300).put("terminalMs", terminalMs).put("finalCharacters", finalCharacters)
                    .put("startBoundary", "Immediately before Compose composer Send click")
                    .put("finalEatingInstructionPassed", finalEatingInstructionPassed)
                    .apply { if (question == WAR_QUESTION) put("finalWarOf1812AnswerPassed", finalWarOf1812AnswerPassed) }
                    .put("finalRenderedAfterExplicitScroll", finalRenderedAfterExplicitScroll)
                    .put("terminalRenderDiagnostics", terminalRenderDiagnostics)
                    .put("finalViewportAction", "Explicit post-completion LazyColumn scroll; excluded from terminalMs; no automatic visibility claim")
                    .put("partialRenderedWhileNativeActive", partialRenderedWhileNativeActive)
                    .put("partialCharacters", partialCharacters).put("partialMs", partialMs).put("native", timeline)
                    .put("joinedRetirement", joined).put("originalQaPreferencesPreserved", originalPrefsPreserved)
                    .put("managedModelsRetained", managedModelsRetained).put("fixtureRemoved", fixtureRemoved)
                    .put("originalDisabledDiagnosticsRestored", diagnosticRestored).put("observationBudgetMs", BUDGET_MS)
                    .put("scope", if (npu) "Matched QA59 real home composer; manual Q4_0 NPU, default 300-character reply policy; no CPU fallback or operator-execution claim"
                        else "Matched QA59 QA4 real home conversation and shared UI; actual prompt count; no Launcher, role change or matched 485-token claim")
                    .put("requiresJUnitAndHostStatePass", true).toString())
            })
            cleanupFailure?.let { failure ->
                if (primary != null) primary.addSuppressed(failure) else throw AssertionError("Owned fixture cleanup failed", failure)
            }
        }
    }

    /** Post-terminal only; scoped to this fresh public conversation, never a general UI dump. */
    private fun finalRenderSample(current: LumoConversation, message: LumoMessage, expected: String): JSONObject = try {
        val tag = "chat-message-${message.id}"
        val displayProjection = message.displayText?.let { lumoLinkedText(it, Color.Blue) {}.text }
        val result = JSONObject().put("busy", current.busy).put("submitted", current.submitted)
            .put("completedIdMatches", current.completedReplyId == message.id)
            .put("sameFinalMessage", current.messages.lastOrNull()?.id == message.id)
            .put("messageCount", current.messages.size).put("displayTextPresent", message.displayText != null)
            .put("displayTextEqualsText", message.displayText == message.text)
            .put("displayProjectionEqualsExpected", displayProjection == expected)
            .put("expectedLength", expected.length).put("displayProjectionLength", displayProjection?.length ?: -1)
        compose.runOnUiThread {
            val host = compose.activity
            val decor = host.window.decorView
            val visible = android.graphics.Rect()
            val hasVisibleRect = decor.getGlobalVisibleRect(visible)
            val insets = if (Build.VERSION.SDK_INT >= 30) decor.rootWindowInsets else null
            result.put("host", JSONObject().put("lifecycle", host.lifecycle.currentState.name)
                .put("finishing", host.isFinishing).put("destroyed", host.isDestroyed)
                .put("attached", decor.isAttachedToWindow).put("shown", decor.isShown)
                .put("focused", decor.hasWindowFocus()).put("windowVisibility", decor.windowVisibility)
                .put("width", decor.width).put("height", decor.height)
                .put("hasGlobalVisibleRect", hasVisibleRect).put("globalVisibleRect", visible.toShortString())
                .put("imeVisible", if (Build.VERSION.SDK_INT >= 30)
                    insets?.isVisible(android.view.WindowInsets.Type.ime()) ?: JSONObject.NULL else JSONObject.NULL)
                .put("imeInsets", if (Build.VERSION.SDK_INT >= 30)
                    insets?.getInsets(android.view.WindowInsets.Type.ime())?.toString() ?: JSONObject.NULL else JSONObject.NULL)
                .put("softInputMode", host.window.attributes.softInputMode))
        }
        val expectedMatcher = hasText(expected) and hasAnyAncestor(hasTestTag(tag))
        val descendants = hasAnyAncestor(hasTestTag(tag)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        fun sample(label: String, matcher: SemanticsMatcher) {
            try {
                val matches = compose.onAllNodes(matcher, useUnmergedTree = true)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                val reports = JSONArray()
                matches.take(12).forEach { node ->
                    val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty()
                    val scroll = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                    val report = JSONObject().put("id", node.id).put("placed", node.layoutInfo.isPlaced)
                        .put("boundsInRoot", node.boundsInRoot.toString()).put("boundsInWindow", node.boundsInWindow.toString())
                        .put("textCount", texts.size).put("textLengths", JSONArray(texts.map { it.text.length }))
                        .put("containsExpected", texts.any { it.text == expected })
                        .put("containsDisplayProjection", texts.any { it.text == displayProjection })
                    if (scroll != null) report.put("scrollValue", scroll.value()).put("scrollMax", scroll.maxValue())
                    reports.put(report)
                }
                result.put(label, JSONObject().put("count", matches.size).put("nodes", reports))
            } catch (failure: Throwable) {
                result.put(label, JSONObject().put("sampleFailureClass", failure.javaClass.simpleName))
            }
        }
        sample("finalRow", hasTestTag(tag))
        sample("finalBody", hasTestTag("$tag-body"))
        sample("finalTextDescendants", descendants)
        sample("exactTextInFinalRow", expectedMatcher)
        sample("exactTextAnywhere", hasText(expected))
        sample("viewport", hasTestTag("chat-messages"))
        sample("composer", hasTestTag("home-composer"))
        result.put("rowDisplayed", runCatching { compose.onNodeWithTag(tag, useUnmergedTree = true).isDisplayed() }.getOrDefault(false))
            .put("exactTextDisplayed", runCatching { compose.onNode(expectedMatcher, useUnmergedTree = true).isDisplayed() }.getOrDefault(false))
    } catch (failure: Throwable) {
        JSONObject().put("sampleFailureClass", failure.javaClass.simpleName)
    }

    private fun nativeTimeline(all: List<DiagnosticRow>, npu: Boolean = false): JSONObject {
        val starts = all.filter { it.event == DiagnosticEvent.INFERENCE_START }
        assertEquals("An ordinary manual answer should make one real native generation", 1, starts.size)
        val sequence = starts.single().sequence
        val rows = all.filter { it.inferenceSequence == sequence }
        fun one(event: DiagnosticEvent) = rows.single { it.event == event }
        val dispatch = one(DiagnosticEvent.INFERENCE_DISPATCH)
        assertEquals(if (npu) DiagnosticModel.QWEN35_TEXT else DiagnosticModel.FAST, dispatch.model)
        assertEquals(if (npu) DiagnosticBackend.QUALCOMM_NPU else DiagnosticBackend.CPU, dispatch.requestedBackend)
        val load = one(DiagnosticEvent.INFERENCE_LOAD_END)
        assertEquals(if (npu) DiagnosticLoadedBackend.QUALCOMM_NPU else DiagnosticLoadedBackend.CPU, load.loadedBackend)
        val generated = one(DiagnosticEvent.INFERENCE_GENERATE_START)
        val first = one(DiagnosticEvent.INFERENCE_FIRST_ANSWER_DELTA)
        val end = one(DiagnosticEvent.INFERENCE_END)
        assertEquals(DiagnosticOutcome.SUCCESS, end.outcome)
        assertTrue(requireNotNull(end.promptTokens) > 0)
        assertTrue(requireNotNull(end.outputTokens) > 0)
        assertTrue(load.elapsedMs <= generated.elapsedMs && generated.elapsedMs <= first.elapsedMs && first.elapsedMs <= end.elapsedMs)
        return JSONObject().put("inferenceSequence", sequence).put("actualNativeGenerations", starts.size)
            .put("dispatchMs", dispatch.durationMs).put("loadMs", load.durationMs)
            .put("generateStartElapsedMs", generated.elapsedMs).put("firstAnswerElapsedMs", first.elapsedMs).put("endElapsedMs", end.elapsedMs)
            .put("postGenerateToFirstAnswerMs", first.elapsedMs - generated.elapsedMs).put("firstAnswerToEndMs", end.elapsedMs - first.elapsedMs)
            .put("firstAnswerSinceRequestMs", first.durationMs).put("endSinceRequestMs", end.durationMs)
            .put("promptTokens", end.promptTokens).put("outputTokens", end.outputTokens)
            .put("tokenCountForced", false).put("purePrefillOrDecodeMeasurement", false)
            .put("eventOrder", JSONArray(rows.map { it.event.name }))
            .apply { if (npu) put("actualRequestedBackend", dispatch.requestedBackend.name)
                .put("actualLoadedBackend", load.loadedBackend.name).put("operatorExecutionProven", false) }
    }

    private fun installedSnapshot(app: Context, profile: LocalModelProfile, files: LocalModelFiles, npu: Boolean = false): List<String> {
        val root = app.noBackupFilesDir.canonicalFile
        val directory = File(root, "local-vision/${profile.directoryName}")
        assertEquals(directory.absolutePath, directory.canonicalPath)
        assertEquals((if (npu) NPU_FILES else FAST_FILES).keys + "installed.txt", directory.listFiles()!!.map { it.name }.toSet())
        val expected = profile.revision + "\n" + profile.files.joinToString("\n") { "${it.name}:${it.size}:${it.sha256}" }
        val result = profile.files.flatMap { pin ->
            val file = File(directory, pin.name)
            assertEquals(file.absolutePath, file.canonicalPath)
            assertTrue(file.isFile)
            assertEquals(pin.size, file.length())
            listOf(file.canonicalPath, file.length().toString(), file.lastModified().toString())
        }
        assertEquals(File(directory, profile.files.single { !it.name.startsWith("mmproj-") }.name).canonicalFile, File(files.modelPath).canonicalFile)
        if (npu) assertEquals("", files.projectorPath)
        else assertEquals(File(directory, profile.files.single { it.name.startsWith("mmproj-") }.name).canonicalFile, File(files.projectorPath).canonicalFile)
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
            assertEquals("Never erase a new user Stop", false, after[STOP_KEY])
            assertEquals(before, after - STOP_KEY)
            assertTrue(prefs.edit().remove(STOP_KEY).commit())
        }
        assertEquals(before, prefs.all.toMap())
    }

    private fun assertEatingInstruction(answer: String) {
        val sample = answer.substring(0, answer.offsetByCodePoints(0, minOf(300, answer.codePointCount(0, answer.length))))
        assertTrue("A practical eating instruction, not a label or question echo; public synthetic answer=" + JSONObject.quote(sample), answer.length >= 20 &&
            Regex("\\bapple\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer) && EATING_ACTION.containsMatchIn(answer))
        assertTrue(answer.trim().last() in ".!?")
        assertFalse("No protocol or hidden reasoning", "<|" in answer || "<think>" in answer || "</think>" in answer ||
            answer.trimStart().startsWith('{') || answer.trimStart().startsWith('['))
        assertFalse("Valid UTF-16", invalidUnicode(answer))
    }

    private fun assertWarOf1812Answer(answer: String) {
        val sample = answer.substring(0, answer.offsetByCodePoints(0, minOf(300, answer.codePointCount(0, answer.length))))
        assertTrue("Completed public history answer must name 1812, the United States and Britain; public synthetic answer=" + JSONObject.quote(sample),
            answer.length >= 20 && Regex("""\b1812\b""").containsMatchIn(answer) &&
                WAR_US.containsMatchIn(answer) && WAR_BRITAIN.containsMatchIn(answer))
        assertFalse("No invented European/Asian War of 1812 campaign theater; public synthetic answer=" + JSONObject.quote(sample),
            WAR_INVENTED_THEATERS.containsMatchIn(answer))
        assertTrue("Public historical summary must retain the 1812-1815 conflict span; public synthetic answer=" + JSONObject.quote(sample),
            Regex("""\b1815\b""").containsMatchIn(answer))
        assertFalse("No observed fabricated start/capture/battle claim; public synthetic answer=" + JSONObject.quote(sample),
            WAR_INVENTED_DETAILS.containsMatchIn(answer))
        // Treaty/date reference: https://www.archives.gov/milestone-documents/treaty-of-ghent
        // QA23's keyword-only check missed these actual false claims; keep that sample failed on review.
        assertFalse("No observed NPU fabricated conflict dates/outcome; public synthetic answer=" + JSONObject.quote(sample),
            WAR_NPU_INVENTED_DETAILS.containsMatchIn(answer))
        assertTrue(answer.trim().last() in ".!?")
        assertFalse("No truncated ellipsis", answer.trimEnd().endsWith("...") || answer.trimEnd().endsWith('\u2026'))
        assertFalse("No protocol or hidden reasoning", "<|" in answer || "<think>" in answer || "</think>" in answer ||
            answer.trimStart().startsWith('{') || answer.trimStart().startsWith('['))
        assertFalse("No refusal or intermediate search plan", WAR_REFUSAL.containsMatchIn(answer))
        assertFalse("Valid UTF-16", invalidUnicode(answer))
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
        const val WAR_QUESTION = "Tell me about the war of 1812."
        val WAR_US = Regex("""(?<![A-Za-z])(?:(?i:United States(?: of America)?)|U[.]?S[.]?(?:A[.]?)?)(?![A-Za-z])""")
        val WAR_BRITAIN = Regex("""\b(?:Britain|British)\b""", RegexOption.IGNORE_CASE)
        val WAR_INVENTED_THEATERS = Regex("""\b(?:battles|(?:military\s+)?campaigns)\s+(?:across|in)\s+North\s+America,\s*Europe,\s*and\s+(?:parts\s+of\s+)?Asia\b""", RegexOption.IGNORE_CASE)
        val WAR_INVENTED_DETAILS = Regex("""\b(?:October\s+10(?:,|\s)+\s*1812|USS\s+Pennsylvania|Battle\s+of\s+(?:the\s+)?Chesapeake\s+Bay)\b""", RegexOption.IGNORE_CASE)
        val WAR_NPU_INVENTED_DETAILS = Regex("""\b(?:from\s+October\s+1811|(?:concluded|ended|resulted)\s+(?:with|in)\s+(?:a\s+)?British\s+victory|December\s+14,?\s+1815)\b""", RegexOption.IGNORE_CASE)
        val WAR_REFUSAL = Regex("""\b(?:I\s+(?:cannot|can.t|am unable|do not know)|unable to (?:answer|provide)|let me (?:search|look)|I (?:need to|will) (?:search|look)|search results? (?:were|are) irrelevant)\b""", RegexOption.IGNORE_CASE)
        const val BACKEND_KEY = "rust_inference_backend"
        const val MODEL_KEY = "local_ai_model_profile"
        const val AUTOMATIC_KEY = "local_ai_automatic_model"
        const val FUSION_KEY = "local_ai_fusion"
        const val STOP_KEY = "local_ai_stopped"
        const val DEBUG_ENABLED = "debug_diagnostics_enabled"
        const val DEBUG_RECORDING = "debug_diagnostics_recording"
        const val FAST_REVISION = "1abed04b6fe71314d8c446a1371c03d7c332266d"
        val EATING_ACTION = Regex("\\b(wash|washed|washing|rinse|rinsing|bite|bites|biting|slice|slices|slicing|chew|chewing|cut|cuts|cutting|peel|peels|peeled|peeling)\\b", RegexOption.IGNORE_CASE)
        const val NPU_REVISION = "6ab461498e2023f6e3c1baea90a8f0fe38ab64d0"
        val NPU_FILES = mapOf("Qwen3.5-0.8B-Q4_0.gguf" to (507_154_688L to "444406ddd926550c724ec18d5120a9d40ded44908a063b0e66e9a7e5464c652c"))
        val NPU_SEED_TONGUE = Regex("""\bseeds?\b[^.!?\n]{0,48}\btongue\b""", RegexOption.IGNORE_CASE)
        val FAST_FILES = mapOf(
            "LFM2.5-VL-450M-Q8_0.gguf" to (379_219_104L to "263aca93039e22140d55e046831c700c796affa8143d7638581c488a30c712bc"),
            "mmproj-LFM2.5-VL-450m-Q8_0.gguf" to (102_815_168L to "ebfc428baa37efad8bae93864f914b2634a09009f91ad59f974fe1a1565d8561")
        )
    }
}
