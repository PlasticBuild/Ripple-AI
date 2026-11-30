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

/** Production Home composer and Clock intent boundary, with no external Clock mutation.
 * A standard ActivityMonitor intercepts the real outgoing request; it does not
 * replace parsing, local conversation execution, the foreground guard or receipt.
 * This isolated ComponentActivity does not establish MainActivity layout or a
 * created/running Clock alarm or timer. Root must opt in and disconnect networking.
 */
@RunWith(AndroidJUnit4::class)
class ClockTaskPlanInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val nonce = UUID.randomUUID().toString()
    private val prefix = "clock-task-plan-$nonce-"
    private val method get() = testName.methodName
    private val preferenceNames = linkedSetOf<String>()
    private val outgoing = CopyOnWriteArrayList<Intent>()
    private val outgoingAt = CopyOnWriteArrayList<Long>()
    private val report = JSONObject().put("passed", false)
    private lateinit var owned: File
    private lateinit var isolated: Context
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var chat: LumoConversation? = null
    private var monitor: Instrumentation.ActivityMonitor? = null
    private var prepared = false
    private var bodyPassed = false
    private var requestsBefore = 0L
    private var pausedBefore = false
    private var stopBefore: Any? = null
    private var actionsBefore: Boolean? = null
    private val originalLeaseFiles = linkedMapOf<String, ByteArray?>()

    @Before fun isolateProductionClockUiWithoutClockEntriesOrPersonalHistory() {
        assumeTrue("Explicit offline synthetic-device Clock-action opt-in required",
            InstrumentationRegistry.getArguments().getString("clockTaskPlan") == "synthetic")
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
        val content = File(owned, "no-backup").apply { assertTrue(mkdirs()) }
        isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
            override fun getCacheDir(): File = cache
            override fun getNoBackupFilesDir(): File = content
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
            .putString("local_ai_model_profile", LocalModelCatalog.smallestProfile.id)
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean(AssistantHelpSettings.LOCAL_KEY, false)
            .putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
            .putBoolean(AssistantPreferences.ACTIONS_KEY, true)
            .putBoolean(MultiRequestPlanPreferences.KEY, true).commit())
        assertFalse(LocalModelManager.hasUsableInstalledModel(isolated))
        onMain { ExternalActivityGuard.initialize(app) }
        assertFalse(ExternalActivityGuard.trackingVisibility)
        monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action !in setOf(AlarmClock.ACTION_SET_TIMER, AlarmClock.ACTION_SET_ALARM) &&
                    intent.component?.packageName in setOf(app.packageName, instrumentation.context.packageName)) return null
                // Fail closed for any unexpected external launch as well. No
                // Clock row, browser, dialer or other external action is created.
                outgoing += Intent(intent)
                outgoingAt += System.currentTimeMillis()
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
            .put("localOnly", true).put("fusion", false).put("phoneActionsEnabled", true)
            .put("generationRequestsBefore", requestsBefore)
    }

    @Test fun ambiguousAlarmPlanResolvesNaturalReplyYieldsUntilContinueAndNeverReplays() {
        val exact = "1. set an alarm for 7 named Ripple QA Plan\n2. start a 10 minute timer named Ripple QA Plan"
        try {
            launchHomeComposer()
            sendThroughComposer(exact)
            awaitPlan(10_000) { it.tasks[0].status == LocalTaskStatus.NEEDS_ANSWER }
            val initial = snapshotPlan("awaiting-time")
            assertEquals(listOf(LocalTaskKind.CLOCK_ALARM, LocalTaskKind.CLOCK_TIMER), initial.tasks.map { it.kind })
            assertEquals(listOf(LocalTaskStatus.NEEDS_ANSWER, LocalTaskStatus.PENDING), initial.tasks.map { it.status })
            assertEquals(0, outgoing.size)
            revealPlan()
            compose.onNodeWithTag("multi-task-plan-status-0").performScrollTo().assertTextEquals("Needs an answer")
            capture("awaiting-time")

            // This is a natural ordinary Send, without selecting a task or calling its controller.
            sendThroughComposer("7am")
            awaitPlan(10_000) { it.tasks[0].status == LocalTaskStatus.SENT_TO_CLOCK }
            val yielded = snapshotPlan("yielded-after-alarm")
            compose.waitForIdle()
            assertEquals(1, outgoing.size)
            assertEquals(listOf(LocalTaskStatus.SENT_TO_CLOCK, LocalTaskStatus.PENDING), yielded.tasks.map { it.status })
            assertNotNull(yielded.awaitingForegroundAfter)
            assertEquals(androidx.lifecycle.Lifecycle.State.RESUMED, requireNotNull(scenario).state)
            assertClockIntent(outgoing.single(), AlarmClock.ACTION_SET_ALARM)
            revealPlan()
            compose.onNodeWithTag("multi-task-plan-status-0").performScrollTo().assertTextEquals("Sent to Clock — check there")
            compose.onNodeWithTag("multi-task-plan-status-1").performScrollTo().assertTextEquals("Pending")
            compose.onNodeWithTag("multi-task-plan-continue").performScrollTo().assertIsDisplayed()
            capture("yielded-after-alarm")

            val continueAt = SystemClock.elapsedRealtime()
            compose.onNodeWithTag("multi-task-plan-continue").performClick()
            awaitPlan(10_000) { it.tasks.all { task -> task.status == LocalTaskStatus.SENT_TO_CLOCK } }
            assertTrue("Explicit Continue keeps one10second action budget", SystemClock.elapsedRealtime() - continueAt <= 10_000)
            assertEquals(2, outgoing.size)
            assertClockIntent(outgoing[0], AlarmClock.ACTION_SET_ALARM)
            assertClockIntent(outgoing[1], AlarmClock.ACTION_SET_TIMER)
            val completed = snapshotPlan("both-handoffs")
            val history = onMain {
                val conversation = requireNotNull(chat)
                assertNull(conversation.error); assertFalse(conversation.busy)
                val container = conversation.messages.single { it.taskPlan?.id == completed.id }
                assertEquals(exact, container.text); assertEquals(exact, container.displayText)
                assertFalse(container.selectedTextReference)
                assertTrue(conversation.messages.all { it.attachments.isEmpty() })
                val requestRows = JSONArray()
                completed.tasks.forEachIndexed { index, task ->
                    val users = conversation.messages.filter { it.role == "user" && it.taskPlanTaskId == task.id }
                    assertEquals("Each action retains one exact associated original span", 1, users.size)
                    assertEquals(exact.lineSequence().elementAt(index).substring(3), users.single().text)
                    assertEquals(users.single().text, users.single().displayText)
                    val request = requireNotNull(users.single().request)
                    assertEquals(RequestPhase.COMPLETED, request.phase)
                    assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), request.events.map { it.phase })
                    assertTrue(request.events.all { it.name == HomeClockActions.TOOL })
                    val answers = conversation.messages.filter { it.role == "assistant" && it.taskPlanTaskId == task.id }
                    assertEquals("Each action has one actual associated receipt", 1, answers.size)
                    assertEquals(listOf(HomeClockActions.TOOL), answers.single().tools)
                    assertTrue(answers.single().text.startsWith("Opening Clock"))
                    requestRows.put(JSONObject().put("taskId", task.id).put("originalUserText", users.single().text)
                        .put("requestPhase", request.phase.name).put("toolNames", JSONArray(request.events.map { it.name }))
                        .put("toolPhases", JSONArray(request.events.map { it.phase.name }))
                        .put("receipt", answers.single().text).put("assistantTools", JSONArray(answers.single().tools)))
                }
                report.put("taskRequests", requestRows)
                conversation.historyMessages()
            }
            capture("both-handoffs")
            onMain { requireNotNull(chat).retry() }
            compose.waitForIdle()
            assertEquals(2, outgoing.size)
            assertEquals(completed, onMain { requireNotNull(chat).currentTaskPlan() })

            // Restore the actual captured message metadata into a new production conversation.
            // History is intentionally OFF; this proves restore admission, not a disk-history save.
            requireNotNull(scenario).close(); scenario = null
            onMain { requireNotNull(chat).close() }
            launchHomeComposer(history)
            compose.waitForIdle()
            val restored = snapshotPlan("restored-without-replay")
            assertEquals(completed.id, restored.id)
            assertEquals(listOf(LocalTaskStatus.SENT_TO_CLOCK, LocalTaskStatus.SENT_TO_CLOCK), restored.tasks.map { it.status })
            onMain { requireNotNull(chat).retry(); requireNotNull(chat).start() }
            compose.waitForIdle()
            assertEquals("Reopening, start and Retry cannot repeat a sent action", 2, outgoing.size)
            capture("restored-without-replay")
            verifyNoInferenceOrPersonalStopChange()
            report.put("exactPlanText", exact).put("naturalClarification", "7am")
                .put("initialNeedsAnswerBeforeAnyIntent", true).put("naturalReplyBoundToOriginalTask", true)
                .put("alarmYieldedUntilExplicitContinue", true).put("foregroundWasNotForced", true)
                .put("actualOutgoingActions", JSONArray(outgoing.map { it.action }))
                .put("intents", JSONArray(outgoing.mapIndexed { index, intent -> JSONObject()
                    .put("action", intent.action).put("skipUi", intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
                    .put("label", intent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
                    .put("hour", if (intent.hasExtra(AlarmClock.EXTRA_HOUR)) intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1) else JSONObject.NULL)
                    .put("minute", if (intent.hasExtra(AlarmClock.EXTRA_MINUTES)) intent.getIntExtra(AlarmClock.EXTRA_MINUTES, -1) else JSONObject.NULL)
                    .put("seconds", if (intent.hasExtra(AlarmClock.EXTRA_LENGTH)) intent.getIntExtra(AlarmClock.EXTRA_LENGTH, -1) else JSONObject.NULL)
                    .put("observedAtMillis", outgoingAt[index]) }))
                .put("outgoingIntentCount", outgoing.size).put("retryAndRestoreDidNotReplay", true)
                .put("restorationPath", "captured existing-message metadata through new LumoConversation.restore; history saving OFF")
                .put("diskHistoryRestoreClaimed", false)
            bodyPassed = true
        } catch (failure: Throwable) {
            report.put("failure", "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(500)}")
            if (scenario != null) runCatching { capture("failure") }.exceptionOrNull()?.let {
                report.put("failureCaptureError", it.javaClass.simpleName)
            }
            throw failure
        }
    }

    private fun revealPlan() {
        compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("multi-task-plan"))
    }

    private fun sendThroughComposer(text: String) {
        compose.onNode(hasSetTextAction()).performTextReplacement(text)
        compose.onNodeWithContentDescription("Send message").performClick()
    }

    private fun awaitPlan(budget: Long, ready: (LocalTaskPlan) -> Boolean) {
        val began = SystemClock.elapsedRealtime()
        compose.waitUntil(budget) { onMain {
            val conversation = requireNotNull(chat)
            conversation.error != null || conversation.currentTaskPlan()?.let(ready) == true
        } }
        assertTrue("One bounded plan transition budget", SystemClock.elapsedRealtime() - began <= budget)
        onMain { assertNull(requireNotNull(chat).error) }
    }

    private fun snapshotPlan(phase: String): LocalTaskPlan = onMain {
        val conversation = requireNotNull(chat)
        val plan = requireNotNull(conversation.currentTaskPlan())
        assertEquals(nonce, plan.chatId)
        assertEquals(WorkspaceStore.id(isolated).value, plan.workspaceId)
        assertEquals(2, plan.tasks.size)
        assertTrue(plan.valid())
        val lookup = conversation.messages.associate { it.id to it.text }
        val row = JSONObject().put("phase", phase).put("observedAtMillis", System.currentTimeMillis())
            .put("planId", plan.id).put("revision", plan.revision).put("paused", plan.paused)
            .put("awaitingForegroundAfter", plan.awaitingForegroundAfter ?: JSONObject.NULL)
            .put("outgoingIntents", outgoing.size)
        row.put("tasks", JSONArray(plan.tasks.map { task ->
            JSONObject().put("id", task.id).put("kind", task.kind.name).put("status", task.status.name)
                .put("originalText", task.original.text(lookup::get)).put("detail", task.detail ?: JSONObject.NULL)
                .put("originalSendMillis", task.original.sentAtEpochMillis).put("originalZone", task.original.zoneId)
                .put("clarificationText", task.clarification?.text(lookup::get) ?: JSONObject.NULL)
        }))
        val rows = report.optJSONArray("planObservations") ?: JSONArray().also { report.put("planObservations", it) }
        rows.put(row)
        plan
    }

    private fun assertClockIntent(intent: Intent, action: String) {
        assertEquals(action, intent.action)
        assertTrue(intent.hasExtra(AlarmClock.EXTRA_SKIP_UI)); assertFalse(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
        assertEquals("Ripple QA Plan", intent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertFalse(intent.hasExtra(AlarmClock.EXTRA_DAYS))
        if (action == AlarmClock.ACTION_SET_ALARM) {
            assertEquals(7, intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
            assertEquals(0, intent.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
            assertFalse(intent.hasExtra(AlarmClock.EXTRA_LENGTH))
        } else {
            assertEquals(600, intent.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
            assertFalse(intent.hasExtra(AlarmClock.EXTRA_HOUR)); assertFalse(intent.hasExtra(AlarmClock.EXTRA_MINUTES))
        }
    }

    @After fun closeOnlyOwnedClockFixtureAndRecordEvidence() {
        if (!prepared) return
        val failures = mutableListOf<String>()
        fun cleanup(name: String, action: () -> Unit) {
            try { action() } catch (failure: Throwable) { failures += "$name: ${failure.javaClass.simpleName}" }
        }
        cleanup("no inference or Stop change") { verifyNoInferenceOrPersonalStopChange() }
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
        val destination = File(app.getExternalFilesDir(null), "ripple128-clock-task-plan-$method-$nonce.json")
        assertTrue(destination.createNewFile()); destination.writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "CLOCK_TASK_PLAN $report\n") })
        assertTrue("All scoped Clock-action cleanup must complete: $failures", failures.isEmpty())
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

    private fun verifyNoInferenceOrPersonalStopChange() {
        assertOffline()
        assertEquals(requestsBefore, runtimeCounter("requestIds"))
        assertEquals(0L, runtimeCounter("activeRequest"))
        assertEquals(pausedBefore, LocalVisionRuntime.paused.value)
        assertEquals(stopBefore, app.getSharedPreferences("circle_custom", 0).all["local_ai_stopped"])
        assertEquals(actionsBefore, app.getSharedPreferences("circle_custom", 0).all[AssistantPreferences.ACTIONS_KEY])
        assertTrue(ModelDownloadWork.activeKinds().isEmpty())
        if (::isolated.isInitialized) assertFalse(LocalModelManager.hasUsableInstalledModel(isolated))
        report.put("generationRequestsAfter", runtimeCounter("requestIds"))
            .put("noModelInference", true).put("noActiveDownloads", true)
            .put("personalStopPreferenceUnchanged", true).put("runtimePauseUnchanged", true)
            .put("offlineVerified", true)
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
            val file = File(app.getExternalFilesDir(null), "ripple128-clock-task-plan-$method-$nonce-$phase.png")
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
