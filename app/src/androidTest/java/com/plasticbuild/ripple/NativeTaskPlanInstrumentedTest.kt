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

/** Production Home composer and two actual native generic task-plan generations.
 * No completion backend is replaced. A standard ActivityMonitor fails closed
 * for any unexpected external request; root supplies already verified QA weights.
 * This isolated ComponentActivity does not establish MainActivity layout or a
 * general model accuracy. Root must opt in and disconnect networking.
 */
@RunWith(AndroidJUnit4::class)
class NativeTaskPlanInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val nonce = UUID.randomUUID().toString()
    private val prefix = "native-task-plan-$nonce-"
    private val method get() = testName.methodName
    private val preferenceNames = linkedSetOf<String>()
    private val outgoing = CopyOnWriteArrayList<Intent>()
    private val report = JSONObject().put("passed", false)
    private lateinit var owned: File
    private lateinit var isolated: Context
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var diagnosticHost: ComponentActivity? = null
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

    @Before fun isolateProductionNativePlanWithoutPersonalHistory() {
        assumeTrue("Explicit offline synthetic-device native-plan opt-in required",
            InstrumentationRegistry.getArguments().getString("nativeTaskPlan") == "synthetic")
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
            .putBoolean("local_ai_fusion", false).putString("home_chat_provider", "local")
            .putString("local_ai_model_profile", profile.id)
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean(AssistantHelpSettings.LOCAL_KEY, false)
            .putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
            .putBoolean(AssistantPreferences.ACTIONS_KEY, false)
            .putBoolean(MultiRequestPlanPreferences.KEY, true).commit())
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
            .put("requiresExistingPinnedWeights", true).put("perTaskBudgetMillis", 180_000)
            .put("realNativeGenerationRequired", true).put("sharedNoBackupContainsExistingQaModels", true)
            .put("generationRequestsBefore", requestsBefore)
    }

    @Test fun actualLocalAiTaskPlanCarriesGeneratedCodenameIntoFollowingTaskWithoutOnlineOrReplay() {
        val spans = listOf(
            "Choose a one-word codename for a fictional boat using only letters A-Z. Reply with only the codename.",
            "Repeat the codename you chose for that boat. Reply with only the word.")
        val exact = "1. ${spans[0]}\n2. ${spans[1]}"
        val progressObserved = BooleanArray(2)
        val nativeObserved = BooleanArray(2)
        val thinkingUiObserved = BooleanArray(2)
        val thinkingUiProbes = JSONArray().put(JSONObject.NULL).put(JSONObject.NULL)
        val thinkingUiEvidence = JSONArray()
        report.put("thinkingUiObservationScope", "Live response rendered after explicit transcript scroll; automatic visibility is not claimed")
            .put("thinkingUiLastProbes", thinkingUiProbes).put("thinkingUiEvidence", thinkingUiEvidence)
        val requestCounts = LongArray(2) { -1 }
        val firstSeenAt = LongArray(2) { -1 }
        val completedAt = LongArray(2) { -1 }
        val resultIds = arrayOfNulls<String>(2)
        try {
            launchHomeComposer()
            val began = SystemClock.elapsedRealtime()
            compose.onNode(hasSetTextAction()).performTextReplacement(exact)
            compose.onNodeWithContentDescription("Send message").performClick()
            var plan: LocalTaskPlan? = null
            val overallDeadline = began + 360_000
            while (SystemClock.elapsedRealtime() < overallDeadline) {
                compose.mainClock.advanceTimeByFrame()
                val now = SystemClock.elapsedRealtime()
                val observation = onMain {
                    val conversation = requireNotNull(chat)
                    assertNull("The real generic task route failed", conversation.error)
                    assertFalse(conversation.mediaConsentPending); assertFalse(conversation.locationConsentPending)
                    val current = conversation.currentTaskPlan()
                    Triple(current, conversation.messages.toList(), conversation.progressMessage)
                }
                plan = observation.first ?: plan
                plan?.let { current ->
                    assertEquals(2, current.tasks.size)
                    assertEquals(listOf(LocalTaskKind.EXISTING_CHAT, LocalTaskKind.EXISTING_CHAT), current.tasks.map { it.kind })
                    current.tasks.forEachIndexed { index, task ->
                        val requests = runtimeCounter("requestIds")
                        if (task.status == LocalTaskStatus.RUNNING) {
                            if (firstSeenAt[index] < 0) firstSeenAt[index] = now
                            if (requestCounts[index] < 0) requestCounts[index] = requests
                            if (observation.third == "Thinking locally…") progressObserved[index] = true
                            if (runtimeCounter("activeRequest") != 0L) nativeObserved[index] = true
                            val nativeRequest = runtimeCounter("activeRequest")
                            if (!thinkingUiObserved[index] && observation.third == "Thinking locally…" && nativeRequest != 0L) {
                                val probeStarted = SystemClock.elapsedRealtime()
                                val probe = JSONObject().put("taskId", task.id).put("taskIndex", index)
                                    .put("statusBefore", task.status.name).put("progressBefore", observation.third)
                                    .put("nativeRequestBefore", nativeRequest).put("startedAtElapsedMillis", probeStarted)
                                thinkingUiProbes.put(index, probe)
                                val displayed = runCatching {
                                    // A lazy transcript may keep its user turn visible while the response is below it.
                                    compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-response"))
                                    val response = compose.onNodeWithTag("chat-response").fetchSemanticsNode()
                                    val matches = compose.onAllNodes(hasText("Thinking locally…") and hasAnyAncestor(hasTestTag("chat-response")))
                                    val nodes = matches.fetchSemanticsNodes()
                                    probe.put("matchingNodeCount", nodes.size)
                                    val match = nodes.indices.firstOrNull { match ->
                                        runCatching { matches[match].assertIsDisplayed() }.isSuccess
                                    }
                                    if (match != null) {
                                        val label = matches[match].fetchSemanticsNode().boundsInRoot
                                        val bounds = response.boundsInRoot
                                        probe.put("labelBoundsInRoot", JSONArray(listOf(label.left, label.top, label.right, label.bottom)))
                                            .put("responseBoundsInRoot", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
                                    }
                                    match != null
                                }.onFailure { probe.put("queryFailure", "${it.javaClass.simpleName}: ${it.message.orEmpty().take(240)}") }
                                    .getOrDefault(false)
                                fun sameLiveTask(): Boolean = onMain {
                                    val conversation = requireNotNull(chat)
                                    val latest = conversation.currentTaskPlan()?.tasks?.getOrNull(index)
                                    val active = runtimeCounter("activeRequest")
                                    probe.put("statusAfter", latest?.status?.name ?: JSONObject.NULL)
                                        .put("taskIdAfter", latest?.id ?: JSONObject.NULL)
                                        .put("progressAfter", conversation.progressMessage ?: JSONObject.NULL)
                                        .put("nativeRequestAfter", active)
                                        .put("finishedAtElapsedMillis", SystemClock.elapsedRealtime())
                                    latest != null && latest.id == task.id && latest.status == LocalTaskStatus.RUNNING &&
                                        conversation.progressMessage == "Thinking locally…" && active == nativeRequest
                                }
                                val stillLive = sameLiveTask()
                                probe.put("displayedAfterScroll", displayed).put("sameTaskAndNativeRequestAfterQuery", stillLive)
                                    .put("queryElapsedMillis", SystemClock.elapsedRealtime() - probeStarted)
                                if (displayed && stillLive && capture("task-${index + 1}-thinking", ::sameLiveTask)) {
                                    thinkingUiObserved[index] = true
                                    val frame = report.getJSONArray("screenshots").let { it.getJSONObject(it.length() - 1) }
                                    thinkingUiEvidence.put(JSONObject(probe.toString()).put("file", frame.getString("file"))
                                        .put("capturedAtMillis", frame.getLong("capturedAtMillis"))
                                        .put("nativeRequestId", nativeRequest).put("postScrollRenderingOnly", true))
                                }
                            }
                        }
                        if (task.status == LocalTaskStatus.ANSWERED && completedAt[index] < 0) {
                            completedAt[index] = now
                            val answer = observation.second.single { it.role == "assistant" && it.taskPlanTaskId == task.id }
                            resultIds[index] = answer.id
                        }
                        assertTrue("A generic task must not quietly fail, pause, clarify or become a tool",
                            task.status in setOf(LocalTaskStatus.PENDING, LocalTaskStatus.RUNNING, LocalTaskStatus.ANSWERED))
                    }
                    val firstLimit = completedAt[0].takeIf { it >= 0 } ?: now
                    assertTrue("First real model task retains180second budget", firstLimit - began <= 180_000)
                    if (completedAt[0] >= 0) {
                        val secondLimit = completedAt[1].takeIf { it >= 0 } ?: now
                        assertTrue("Second real model task retains180second budget", secondLimit - completedAt[0] <= 180_000)
                    }
                }
                if (plan?.tasks?.all { it.status == LocalTaskStatus.ANSWERED } == true) break
                SystemClock.sleep(50)
            }
            val finalPlan = requireNotNull(plan)
            assertEquals(listOf(LocalTaskStatus.ANSWERED, LocalTaskStatus.ANSWERED), finalPlan.tasks.map { it.status })
            assertEquals(0, outgoing.size)
            val observations = onMain {
                val conversation = requireNotNull(chat)
                assertNull(conversation.error); assertFalse(conversation.busy)
                val container = conversation.messages.single { it.taskPlan?.id == finalPlan.id }
                assertEquals(exact, container.text); assertEquals(exact, container.displayText)
                assertFalse(container.selectedTextReference)
                val rows = finalPlan.tasks.mapIndexed { index, task ->
                    val user = conversation.messages.single { it.role == "user" && it.taskPlanTaskId == task.id }
                    val answer = conversation.messages.single { it.role == "assistant" && it.taskPlanTaskId == task.id }
                    assertEquals(spans[index], user.text); assertEquals(spans[index], user.displayText)
                    assertEquals(RequestPhase.COMPLETED, requireNotNull(user.request).phase)
                    assertFalse(user.selectedTextReference); assertTrue(answer.tools.isEmpty())
                    assertEquals(resultIds[index], answer.id)
                    user to answer
                }
                assertTrue(conversation.messages.all { it.attachments.isEmpty() })
                rows
            }
            val rawReplies = observations.map { it.second.text }
            report.put("exactPlanText", exact).put("spans", JSONArray(spans)).put("rawReplies", JSONArray(rawReplies))
                .put("thinkingProgressObserved", JSONArray(progressObserved.toList()))
                .put("thinkingUiObserved", JSONArray(thinkingUiObserved.toList()))
                .put("nativeInferenceObserved", JSONArray(nativeObserved.toList()))
                .put("firstSeenAtElapsedMillis", JSONArray(firstSeenAt.toList()))
                .put("completedAtElapsedMillis", JSONArray(completedAt.toList()))
                .put("requestCountsWhileRunning", JSONArray(requestCounts.toList()))
                .put("taskStatuses", JSONArray(finalPlan.tasks.map { it.status.name }))
                .put("taskIds", JSONArray(finalPlan.tasks.map { it.id }))
                .put("resultMessageIds", JSONArray(resultIds.toList()))
            assertTrue("Actual local progress is required separately for each task", progressObserved.all { it })
            assertTrue("Actual native JNI execution is required separately for each task", nativeObserved.all { it })
            assertTrue("Actual Thinking locally UI is required separately for each task", thinkingUiObserved.all { it })
            val first = oneWord(rawReplies[0])
            val second = oneWord(rawReplies[1])
            assertNotNull("Task1 must generate one codename, with no canned expected answer", first)
            assertNotNull("Task2 must return one word", second)
            assertEquals("Task2 must recall the actual generated codename", first, second)
            assertTrue(runtimeCounter("requestIds") >= requestsBefore + 2)
            assertEquals(0L, runtimeCounter("activeRequest"))
            val used = requireNotNull(LocalModelManager.lastUsedModel.value)
            assertEquals(profile.id, used.profile.id); assertEquals(profile.revision, used.profile.revision)
            assertEquals(LocalModelTask.CHAT, used.task); assertFalse(used.fusion)
            assertEquals(verifiedFiles, used.files)
            assertTrue(LocalModelManager.lastUsedModel.value != null)
            assertOffline(); report.put("offlineVerified", true); assertFalse(ModelDownloadWork.hasWork())
            assertTrue(ChatRoutingSettings.localOnly(isolated)); assertFalse(LocalFusion.enabled(isolated))
            assertFalse(AssistantHelpSettings.localEnabled(isolated)); assertFalse(AssistantHelpSettings.onlineEnabled(isolated))
            observations.forEachIndexed { index, (_, answer) ->
                compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-message-${answer.id}"))
                compose.onNodeWithTag("chat-message-${answer.id}").assertIsDisplayed()
                capture("task-${index + 1}-answer")
            }
            val messages = onMain { requireNotNull(chat).messages.toList() }
            val generationDone = runtimeCounter("requestIds")
            onMain { requireNotNull(chat).retry() }
            compose.waitForIdle()
            assertEquals(generationDone, runtimeCounter("requestIds"))
            assertEquals(messages, onMain { requireNotNull(chat).messages.toList() })
            assertEquals(0, outgoing.size)
            report.put("planId", finalPlan.id).put("elapsedMillis", SystemClock.elapsedRealtime() - began)
                .put("generationElapsedMillis", completedAt[1] - began)
                .put("firstTaskElapsedMillis", completedAt[0] - began)
                .put("secondTaskElapsedMillis", completedAt[1] - completedAt[0])
                .put("generatedCodename", first).put("sameGeneratedCodenameRecalled", true)
                .put("generationRequestsAfter", generationDone).put("modelProfile", used.profile.id)
                .put("modelRevision", used.profile.revision).put("usedTask", used.task.name).put("usedFusion", used.fusion)
                .put("usedVerifiedFiles", used.files == verifiedFiles).put("freshModelUseRecorded", true)
                .put("taskResultAssociationExact", true).put("originalSpanOrderExact", true)
                .put("attachments", 0).put("outgoingIntentCount", outgoing.size)
                .put("onlineConsentRequested", false).put("modelDownloadWorkStarted", false)
                .put("retryDidNotReplay", true).put("noCompletionStub", true)
            bodyPassed = true
        } catch (failure: Throwable) {
            report.put("failure", "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(500)}")
            runCatching { recordFailureState() }.onFailure { diagnosticFailure ->
                runCatching { report.put("failureStateError", diagnosticFailure.javaClass.simpleName) }
            }
            if (scenario != null) runCatching { capture("failure") }.exceptionOrNull()?.let {
                report.put("failureCaptureError", it.javaClass.simpleName)
            }
            throw failure
        }
    }

    private fun recordFailureState() {
        val observed = JSONObject().put("capturedAtMillis", System.currentTimeMillis())
        report.put("failureState", observed)
        observed.put("composeClockTimeMillis", compose.mainClock.currentTime)
            .put("composeClockAutoAdvance", compose.mainClock.autoAdvance)
            .put("generationRequests", runtimeCounter("requestIds"))
            .put("activeRequest", runtimeCounter("activeRequest"))
        val host = diagnosticHost
        observed.put("hostAvailable", host != null)
        if (host == null) return
        val snapshot = java.util.concurrent.atomic.AtomicReference<JSONObject>()
        val problem = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val done = java.util.concurrent.CountDownLatch(1)
        host.runOnUiThread {
            try {
                val conversation = chat
                snapshot.set(JSONObject()
                    .put("taskStatuses", JSONArray(conversation?.currentTaskPlan()?.tasks?.map { it.status.name }.orEmpty()))
                    .put("busy", conversation?.busy ?: JSONObject.NULL)
                    .put("progress", conversation?.progressMessage ?: JSONObject.NULL)
                    .put("subtaskUserMessages", conversation?.messages?.count { it.role == "user" && it.taskPlanTaskId != null } ?: 0)
                    .put("hostLifecycle", host.lifecycle.currentState.name)
                    .put("hostFinishing", host.isFinishing).put("hostDestroyed", host.isDestroyed))
            } catch (failure: Throwable) { problem.set(failure) }
            finally { done.countDown() }
        }
        val completed = done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        observed.put("mainSnapshotCompleted", completed)
        snapshot.get()?.let { observed.put("main", it) }
        problem.get()?.let { observed.put("mainSnapshotError", it.javaClass.simpleName) }
    }

    private fun oneWord(text: String): String? {
        val value = text.trim().trim('"', '\'', '.', '!', '?', '*', '`').lowercase(java.util.Locale.ROOT)
        return value.takeIf { Regex("[a-z]{2,30}").matches(it) }
    }

    @After fun closeOnlyOwnedNativePlanFixtureAndRecordEvidence() {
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
        val destination = File(app.getExternalFilesDir(null), "ripple128-native-task-plan-$method-$nonce.json")
        assertTrue(destination.createNewFile()); destination.writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "NATIVE_TASK_PLAN $report\n") })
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
                diagnosticHost = host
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
    private fun capture(phase: String, accept: () -> Boolean = { true }): Boolean {
        val bitmap = requireNotNull(automation.takeScreenshot())
        try {
            // Drop an unbound transient frame without creating a file; the original wall deadline still applies.
            if (!accept()) return false
            val file = File(app.getExternalFilesDir(null), "ripple128-native-task-plan-$method-$nonce-$phase.png")
            assertTrue(file.createNewFile())
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val rows = report.optJSONArray("screenshots") ?: JSONArray().also { report.put("screenshots", it) }
            rows.put(JSONObject().put("file", file.name).put("phase", phase)
                .put("bytes", file.length()).put("capturedAtMillis", System.currentTimeMillis()))
            return true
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
