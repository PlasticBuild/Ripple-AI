package com.plasticbuild.ripple

import com.plasticbuild.ripple.BuildConfig
import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.app.UiAutomation
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.AlarmClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TestName
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** Actual production Home composer: native reply, Stop, message Edit and safe regeneration.
 * No completion backend is replaced. A standard ActivityMonitor fails closed
 * for any unexpected external request; root supplies already verified QA weights.
 * This isolated ComponentActivity does not establish MainActivity layout or a
 * general model accuracy. Root must opt in and disconnect networking.
 */
@RunWith(AndroidJUnit4::class)
class MessageEditInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val nonce = UUID.randomUUID().toString()
    private val prefix = "message-edit-$nonce-"
    private val method get() = testName.methodName
    private val preferenceNames = linkedSetOf<String>()
    private val outgoing = CopyOnWriteArrayList<Intent>()
    private val report = JSONObject().put("passed", false)
    private lateinit var owned: File
    private lateinit var isolated: Context
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var chat: LumoConversation? = null
    private var monitor: Instrumentation.ActivityMonitor? = null
    private var prepared = false
    private var bodyPassed = false
    private val profile get() = LocalModelCatalog.quality
    private var verifiedFiles: LocalModelFiles? = null
    private val usedField = LocalModelManager::class.java.getDeclaredField("usedModel").apply { isAccessible = true }
    private var previousUse: ResolvedLocalModel? = null
    private var usageReset = false
    private var requestsBefore = 0L
    private var pausedBefore = false
    private var stopBefore: Any? = null
    private var actionsBefore: Boolean? = null
    private val originalLeaseFiles = linkedMapOf<String, ByteArray?>()
    private val originalMemory = linkedMapOf<String, Pair<Long, String>?>()

    @Before fun isolateProductionMessageEditWithoutPersonalHistory() {
        assumeTrue("Explicit offline synthetic-device native-plan opt-in required",
            InstrumentationRegistry.getArguments().getString("messageEdit") == "synthetic")
        assertTrue("Synthetic instrumentation requires the debug build", BuildConfig.DEBUG)
        assertEquals("Never run this opt-in on a personal phone", "1", shell("getprop ro.kernel.qemu").trim())
        assertOffline()
        val keyguard = requireNotNull(app.getSystemService(KeyguardManager::class.java))
        assertFalse("Unlock the owned AVD before this foreground-only check", keyguard.isDeviceLocked || keyguard.isKeyguardLocked)
        assertEquals("Use the already selected Default workspace; this fixture never resets global ownership",
            WorkspaceId.DEFAULT, WorkspaceStore.state.value.active)
        assertEquals("Do not overlap an active inference", 0L, runtimeCounter("activeRequest"))
        assertTrue(ModelDownloadWork.activeKinds().isEmpty())
        assertFalse("Do not replace another external activity lease", ExternalActivityGuard.trackingVisibility)
        for (name in listOf("external-activity-leases.json", "external-activity-leases.json.bak")) {
            val file = transientLeaseFile(name)
            val bytes = file.takeIf(File::exists)?.let {
                assertTrue(it.isFile); assertTrue(it.length() <= 16_384); it.readBytes()
            }
            if (bytes != null) assertEquals("Do not restore an active durable external lease over empty memory",
                0, JSONObject(bytes.toString(Charsets.UTF_8)).getJSONArray("leases").length())
            originalLeaseFiles[name] = bytes
        }
        assertFalse("No incomplete lease write may overlap QA", transientLeaseFile("external-activity-leases.json.new").exists())
        assertFalse(LumoSupport.homeLoading)
        assertFalse(LumoSupport.workspaceChanging)
        requestsBefore = runtimeCounter("requestIds")
        pausedBefore = LocalVisionRuntime.paused.value
        stopBefore = app.getSharedPreferences("circle_custom", 0).all["local_ai_stopped"]
        actionsBefore = app.getSharedPreferences("circle_custom", 0).all[AssistantPreferences.ACTIONS_KEY]?.let {
            assertTrue("Preserve the typed phone-actions choice", it is Boolean)
            it as Boolean
        }
        owned = File(app.cacheDir, prefix)
        assertFalse(owned.exists()); assertTrue(owned.mkdirs()); prepared = true
        val files = File(owned, "files").apply { assertTrue(mkdirs()) }
        val cache = File(owned, "cache").apply { assertTrue(mkdirs()) }
        isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
            override fun getCacheDir(): File = cache
            override fun getNoBackupFilesDir(): File = app.noBackupFilesDir // Existing verified QA weights; content/history policies are OFF.
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return app.getSharedPreferences(prefix + name, mode)
            }
        }
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(WorkspaceStore.ENABLED_KEY, false)
            .putBoolean("chat_history_saving", false).putBoolean("provider_history_enabled_local", false)
            .putBoolean("user_memory_enabled", false).putBoolean("snapshot_history_enabled", false)
            .putBoolean("chat_background_responses", false)
            .putBoolean("local_ai_fusion", false).putString("home_chat_provider", "local")
            .putString("local_ai_model_profile", profile.id)
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean(AssistantHelpSettings.LOCAL_KEY, false)
            .putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
            .putBoolean(AssistantPreferences.ACTIONS_KEY, false)
            .putBoolean(MultiRequestPlanPreferences.KEY, false).commit())
        for (name in listOf("user-memory.json", "user-memory.json.bak", "user-memory.json.new"))
            originalMemory[name] = sharedMemoryFingerprint(name)
        assertFalse("An owned nonce must not replace an existing saved chat", File(WorkspaceStore.chatRoot(isolated), nonce).exists())
        verifyExistingWeightsAndResetUse()
        onMain { ExternalActivityGuard.initialize(app) }
        assertFalse(ExternalActivityGuard.trackingVisibility)
        monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action !in setOf(AlarmClock.ACTION_SET_TIMER, AlarmClock.ACTION_SET_ALARM) &&
                    intent.component?.packageName in setOf(app.packageName, instrumentation.context.packageName)) return null
                // Fail closed for any unexpected external launch as well. No
                // Clock row, browser, dialer or other external action is created.
                outgoing += Intent(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }.also(instrumentation::addMonitor)
        report.put("selector", method).put("runNonce", nonce)
            .put("startedAtMillis", System.currentTimeMillis())
            .put("syntheticOnly", true).put("realComposerSend", true)
            .put("requestPath", "production Home composer Send in isolated ComponentActivity")
            .put("actualMainActivityLayoutClaimed", false).put("fakeCompletion", false)
            .put("intentTransportIntercepted", true).put("clockEntriesCreatedByQa", 0)
            .put("actualClockCreationClaimed", false).put("personalHistoryIsolated", true)
            .put("historySavingEnabled", false).put("providerHistoryEnabled", false)
            .put("localOnly", true).put("fusion", false).put("phoneActionsEnabled", false)
            .put("requiresExistingPinnedWeights", true).put("nativeAdmissionBudgetMillis", 180_000)
            .put("realNativeGenerationRequired", true).put("sharedNoBackupContainsExistingQaModels", true)
            .put("generationRequestsBefore", requestsBefore)
    }

    @Test fun actualNativeReplyStopsThenEditedMessageRegeneratesWithoutLateTextOrLosingPreviousVersion() {
        val prefixQuestion = "What time zone is my phone using?"
        val originalQuestion = "Write a detailed fictional travel journal in at least twenty numbered paragraphs. Use full paragraphs and continue until all twenty are complete."
        val editedQuestion = "What is today's date?"
        val editedNativeQuestion = "Reply with only the word Pebble."
        try {
            launchHomeComposer()
            sendUi(prefixQuestion)
            awaitReady(10_000)
            val prefixMessages = onMain {
                requireNotNull(chat).messages.toList().also {
                    assertEquals(2, it.size)
                    assertEquals(prefixQuestion, it[0].text)
                    assertEquals(listOf(LocalDeviceTime.TOOL), it[1].tools)
                    assertEquals(RequestPhase.COMPLETED, requireNotNull(it[0].request).phase)
                }
            }
            assertEquals(requestsBefore, runtimeCounter("requestIds"))
            sendUi(originalQuestion)
            val began = SystemClock.elapsedRealtime()
            var nativeObserved = false
            var progressObserved = false
            var thinkingUiObserved = false
            var nativeRequestId = 0L
            while (SystemClock.elapsedRealtime() - began < 180_000) {
                val observation = onMain {
                    val conversation = requireNotNull(chat)
                    assertNull(conversation.error)
                    assertFalse(conversation.onlineConsentPending != null)
                    assertFalse(conversation.mediaConsentPending)
                    conversation.busy to conversation.progressMessage
                }
                val active = runtimeCounter("activeRequest")
                if (observation.first && active != 0L) {
                    nativeObserved = true; nativeRequestId = active
                    progressObserved = progressObserved || observation.second == "Thinking locally…"
                    val nodes = compose.onAllNodesWithText("Thinking locally…")
                    thinkingUiObserved = nodes.fetchSemanticsNodes().indices.any {
                        runCatching { nodes[it].assertIsDisplayed() }.isSuccess
                    }
                    if (progressObserved && thinkingUiObserved) break
                }
                assertTrue("The native reply must remain active until the actual Stop UI check", observation.first)
                SystemClock.sleep(50)
            }
            assertTrue("Require actual JNI execution before Stop", nativeObserved)
            assertTrue("Require actual local progress before Stop", progressObserved)
            assertTrue("Require painted Thinking locally UI before Stop", thinkingUiObserved)
            assertTrue("Native admission retains180second budget", SystemClock.elapsedRealtime() - began <= 180_000)
            val nativeAdmissionElapsed = SystemClock.elapsedRealtime() - began
            val nativeUse = requireNotNull(LocalModelManager.lastUsedModel.value)
            assertEquals(profile.id, nativeUse.profile.id); assertEquals(profile.revision, nativeUse.profile.revision)
            assertEquals(LocalModelTask.CHAT, nativeUse.task); assertFalse(nativeUse.fusion)
            assertEquals(verifiedFiles, nativeUse.files)
            capture("native-before-stop")
            compose.onNodeWithContentDescription("Stop response").performClick()
            val beforeEdit = onMain {
                val conversation = requireNotNull(chat)
                assertFalse(conversation.busy)
                assertEquals("", conversation.streaming)
                conversation.messages.toList().also {
                    assertEquals(prefixMessages, it.take(prefixMessages.size))
                    assertEquals(originalQuestion, it[prefixMessages.size].text)
                    assertEquals(RequestPhase.INTERRUPTED, requireNotNull(it[prefixMessages.size].request).phase)
                }
            }
            val original = beforeEdit[prefixMessages.size]
            val generationAfterStop = runtimeCounter("requestIds")
            assertEquals(requestsBefore + 1, generationAfterStop)
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-message-${original.id}"))
            compose.onNodeWithTag("chat-edit-${original.id}").performClick()
            compose.onNodeWithTag("chat-edit-mode").assertIsDisplayed()
            compose.onNode(hasSetTextAction()).assertTextContains(originalQuestion)
            val activeAtEdit = runtimeCounter("activeRequest")
            compose.onNode(hasSetTextAction()).performTextReplacement(editedQuestion)
            capture("edit-before-regenerate")
            val dateBefore = java.time.LocalDate.now()
            compose.onNodeWithTag("chat-edit-resend").performClick()
            awaitReady(10_000)
            val dateAfter = java.time.LocalDate.now()
            val edited = onMain {
                val conversation = requireNotNull(chat)
                assertNull(conversation.editingMessageId)
                assertEquals("", conversation.draft)
                assertFalse("Latest-edit replaces its own stopped suffix; previous versions are for older edits",
                    conversation.canRestorePreviousEditVersion)
                assertEquals(prefixMessages, conversation.messages.take(prefixMessages.size))
                assertEditedDateReply(conversation.messages.drop(prefixMessages.size), editedQuestion, dateBefore, dateAfter)
                conversation.messages.toList()
            }
            assertEquals("Edited date uses the real deterministic tool, not a second model request",
                generationAfterStop, runtimeCounter("requestIds"))
            assertNoExternalOrOnlineWork()
            assertMessageDisplayed(edited.last().id)
            capture("edited-date-answer")
            val drainBegan = SystemClock.elapsedRealtime()
            while (runtimeCounter("activeRequest") != 0L && SystemClock.elapsedRealtime() - drainBegan < 10_000)
                SystemClock.sleep(50)
            assertEquals("The cancelled native worker must finish within one10second drain budget", 0L, runtimeCounter("activeRequest"))
            compose.waitForIdle()
            assertEquals("No old worker or queued delta may append to the regenerated branch",
                edited, onMain { requireNotNull(chat).messages.toList() })
            assertEquals(generationAfterStop, runtimeCounter("requestIds"))

            // A positive edited native generation must exercise the regeneration provider path too.
            val editedUserId = edited[prefixMessages.size].id
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-message-$editedUserId"))
            compose.onNodeWithTag("chat-edit-$editedUserId").performClick()
            compose.onNodeWithTag("chat-edit-mode").assertIsDisplayed()
            compose.onNode(hasSetTextAction()).assertTextContains(editedQuestion)
            compose.onNode(hasSetTextAction()).performTextReplacement(editedNativeQuestion)
            val nativeEditBegan = SystemClock.elapsedRealtime()
            compose.onNodeWithTag("chat-edit-resend").performClick()
            var editedNativeObserved = false
            var editedProgressObserved = false
            var editedThinkingUiObserved = false
            var editedNativeRequestId = 0L
            while (SystemClock.elapsedRealtime() - nativeEditBegan < 180_000) {
                val observation = onMain {
                    val conversation = requireNotNull(chat)
                    assertNull(conversation.error)
                    assertEquals(prefixMessages, conversation.messages.take(prefixMessages.size))
                    assertEquals(editedNativeQuestion, conversation.messages.last { it.role == "user" }.text)
                    conversation.busy to conversation.progressMessage
                }
                val active = runtimeCounter("activeRequest")
                if (observation.first && active != 0L) {
                    editedNativeObserved = true; editedNativeRequestId = active
                    editedProgressObserved = editedProgressObserved || observation.second == "Thinking locally…"
                    val nodes = compose.onAllNodesWithText("Thinking locally…")
                    editedThinkingUiObserved = editedThinkingUiObserved || nodes.fetchSemanticsNodes().indices.any {
                        runCatching { nodes[it].assertIsDisplayed() }.isSuccess
                    }
                }
                if (!observation.first) break
                SystemClock.sleep(50)
            }
            val nativeEditedElapsed = SystemClock.elapsedRealtime() - nativeEditBegan
            assertTrue("Actual edited native reply keeps its180second deadline", nativeEditedElapsed <= 180_000)
            assertTrue("Edited reply must enter the real JNI engine", editedNativeObserved)
            assertTrue("Edited reply must show actual local progress", editedProgressObserved)
            assertTrue("Edited reply must paint Thinking locally", editedThinkingUiObserved)
            val regenerated = onMain {
                val conversation = requireNotNull(chat)
                assertFalse(conversation.busy); assertNull(conversation.error)
                assertNull(conversation.editingMessageId); assertEquals("", conversation.draft)
                assertEquals(prefixMessages, conversation.messages.take(prefixMessages.size))
                val suffix = conversation.messages.drop(prefixMessages.size)
                assertEquals(2, suffix.size)
                assertEquals("user", suffix[0].role); assertEquals(editedNativeQuestion, suffix[0].text)
                assertEquals(editedNativeQuestion, suffix[0].displayText)
                assertTrue("The durable marker keeps restore/Retry on regeneration semantics", suffix[0].responseRegeneration)
                assertEquals(RequestPhase.COMPLETED, requireNotNull(suffix[0].request).phase)
                assertEquals("assistant", suffix[1].role); assertTrue(suffix[1].tools.isEmpty())
                assertEquals("The actual native answer must follow the revised request", "pebble",
                    suffix[1].text.trim().trim('"', '\'', '.', '!', '?', '*', '`').lowercase(java.util.Locale.ROOT))
                assertTrue(conversation.messages.all { it.attachments.isEmpty() })
                conversation.messages.toList()
            }
            val generationAfterEditedNative = runtimeCounter("requestIds")
            assertEquals("One stopped generation and one actual edited generation", requestsBefore + 2, generationAfterEditedNative)
            assertNotEquals("The edited generation owns a fresh native request identity", nativeRequestId, editedNativeRequestId)
            assertEquals(0L, runtimeCounter("activeRequest"))
            val editedUse = requireNotNull(LocalModelManager.lastUsedModel.value)
            assertEquals(profile.id, editedUse.profile.id); assertEquals(profile.revision, editedUse.profile.revision)
            assertEquals(LocalModelTask.CHAT, editedUse.task); assertFalse(editedUse.fusion)
            assertEquals(verifiedFiles, editedUse.files)
            assertNoExternalOrOnlineWork()
            assertMessageDisplayed(regenerated.last().id)
            capture("edited-native-answer")
            // Editing an older own message must not silently discard later original turns.
            val olderId = prefixMessages.first().id
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-message-$olderId"))
            compose.onNodeWithTag("chat-edit-$olderId").performClick()
            assertTrue(onMain { requireNotNull(chat).editingOlderMessage })
            compose.onNode(hasSetTextAction()).performTextReplacement(editedQuestion)
            val olderDateBefore = java.time.LocalDate.now()
            compose.onNodeWithTag("chat-edit-resend").performClick()
            awaitReady(10_000)
            val olderDateAfter = java.time.LocalDate.now()
            onMain {
                val conversation = requireNotNull(chat)
                assertEditedDateReply(conversation.messages.toList(), editedQuestion, olderDateBefore, olderDateAfter)
                assertTrue(conversation.canRestorePreviousEditVersion)
            }
            assertEquals(generationAfterEditedNative, runtimeCounter("requestIds"))
            assertMessageDisplayed(onMain { requireNotNull(chat).messages.last().id })
            capture("older-edit-answer")
            compose.onNodeWithTag("chat-edit-restore-version").performClick()
            compose.waitForIdle()
            assertEquals("Later original user messages survive in the previous version",
                regenerated, onMain { requireNotNull(chat).messages.toList() })
            assertNoExternalOrOnlineWork()
            assertEquals(generationAfterEditedNative, runtimeCounter("requestIds"))
            assertMessageDisplayed(regenerated.last().id)
            capture("previous-version-restored")
            report.put("prefixQuestion", prefixQuestion).put("originalQuestion", originalQuestion)
                .put("editedQuestion", editedQuestion).put("originalUserMessageId", original.id)
                .put("editedNativeQuestion", editedNativeQuestion).put("editedNativeReply", regenerated.last().text)
                .put("nativeRequestId", nativeRequestId).put("activeRequestAtEdit", activeAtEdit)
                .put("editedNativeRequestId", editedNativeRequestId).put("editedNativeElapsedMillis", nativeEditedElapsed)
                .put("editedNativeInferenceObserved", true).put("editedThinkingProgressObserved", true).put("editedThinkingUiObserved", true)
                .put("nativeInferenceObserved", true).put("thinkingProgressObserved", true).put("thinkingUiObserved", true)
                .put("actualStopUiUsed", true).put("actualEditUiUsed", true).put("actualResendUiUsed", true)
                .put("nativeAdmissionElapsedMillis", nativeAdmissionElapsed)
                .put("stoppedVersionBeforeLatestEdit", messageRows(beforeEdit)).put("dateEditedVersion", messageRows(edited))
                .put("originalVersionBeforeOlderEdit", messageRows(regenerated))
                .put("prefixPreserved", true).put("editedBranchUsesOnlyPrefixAndRevisedTurn", true)
                .put("cancelledNativeWorkerDrained", true).put("noLateOriginalReply", true)
                .put("previousVersionRestoredExactly", true).put("olderEditPreservesLaterOriginalTurns", true)
                .put("generationRequestsAfter", runtimeCounter("requestIds"))
                .put("modelProfile", nativeUse.profile.id).put("modelRevision", nativeUse.profile.revision)
                .put("usedTask", nativeUse.task.name).put("usedFusion", nativeUse.fusion)
                .put("usedVerifiedFiles", nativeUse.files == verifiedFiles).put("freshModelUseRecorded", true)
                .put("firstEditedReplyUsedDeviceClock", true).put("dateEditDidNotGenerate", true)
                .put("subsequentEditedReplyUsedActualNative", true).put("actualEditedNativeReplyMatched", true)
                .put("nativeRequestIdsDistinct", nativeRequestId != editedNativeRequestId)
                .put("diskHistoryRestoreClaimed", false).put("previousVersionScope", "memory version with history saving OFF")
                .put("outgoingIntentCount", outgoing.size).put("onlineConsentRequested", false)
                .put("modelDownloadWorkStarted", false).put("noCompletionStub", true)
            bodyPassed = true
        } catch (failure: Throwable) {
            report.put("failure", "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(500)}")
            if (scenario != null) runCatching { capture("failure") }.exceptionOrNull()?.let {
                report.put("failureCaptureError", it.javaClass.simpleName)
            }
            throw failure
        }
    }

    private fun sendUi(text: String) {
        compose.onNode(hasSetTextAction()).performTextReplacement(text)
        compose.onNodeWithContentDescription("Send message").performClick()
    }
    private fun assertMessageDisplayed(id: String) {
        compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-message-$id"))
        compose.onNodeWithTag("chat-message-$id").assertIsDisplayed()
    }
    private fun awaitReady(budget: Long) {
        val began = SystemClock.elapsedRealtime()
        compose.waitUntil(budget) { onMain {
            val conversation = requireNotNull(chat)
            conversation.error != null || !conversation.busy
        } }
        assertTrue("One deterministic request retains its10second budget", SystemClock.elapsedRealtime() - began <= budget)
        onMain { assertNull(requireNotNull(chat).error); assertFalse(requireNotNull(chat).busy) }
        compose.waitForIdle()
    }
    private fun assertEditedDateReply(messages: List<LumoMessage>, question: String,
                                      before: java.time.LocalDate, after: java.time.LocalDate) {
        assertEquals(2, messages.size)
        assertEquals("user", messages[0].role); assertEquals(question, messages[0].text)
        assertEquals(question, messages[0].displayText); assertFalse(messages[0].selectedTextReference)
        assertNull(messages[0].taskPlan); assertNull(messages[0].taskPlanTaskId)
        assertEquals(RequestPhase.COMPLETED, requireNotNull(messages[0].request).phase)
        assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), messages[0].request!!.events.map { it.phase })
        assertTrue(messages[0].request!!.events.all { it.name == LocalDeviceTime.TOOL })
        assertEquals("assistant", messages[1].role); assertEquals(listOf(LocalDeviceTime.TOOL), messages[1].tools)
        assertTrue(messages[1].text.contains(before.toString()) || messages[1].text.contains(after.toString()))
        assertTrue(messages.all { it.attachments.isEmpty() })
    }
    private fun assertNoExternalOrOnlineWork() {
        assertEquals(0, outgoing.size); assertOffline(); assertFalse(ModelDownloadWork.hasWork())
        onMain {
            val conversation = requireNotNull(chat)
            assertNull(conversation.onlineConsentPending); assertFalse(conversation.mediaConsentPending)
            assertFalse(conversation.locationConsentPending); assertFalse(conversation.locationPermissionPending)
        }
    }
    private fun messageRows(messages: List<LumoMessage>) = JSONArray(messages.map { message ->
        JSONObject().put("id", message.id).put("role", message.role).put("text", message.text)
            .put("displayText", message.displayText ?: JSONObject.NULL).put("tools", JSONArray(message.tools))
            .put("requestPhase", message.request?.phase?.name ?: JSONObject.NULL)
    })

    @After fun closeOnlyOwnedMessageEditFixtureAndRecordEvidence() {
        if (!prepared) return
        val failures = mutableListOf<String>()
        fun cleanup(name: String, action: () -> Unit) {
            try { action() } catch (failure: Throwable) { failures += "$name: ${failure.javaClass.simpleName}" }
        }
        cleanup("stop only QA inference") {
            onMain { chat?.stop() }
            LocalVisionRuntime.stop(app)
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (runtimeCounter("activeRequest") != 0L && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
            assertEquals(0L, runtimeCounter("activeRequest"))
            report.put("runtimeStoppedAfterQa", true)
        }
        cleanup("no background transfer or network") {
            assertOffline(); assertFalse(ModelDownloadWork.hasWork())
            report.put("noActiveDownloads", true).put("offlineVerified", true)
        }
        cleanup("close isolated host") { scenario?.close() }
        cleanup("close isolated conversation") { onMain { chat?.close() } }
        cleanup("remove only QA activity monitor") { monitor?.let(instrumentation::removeMonitor) }
        cleanup("real phone-actions choice remains unchanged") {
            assertEquals(actionsBefore, app.getSharedPreferences("circle_custom", 0).all[AssistantPreferences.ACTIONS_KEY])
            report.put("realPhoneActionsPreferenceUnchanged", true)
        }
        cleanup("foreground lease is cleared") {
            assertFalse(ExternalActivityGuard.trackingVisibility)
            report.put("foregroundLeaseCleared", true)
        }
        cleanup("restore only transient lease file bytes and presence") {
            // Public Activity finishing cleared only this fixture's host lease.
            // Refuse any concurrent/unidentified lease instead of deleting it.
            assertFalse(ExternalActivityGuard.trackingVisibility)
            assertFalse(transientLeaseFile("external-activity-leases.json.new").exists())
            originalLeaseFiles.forEach { (name, before) ->
                val file = transientLeaseFile(name)
                if (file.exists()) {
                    assertTrue(file.isFile); assertTrue(file.length() <= 16_384)
                    assertEquals(0, JSONObject(file.readText()).getJSONArray("leases").length())
                }
                if (before == null) {
                    if (file.exists()) assertTrue(file.delete())
                    assertFalse(file.exists())
                } else {
                    file.writeBytes(before); assertArrayEquals(before, file.readBytes())
                }
            }
            assertFalse(ExternalActivityGuard.trackingVisibility)
            report.put("originalTransientLeaseBytesAndPresenceRestored", true)
                .put("otherExternalLeasesCleared", 0)
        }
        cleanup("restore only actual Stop key and model-use telemetry") {
            val real = app.getSharedPreferences("circle_custom", 0)
            val edit = real.edit()
            if (stopBefore == null) edit.remove("local_ai_stopped") else edit.putBoolean("local_ai_stopped", stopBefore as Boolean)
            assertTrue(edit.commit()); assertEquals(stopBefore, real.all["local_ai_stopped"])
            if (usageReset) {
                @Suppress("UNCHECKED_CAST") val used = usedField.get(LocalModelManager) as kotlinx.coroutines.flow.MutableStateFlow<ResolvedLocalModel?>
                used.value = previousUse
            }
            report.put("personalStopPreferenceRestored", true).put("modelUseTelemetryRestored", true)
                .put("priorRuntimePauseRestoredClaimed", false)
        }
        cleanup("shared personal memory and owned chat absence remain unchanged") {
            originalMemory.forEach { (name, before) -> assertEquals(before, sharedMemoryFingerprint(name)) }
            assertFalse(File(WorkspaceStore.chatRoot(isolated), nonce).exists())
            report.put("sharedMemoryFilesUnchanged", true).put("ownedHistoryFolderNotCreated", true)
        }
        cleanup("remove only isolated preferences") {
            synchronized(preferenceNames) { preferenceNames.forEach { name ->
                assertTrue(name.none { it == '/' || it == '\\' })
                app.deleteSharedPreferences(prefix + name)
                val file = File(app.applicationInfo.dataDir, "shared_prefs/$prefix$name.xml")
                assertFalse(file.exists()); assertFalse(File(file.path + ".bak").exists())
            } }
            report.put("isolatedPreferencesRemoved", true)
        }
        cleanup("remove only owned temporary files") {
            assertEquals(app.cacheDir.canonicalFile, owned.parentFile?.canonicalFile)
            assertEquals(prefix, owned.name); assertEquals(File(app.cacheDir.canonicalFile, prefix), owned.canonicalFile)
            assertTrue(owned.deleteRecursively()); assertFalse(owned.exists())
            report.put("ownedTemporaryFilesRemoved", true)
        }
        report.put("cleanupFailures", JSONArray(failures)).put("assertionsPassed", bodyPassed)
            .put("passed", bodyPassed && failures.isEmpty()).put("finishedAtMillis", System.currentTimeMillis())
        val destination = File(app.getExternalFilesDir(null), "ripple128-message-edit-$method-$nonce.json")
        assertTrue(destination.createNewFile()); destination.writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "MESSAGE_EDIT $report\n") })
        assertTrue("All scoped native-plan cleanup must complete: $failures", failures.isEmpty())
    }

    private fun launchHomeComposer(history: List<LumoMessage>? = null) {
        val application = app.applicationContext as Application
        var configured: ComponentActivity? = null
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity !is ComponentActivity || activity.intent.getStringExtra("clock-action-fixture") != nonce) return
                assertFalse(activity.window.decorView.isAttachedToWindow)
                activity.enableEdgeToEdge()
                val mode = activity.window.attributes.softInputMode
                activity.window.setSoftInputMode((mode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
                assertFalse(activity.window.decorView.isAttachedToWindow); configured = activity
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        application.registerActivityLifecycleCallbacks(callbacks)
        try {
            val launched = ActivityScenario.launch<ComponentActivity>(Intent(app, ComponentActivity::class.java)
                .putExtra("clock-action-fixture", nonce).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            scenario = launched
            launched.onActivity { host ->
                assertSame(configured, host)
                val conversation = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL, historyId = nonce)
                if (history != null) conversation.restore(history, "")
                chat = conversation
                val uiContext = object : ContextWrapper(host) {
                    override fun getApplicationContext(): Context = isolated
                    override fun getFilesDir(): File = isolated.filesDir
                    override fun getCacheDir(): File = isolated.cacheDir
                    override fun getNoBackupFilesDir(): File = isolated.noBackupFilesDir
                    override fun getSharedPreferences(name: String, mode: Int) = isolated.getSharedPreferences(name, mode)
                }
                host.setContent {
                    CompositionLocalProvider(LocalContext provides uiContext, LocalActivityResultRegistryOwner provides host,
                        LocalInterfaceAnimations provides false) {
                        MaterialTheme { Surface(Modifier.fillMaxSize()) {
                            LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null,
                                home = true, conversationOverride = conversation)
                        } }
                    }
                }
            }
            compose.waitForIdle(); report.put("windowConfiguredBeforeAttach", true)
                .put("activityResolutionUsesActualHost", true)
        } finally { application.unregisterActivityLifecycleCallbacks(callbacks) }
    }

    private fun verifyExistingWeightsAndResetUse() {
        assertTrue(stopBefore == null || stopBefore is Boolean)
        LocalVisionRuntime.initialize(app)
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(120_000) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val files = requireNotNull(LocalModelManager.installedModel(isolated, profile.id)) {
                        "Root must prepare the existing pinned Qwen0.8 pair; this test never downloads models."
                    }
                    verifiedFiles = files
                    val rows = JSONArray()
                    listOf(File(files.modelPath), File(files.projectorPath)).zip(profile.files).forEach { (file, pin) ->
                        val actual = sha256(file)
                        rows.put(JSONObject().put("name", file.name).put("expectedBytes", pin.size).put("actualBytes", file.length())
                            .put("expectedSha256", pin.sha256).put("actualSha256", actual))
                        report.put("verifiedFiles", rows)
                        assertEquals(pin.name, file.name); assertEquals(pin.size, file.length()); assertEquals(pin.sha256, actual)
                    }
                }
            }
        }
        @Suppress("UNCHECKED_CAST") val used = usedField.get(LocalModelManager) as kotlinx.coroutines.flow.MutableStateFlow<ResolvedLocalModel?>
        previousUse = used.value; used.value = null; usageReset = true
    }

    private fun sharedMemoryFingerprint(name: String): Pair<Long, String>? {
        assertTrue(name in setOf("user-memory.json", "user-memory.json.bak", "user-memory.json.new"))
        val file = File(app.noBackupFilesDir, name)
        assertEquals(app.noBackupFilesDir.canonicalFile, file.canonicalFile.parentFile)
        if (!file.exists()) return null
        assertTrue(file.isFile); assertEquals(File(app.noBackupFilesDir.canonicalFile, name), file.canonicalFile)
        assertTrue("Only bounded memory metadata is read", file.length() <= 768 * 1024)
        return file.length() to sha256(file)
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(1024 * 1024)
            while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun runtimeCounter(name: String): Long =
        (LocalVisionRuntime::class.java.getDeclaredField(name).apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong).get()
    private fun transientLeaseFile(name: String): File {
        assertTrue(name in setOf("external-activity-leases.json", "external-activity-leases.json.bak", "external-activity-leases.json.new"))
        return File(app.noBackupFilesDir, name).also {
            assertEquals(app.noBackupFilesDir.canonicalFile, it.canonicalFile.parentFile)
            assertEquals(name, it.canonicalFile.name)
        }
    }
    private fun assertOffline() {
        val connectivity = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val capabilities = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
        assertFalse("Disconnect networking before this supplemental fixture",
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
    }
    private fun capture(phase: String) {
        val bitmap = requireNotNull(automation.takeScreenshot())
        try {
            val file = File(app.getExternalFilesDir(null), "ripple128-message-edit-$method-$nonce-$phase.png")
            assertTrue(file.createNewFile())
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val rows = report.optJSONArray("screenshots") ?: JSONArray().also { report.put("screenshots", it) }
            rows.put(JSONObject().put("file", file.name).put("phase", phase)
                .put("bytes", file.length()).put("capturedAtMillis", System.currentTimeMillis()))
        } finally { bitmap.recycle() }
    }
    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
        .use { it.bufferedReader().readText() }
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }
}
