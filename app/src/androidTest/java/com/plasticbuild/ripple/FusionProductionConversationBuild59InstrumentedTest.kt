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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
class FusionProductionConversationBuild59InstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun publicAppleUsesRealHomeConversationAndRecordsActualNativePromptCost() {
        runPublicConversation(QUESTION)
    }

    @Test fun publicWarOf1812UsesRealHomeConversationAndReturnsFactualAnswer() {
        assumeTrue("Explicit public War of 1812 case opt-in is required",
            InstrumentationRegistry.getArguments().getString("b59WarOf1812ProductionConversation") == "qa59-explicit")
        runPublicConversation(WAR_QUESTION)
    }

    private fun runPublicConversation(question: String) {
        require(question == QUESTION || question == WAR_QUESTION)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Explicit physical QA59 QA4 test opt-in is required",
            InstrumentationRegistry.getArguments().getString("b59FusionProductionConversation") == "qa59-r4-explicit")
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
        assertTrue("CPU or saved Automatic policy only", savedBackend in setOf(
            RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.AUTOMATIC))
        assertEquals("DENSE", LocalInferencePreferences.cache(app).name)
        assertFalse(DebugDiagnostics.status.value.enabled)
        assertFalse(DebugDiagnostics.status.value.privateBlocked)
        val profiles = LocalModelCatalog.standardProfiles
        assertEquals(PROFILE_FILES.keys.toList(), profiles.map { it.id })
        assertEquals(PROFILE_FILES.keys, LocalModelCatalog.requiredFusionIds)
        profiles.forEach { profile ->
            assertEquals(PROFILE_REVISIONS.getValue(profile.id), profile.revision)
            assertEquals(PROFILE_FILES.getValue(profile.id).keys, profile.files.map { it.name }.toSet())
            profile.files.forEach { pin -> assertEquals(PROFILE_FILES.getValue(profile.id).getValue(pin.name), pin.size to pin.sha256) }
        }
        val packs = profiles.associateWith { profile ->
            requireNotNull(LocalModelManager.installedModel(app, profile.id)) {
                "Explicitly install all three pinned standard public packs first; this test never downloads models."
            }
        }
        val installedBefore = profiles.associate { it.id to installedSnapshot(app, it, packs.getValue(it)) }
        val modelParentBefore = managedParentInventory(app)
        // Own only these three real Application selection keys; retain every other key exactly.
        assertTrue(!originalValues.containsKey(MODEL_KEY) || originalValues[MODEL_KEY] is String)
        listOf(AUTOMATIC_KEY, FUSION_KEY).forEach { key ->
            assertTrue(!originalValues.containsKey(key) || originalValues[key] is Boolean)
        }
        val globalSelectionValues = originalValues + mapOf(MODEL_KEY to "balanced",
            AUTOMATIC_KEY to true, FUSION_KEY to true)
        LocalVisionRuntime.initialize(app)
        assertFalse("Never resume a stopped engine", LocalVisionRuntime.paused.value)

        val prefix = "fusion59-production-${UUID.randomUUID()}-"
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
        var conversationJob: Job? = null
        var conversationJoined = false
        var admittedProfile = ""
        var admittedRevision = ""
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
            assertTrue(original.edit().putString(MODEL_KEY, "balanced")
                .putBoolean(AUTOMATIC_KEY, true).putBoolean(FUSION_KEY, true).commit())
            assertEquals(globalSelectionValues, original.all.toMap())
            assertEquals(true, LocalModelManager.automatic(app))
            assertEquals(true, LocalFusion.enabled(app))
            assertEquals("balanced", LocalModelManager.selectedProfile(app).id)
            assertTrue(prefs.edit().putString("local_ai_model_profile", "balanced")
                .putBoolean("local_ai_automatic_model", true).putBoolean("local_ai_fusion", true)
                .putBoolean(STOP_KEY, false).putBoolean("chat_history_saving", false)
                .putBoolean("user_memory_enabled", false).putBoolean("user_memory_auto", false)
                .putBoolean(WorkspaceStore.ENABLED_KEY, false).putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
                .putBoolean(AssistantHelpSettings.LOCAL_KEY, false).putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
                .putBoolean(BackgroundResponseSettings.KEY, false).putBoolean(LocalAnswerStreaming.KEY, true)
                .putBoolean(LocalReplyLimitPreferences.THINKING_KEY, false).commit())
            assertFalse(prefs.contains(LocalReplyLimitPreferences.LIMIT_KEY))
            assertEquals(LocalReplyPolicy(300, false), LocalReplyLimitPreferences.capture(isolated))
            assertTrue(LocalModelManager.automatic(isolated))
            assertTrue(LocalFusion.enabled(isolated))
            assertNull(LocalFusion.preferredProfileId(isolated))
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
            assertTrue(resolved.profile.id in PROFILE_FILES)
            assertTrue(resolved.fusion)
            assertEquals(packs.getValue(resolved.profile), resolved.files)
            admittedProfile = resolved.profile.id
            admittedRevision = resolved.profile.revision
            val concrete = runBlocking {
                val assets = RustInferenceModelAssets.resolve(app, resolved.files.modelPath, resolved.files.projectorPath)
                LocalComputePolicy.resolve(RustInferenceWorkerModel(assets.profile, resolved.files.modelPath,
                    resolved.files.projectorPath, assets.originalAssets, savedBackend, LocalInferencePreferences.cache(app)),
                    LocalModelManager.automatic(app), LocalFusion.enabled(app))
            }
            assertEquals("The measured descriptor must resolve to CPU", RustInferenceWorkerBackend.CPU, concrete.backend)
            compose.runOnUiThread {
                // Match MainActivity before input; an unspecified test host can pan the whole chat under the IME.
                compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                assertEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                    compose.activity.window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
                chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                    ghost = false, initiallyNoLearning = false)
            }
            val current = requireNotNull(chat)
            val actualScope = LumoConversation::class.java.getDeclaredField("scope").apply { isAccessible = true }
                .get(current) as CoroutineScope
            conversationJob = requireNotNull(actualScope.coroutineContext[Job])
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
            timeline = nativeTimeline(journal.snapshot())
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
                        assertEatingInstruction(answer.text); finalEatingInstructionPassed = true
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
                runBlocking { withTimeout(12_000) {
                    conversationJob?.join()
                    assertTrue(conversationJob == null || conversationJob!!.isCompleted)
                    conversationJoined = true
                    // No load is called here. Join the existing worker owner before progressing through each retained pair.
                    profiles.forEach { profile ->
                        val files = packs.getValue(profile)
                        LocalVisionRuntime.withModelReleased(files.modelPath, files.projectorPath) { Unit }
                        assertEquals(0L, active.get())
                    }
                } }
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
                    // Refuse unrelated concurrent changes or a new Stop; restore only the three owned keys.
                    restoreOwnQaResumeBookkeeping(original, globalSelectionValues)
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
                    globalSelectionOwned = false
                }
                assertEquals("Every original QA preference remains exact", originalValues, original.all.toMap())
                originalPrefsPreserved = true
            }
            cleanup {
                profiles.forEach { profile ->
                    val files = packs.getValue(profile)
                    assertEquals(files, LocalModelManager.installedModel(app, profile.id))
                    assertEquals(installedBefore.getValue(profile.id), installedSnapshot(app, profile, files))
                }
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
                putString("ripple59FusionProductionConversation", JSONObject().put("schema", 1).put("syntheticOnly", true)
                    .put("bodyPassed", bodyPassed).put("question", question).put("homeChat", true).put("ghost", false)
                    .put("standardProfiles", JSONArray(profiles.map { it.id })).put("admittedProfile", admittedProfile).put("admittedRevision", admittedRevision)
                    .put("backend", "cpu").put("cache", "dense").put("automaticModel", true).put("fusion", true)
                    .put("thinking", false).put("localOnly", true).put("helpersEnabled", false)
                    .put("defaultVisibleCharacterLimit", 300).put("terminalMs", terminalMs).put("finalCharacters", finalCharacters)
                    .put("startBoundary", "Immediately before Compose composer Send click")
                    .put("finalEatingInstructionPassed", finalEatingInstructionPassed)
                    .apply { if (question == WAR_QUESTION) put("finalWarOf1812AnswerPassed", finalWarOf1812AnswerPassed) }
                    .put("finalRenderedAfterExplicitScroll", finalRenderedAfterExplicitScroll)
                    .put("terminalRenderDiagnostics", terminalRenderDiagnostics)
                    .put("finalViewportAction", "Explicit post-completion LazyColumn scroll; excluded from terminalMs; no automatic visibility claim")
                    .put("partialRenderedWhileNativeActive", partialRenderedWhileNativeActive)
                    .put("partialCharacters", partialCharacters).put("partialMs", partialMs).put("native", timeline)
                    .put("conversationJoined", conversationJoined).put("joinedRetirement", joined).put("originalQaPreferencesPreserved", originalPrefsPreserved)
                    .put("managedModelsRetained", managedModelsRetained).put("fixtureRemoved", fixtureRemoved)
                    .put("originalDisabledDiagnosticsRestored", diagnosticRestored).put("observationBudgetMs", BUDGET_MS)
                    .put("scope", "Matched QA59 QA4 real Automatic+Fusion home conversation and shared UI; actual selected models/counts; manual Fast is a separate case; no forced model or 485-token claim")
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

    private fun nativeTimeline(all: List<DiagnosticRow>): JSONObject {
        val starts = all.filter { it.event == DiagnosticEvent.INFERENCE_START }
        assertTrue("At least one real native generation must complete within the bounded journal", starts.size in 1..16)
        var previousEnd = -1L
        val generations = starts.map { start ->
            val sequence = start.sequence
            val rows = all.filter { it.inferenceSequence == sequence }
            fun one(event: DiagnosticEvent) = rows.single { it.event == event }
            val dispatch = one(DiagnosticEvent.INFERENCE_DISPATCH)
            val profileId = when (dispatch.model) {
                DiagnosticModel.FAST -> "balanced"
                DiagnosticModel.BALANCED -> "quality"
                DiagnosticModel.QUALITY -> "high_quality"
                else -> throw AssertionError("Only an installed standard Fusion profile may execute")
            }
            assertEquals(DiagnosticBackend.CPU, dispatch.requestedBackend)
            val load = one(DiagnosticEvent.INFERENCE_LOAD_END)
            assertEquals(DiagnosticLoadedBackend.CPU, load.loadedBackend)
            val generated = one(DiagnosticEvent.INFERENCE_GENERATE_START)
            val first = one(DiagnosticEvent.INFERENCE_FIRST_ANSWER_DELTA)
            val end = one(DiagnosticEvent.INFERENCE_END)
            assertEquals(DiagnosticOutcome.SUCCESS, end.outcome)
            assertTrue(requireNotNull(end.promptTokens) > 0 && requireNotNull(end.outputTokens) > 0)
            assertTrue(previousEnd <= dispatch.elapsedMs)
            assertTrue(load.elapsedMs <= generated.elapsedMs && generated.elapsedMs <= first.elapsedMs && first.elapsedMs <= end.elapsedMs)
            previousEnd = end.elapsedMs
            JSONObject().put("inferenceSequence", sequence).put("profile", profileId)
                .put("revision", PROFILE_REVISIONS.getValue(profileId)).put("diagnosticModel", dispatch.model.name)
                .put("dispatchMs", dispatch.durationMs).put("dispatchElapsedMs", dispatch.elapsedMs).put("loadMs", load.durationMs)
                .put("generateStartElapsedMs", generated.elapsedMs).put("firstAnswerElapsedMs", first.elapsedMs).put("endElapsedMs", end.elapsedMs)
                .put("postGenerateToFirstAnswerMs", first.elapsedMs - generated.elapsedMs).put("firstAnswerToEndMs", end.elapsedMs - first.elapsedMs)
                .put("firstAnswerSinceRequestMs", first.durationMs).put("endSinceRequestMs", end.durationMs)
                .put("promptTokens", end.promptTokens).put("outputTokens", end.outputTokens)
                .put("eventOrder", JSONArray(rows.map { it.event.name }))
        }
        return JSONObject().put("actualNativeGenerations", starts.size).put("generations", JSONArray(generations))
            .put("tokenCountForced", false).put("purePrefillOrDecodeMeasurement", false).put("sequentialNativeTimelines", true)
    }

    private fun installedSnapshot(app: Context, profile: LocalModelProfile, files: LocalModelFiles): List<String> {
        val root = app.noBackupFilesDir.canonicalFile
        val directory = File(root, "local-vision/${profile.directoryName}")
        assertEquals(directory.absolutePath, directory.canonicalPath)
        assertEquals(PROFILE_FILES.getValue(profile.id).keys + "installed.txt", directory.listFiles()!!.map { it.name }.toSet())
        val expected = profile.revision + "\n" + profile.files.joinToString("\n") { "${it.name}:${it.size}:${it.sha256}" }
        val result = profile.files.flatMap { pin ->
            val file = File(directory, pin.name)
            assertEquals(file.absolutePath, file.canonicalPath)
            assertTrue(file.isFile)
            assertEquals(pin.size, file.length())
            listOf(file.canonicalPath, file.length().toString(), file.lastModified().toString())
        }
        assertEquals(File(directory, profile.files.single { !it.name.startsWith("mmproj-") }.name).canonicalFile, File(files.modelPath).canonicalFile)
        assertEquals(File(directory, profile.files.single { it.name.startsWith("mmproj-") }.name).canonicalFile, File(files.projectorPath).canonicalFile)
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
        const val BUDGET_MS = 135_000L
        const val QUESTION = "How do you eat an apple?"
        const val WAR_QUESTION = "Tell me about the war of 1812."
        val WAR_US = Regex("""(?<![A-Za-z])(?:(?i:United States(?: of America)?)|U[.]?S[.]?(?:A[.]?)?)(?![A-Za-z])""")
        val WAR_BRITAIN = Regex("""\b(?:Britain|British)\b""", RegexOption.IGNORE_CASE)
        val WAR_INVENTED_THEATERS = Regex("""\b(?:battles|(?:military\s+)?campaigns)\s+(?:across|in)\s+North\s+America,\s*Europe,\s*and\s+(?:parts\s+of\s+)?Asia\b""", RegexOption.IGNORE_CASE)
        val WAR_INVENTED_DETAILS = Regex("""\b(?:October\s+10(?:,|\s)+\s*1812|USS\s+Pennsylvania|Battle\s+of\s+(?:the\s+)?Chesapeake\s+Bay)\b""", RegexOption.IGNORE_CASE)
        val WAR_REFUSAL = Regex("""\b(?:I\s+(?:cannot|can.t|am unable|do not know)|unable to (?:answer|provide)|let me (?:search|look)|I (?:need to|will) (?:search|look)|search results? (?:were|are) irrelevant)\b""", RegexOption.IGNORE_CASE)
        const val MODEL_KEY = "local_ai_model_profile"
        const val AUTOMATIC_KEY = "local_ai_automatic_model"
        const val FUSION_KEY = "local_ai_fusion"
        const val STOP_KEY = "local_ai_stopped"
        const val DEBUG_ENABLED = "debug_diagnostics_enabled"
        const val DEBUG_RECORDING = "debug_diagnostics_recording"
        val EATING_ACTION = Regex("\\b(wash|washed|washing|rinse|rinsing|bite|bites|biting|slice|slices|slicing|chew|chewing|cut|cuts|cutting|peel|peels|peeled|peeling)\\b", RegexOption.IGNORE_CASE)
        val PROFILE_REVISIONS = mapOf(
            "balanced" to "1abed04b6fe71314d8c446a1371c03d7c332266d",
            "quality" to "6ab461498e2023f6e3c1baea90a8f0fe38ab64d0",
            "high_quality" to "6f730e9a2c454e8af9adc29db58e638e01e5957f")
        val PROFILE_FILES = mapOf(
            "balanced" to mapOf(
                "LFM2.5-VL-450M-Q8_0.gguf" to (379_219_104L to "263aca93039e22140d55e046831c700c796affa8143d7638581c488a30c712bc"),
                "mmproj-LFM2.5-VL-450m-Q8_0.gguf" to (102_815_168L to "ebfc428baa37efad8bae93864f914b2634a09009f91ad59f974fe1a1565d8561")),
            "quality" to mapOf(
                "Qwen3.5-0.8B-Q4_K_M.gguf" to (532_517_120L to "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517"),
                "mmproj-F16.gguf" to (204_987_232L to "56e4c6cfe73b0c82e3e82bc518d7591997e61d81f723fc41a586f4fa69ea2453")),
            "high_quality" to mapOf(
                "LFM2.5-VL-3B-Q4_K_M.gguf" to (1_674_455_072L to "2436cf4bbac9a16e5dfc7799a140e583c2bc15958f4b24a391f8a8b10ecb8884"),
                "mmproj-LFM2.5-VL-3B-Q8_0.gguf" to (583_109_984L to "ecbbe7097f696dba67172738d79c9f01132cdb6c0b457606315e268df3d67e64")))
    }
}
