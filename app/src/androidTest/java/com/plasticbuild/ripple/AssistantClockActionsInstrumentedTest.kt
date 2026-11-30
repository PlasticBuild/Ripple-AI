package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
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
class AssistantClockActionsInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val nonce = UUID.randomUUID().toString()
    private val prefix = "assistant-clock-$nonce-"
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
    private var requestsBefore = 0L
    private var pausedBefore = false
    private var stopBefore: Any? = null
    private var actionsBefore: Boolean? = null
    private val originalLeaseFiles = linkedMapOf<String, ByteArray?>()

    @Before fun isolateProductionClockUiWithoutClockEntriesOrPersonalHistory() {
        assumeTrue("Explicit offline synthetic-device Clock-action opt-in required",
            InstrumentationRegistry.getArguments().getString("assistantClockActions") == "synthetic")
        assertOffline()
        assertFalse("Unlock the owned AVD before the foreground-only Clock-action check",
            requireNotNull(app.getSystemService(KeyguardManager::class.java)).isDeviceLocked)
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
            .putBoolean(AssistantPreferences.ACTIONS_KEY, true).commit())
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
            .put("localOnly", true).put("fusion", false).put("phoneActionsEnabled", true)
            .put("generationRequestsBefore", requestsBefore)
    }

    @Test fun exactPoliteTenMinuteTimerSendUsesProductionHomeRouteAndOneClockIntent() =
        assertClockSend("can you please set a 10 minute timer?", "timer", AlarmClock.ACTION_SET_TIMER,
            "Opening Clock to start a timer for 600 seconds. Check Clock to confirm.")

    @Test fun naturalMorningAlarmSendUsesProductionHomeRouteAndOneClockIntent() =
        assertClockSend("wake me up at seven thirty in the morning", "alarm", AlarmClock.ACTION_SET_ALARM,
            "Opening Clock: Alarm at 07:30. Check the details there.")

    private fun assertClockSend(exact: String, kind: String, expectedAction: String, expectedReceipt: String) {
        try {
            launchHomeComposer()
            val started = SystemClock.elapsedRealtime()
            compose.onNode(hasSetTextAction()).performTextReplacement(exact)
            compose.onNodeWithContentDescription("Send message").performClick()
            compose.waitUntil(10_000) { onMain {
                val conversation = requireNotNull(chat)
                conversation.error != null || !conversation.busy && conversation.messages.count { it.role == "assistant" } == 1
            } }
            val elapsed = SystemClock.elapsedRealtime() - started
            assertTrue("One explicit Send has one10second budget", elapsed <= 10_000)
            assertEquals("Exactly one real Clock intent, with no unrelated launch", 1, outgoing.size)
            val intent = outgoing.single()
            report.put("intent", JSONObject().put("action", intent.action)
                .put("kind", kind).put("lengthSeconds", if (intent.hasExtra(AlarmClock.EXTRA_LENGTH)) intent.getIntExtra(AlarmClock.EXTRA_LENGTH, -1) else JSONObject.NULL)
                .put("hour", if (intent.hasExtra(AlarmClock.EXTRA_HOUR)) intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1) else JSONObject.NULL)
                .put("minute", if (intent.hasExtra(AlarmClock.EXTRA_MINUTES)) intent.getIntExtra(AlarmClock.EXTRA_MINUTES, -1) else JSONObject.NULL)
                .put("skipUi", intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
                .put("messagePresent", intent.hasExtra(AlarmClock.EXTRA_MESSAGE))
                .put("message", intent.getStringExtra(AlarmClock.EXTRA_MESSAGE) ?: JSONObject.NULL)
                .put("observedAtMillis", System.currentTimeMillis()))
                .put("outgoingIntentCount", outgoing.size).put("elapsedMillis", elapsed).put("deadlineMillis", 10_000)
            assertEquals(expectedAction, intent.action)
            if (kind == "timer") {
                assertEquals(600, intent.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
                assertFalse(intent.hasExtra(AlarmClock.EXTRA_HOUR)); assertFalse(intent.hasExtra(AlarmClock.EXTRA_MINUTES))
            } else {
                assertEquals("alarm", kind)
                assertEquals(7, intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
                assertEquals(30, intent.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
                assertFalse(intent.hasExtra(AlarmClock.EXTRA_LENGTH))
            }
            assertTrue("The explicit UI choice must remain present", intent.hasExtra(AlarmClock.EXTRA_SKIP_UI))
            assertFalse("Keep the existing visible Clock handoff", intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
            assertFalse("The exact human phrase has no synthetic label injected", intent.hasExtra(AlarmClock.EXTRA_MESSAGE))
            val reply = onMain {
                val conversation = requireNotNull(chat)
                assertNull(conversation.error)
                assertEquals(1, conversation.submitted)
                assertEquals(2, conversation.messages.size)
                assertEquals(exact, conversation.messages[0].text)
                assertEquals(exact, conversation.messages[0].displayText)
                assertFalse(conversation.messages[0].selectedTextReference)
                val request = requireNotNull(conversation.messages[0].request)
                assertEquals(RequestPhase.COMPLETED, request.phase)
                assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), request.events.map { it.phase })
                assertTrue(request.events.all { it.name == HomeClockActions.TOOL })
                assertTrue(conversation.messages.all { it.attachments.isEmpty() })
                assertEquals(ChatProvider.LOCAL, conversation.provider)
                val assistant = conversation.messages.single { it.role == "assistant" }
                assertEquals(listOf(HomeClockActions.TOOL), assistant.tools)
                report.put("tool", HomeClockActions.TOOL).put("toolPhases", JSONArray(request.events.map { it.phase.name }))
                    .put("requestPhase", request.phase.name).put("assistantTools", JSONArray(assistant.tools))
                assistant.text
            }
            report.put("exactUserText", exact).put("reply", reply)
            assertEquals(expectedReceipt, reply)
            assertFalse("No external result proves that the timer is running", reply.contains("timer is running", true))
            assertFalse("No external result proves that an alarm was saved", reply.contains("alarm is set", true))
            assertFalse("No external result proves saved completion", reply.contains("successfully set", true))
            compose.onNodeWithText(reply).assertIsDisplayed()
            compose.onNodeWithText("Retry").assertDoesNotExist()
            val completed = onMain { requireNotNull(chat).messages.toList() }
            onMain { requireNotNull(chat).retry() }
            compose.waitForIdle()
            assertEquals("Retry cannot send a completed Clock request again", 1, outgoing.size)
            onMain {
                assertEquals(completed, requireNotNull(chat).messages.toList())
                assertFalse(requireNotNull(chat).busy); assertNull(requireNotNull(chat).error)
                report.put("messageCountAfterRetry", requireNotNull(chat).messages.size)
            }
            report.put("outgoingIntentCountAfterRetry", outgoing.size)
            verifyNoInferenceOrPersonalStopChange()
            capture("receipt")
            report.put("displayedReceipt", true).put("exactPhrasePreserved", true)
                .put("clockKind", kind).put("oneExactClockIntent", true).put("noAttachments", true).put("noRetryAction", true)
                .put("retryDidNotLaunchOrChangeHistory", true)
            bodyPassed = true
        } catch (failure: Throwable) {
            report.put("failure", "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(500)}")
            if (scenario != null) runCatching { capture("failure") }.exceptionOrNull()?.let {
                report.put("failureCaptureError", it.javaClass.simpleName)
            }
            throw failure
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
        val destination = File(app.getExternalFilesDir(null), "ripple128-assistant-clock-$method-$nonce.json")
        assertTrue(destination.createNewFile()); destination.writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "ASSISTANT_CLOCK $report\n") })
        assertTrue("All scoped Clock-action cleanup must complete: $failures", failures.isEmpty())
    }

    private fun launchHomeComposer() {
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
                val conversation = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL)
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
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val file = File(app.getExternalFilesDir(null), "ripple128-assistant-clock-$method-$nonce-$phase.png")
            assertTrue(file.createNewFile())
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            report.put("screenshot", JSONObject().put("file", file.name).put("phase", phase)
                .put("bytes", file.length()).put("capturedAtMillis", System.currentTimeMillis()))
        } finally { bitmap.recycle() }
    }
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }
}
