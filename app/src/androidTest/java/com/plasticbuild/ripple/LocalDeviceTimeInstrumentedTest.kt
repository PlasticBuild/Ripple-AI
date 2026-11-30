package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Supplemental integration checks for app-owned device clock requests.
 * Real production request paths and device clock; no completion/clock answer is
 * substituted. The composer uses an isolated host, not MainActivity layout.
 * Root must disconnect networking and opt in with -e localDeviceTime synthetic.
 */
@RunWith(AndroidJUnit4::class)
class LocalDeviceTimeInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val nonce = UUID.randomUUID().toString()
    private val prefix = "local-device-time-$nonce-"
    private val preferenceNames = linkedSetOf<String>()
    private val report = JSONObject().put("passed", false)
    private val turns = JSONArray()
    private val screenshots = JSONArray()
    private lateinit var owned: File
    private lateinit var isolated: Context
    private var prepared = false
    private var bodyPassed = false
    private var controlledStop = false
    private var originalPaused = false
    private var originalStop: Boolean? = null
    private var generationBefore = 0L
    private var usedBefore: ResolvedLocalModel? = null
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var chat: LumoConversation? = null

    @Before fun isolateClockRequestsWithoutPersonalHistoryOrModels() {
        assumeTrue("Explicit offline synthetic-device opt-in required",
            InstrumentationRegistry.getArguments().getString("localDeviceTime") == "synthetic")
        assertOffline()
        assertEquals("Do not cancel another inference", 0L, runtimeCounter("activeRequest"))
        assertTrue("No download may overlap clock QA", ModelDownloadWork.activeKinds().isEmpty())
        owned = File(app.cacheDir, prefix)
        assertFalse(owned.exists())
        assertTrue(owned.mkdirs())
        prepared = true
        val privateFiles = File(owned, "files").apply { assertTrue(mkdirs()) }
        val privateCache = File(owned, "cache").apply { assertTrue(mkdirs()) }
        val privateContent = File(owned, "no-backup").apply { assertTrue(mkdirs()) }
        isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = privateFiles
            override fun getCacheDir(): File = privateCache
            override fun getNoBackupFilesDir(): File = privateContent
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return app.getSharedPreferences(prefix + name, mode)
            }
        }
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(WorkspaceStore.ENABLED_KEY, false)
            .putBoolean("chat_history_saving", false)
            .putBoolean("provider_history_enabled_local", false)
            .putBoolean("user_memory_enabled", false)
            .putBoolean("snapshot_history_enabled", false)
            .putBoolean("local_ai_fusion", false)
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean(AssistantHelpSettings.LOCAL_KEY, false)
            .putBoolean(AssistantHelpSettings.ONLINE_KEY, true)
            .putBoolean(AssistantHelpSettings.ASK_ONLINE_KEY, true)
            .putString("local_ai_model_profile", LocalModelCatalog.smallestProfile.id).commit())
        assertFalse(LocalModelManager.hasUsableInstalledModel(isolated))
        val realPreferences = app.getSharedPreferences("circle_custom", 0)
        originalStop = realPreferences.all["local_ai_stopped"]?.let {
            assertTrue("Preserve an existing typed Stop preference", it is Boolean)
            it as Boolean
        }
        originalPaused = LocalVisionRuntime.paused.value
        generationBefore = runtimeCounter("requestIds")
        usedBefore = LocalModelManager.lastUsedModel.value
        controlledStop = true
        onMain { LocalVisionRuntime.stop(app) }
        assertTrue(LocalVisionRuntime.paused.value)
        report.put("selector", testName.methodName).put("syntheticOnly", true)
            .put("runNonce", nonce).put("startedAtMillis", System.currentTimeMillis())
            .put("fakeCompletion", false).put("fixedClockInjected", false)
            .put("clockSource", "java.time.Clock.systemDefaultZone")
            .put("offlineRequired", true).put("personalHistoryIsolated", true)
            .put("emptyModelDirectory", true).put("localOnly", true)
            .put("fusion", false).put("generationRequestsBefore", generationBefore)
            .put("turns", turns).put("screenshots", screenshots)
    }

    @After fun retainTruthfulEvidenceAndRemoveOnlyOwnedClockFixture() {
        if (!prepared) return
        val failures = mutableListOf<String>()
        fun cleanup(name: String, action: () -> Unit) {
            try { action() } catch (failure: Throwable) {
                failures += "$name: ${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(250)}"
            }
        }
        if (controlledStop) cleanup("final runtime evidence") { verifyNoModelOrHelperWork() }
        cleanup("close isolated host") { scenario?.close() }
        cleanup("close isolated conversation") { onMain { chat?.close() } }
        if (controlledStop) cleanup("restore prior Stop state") {
            runBlocking { withTimeout(10_000) {
                if (originalPaused) LocalVisionRuntime.stop(app)
                else LocalVisionRuntime.userRequest(app) { Unit }
            } }
            val preferences = app.getSharedPreferences("circle_custom", 0)
            val edit = preferences.edit()
            originalStop?.let { edit.putBoolean("local_ai_stopped", it) } ?: edit.remove("local_ai_stopped")
            assertTrue(edit.commit())
            assertEquals(originalPaused, LocalVisionRuntime.paused.value)
            assertEquals(originalStop, preferences.all["local_ai_stopped"])
            report.put("priorStopStateRestored", true).put("priorStopPreferenceRestored", true)
        }
        cleanup("remove only isolated preferences") {
            synchronized(preferenceNames) { preferenceNames.forEach {
                assertTrue(it.none { character -> character == '/' || character == '\\' })
                app.deleteSharedPreferences(prefix + it)
                val file = File(app.applicationInfo.dataDir, "shared_prefs/$prefix$it.xml")
                assertFalse(file.exists())
                assertFalse(File(file.path + ".bak").exists())
            } }
            report.put("isolatedPreferencesRemoved", true)
        }
        cleanup("remove only owned private files") {
            assertEquals(app.cacheDir.canonicalFile, owned.parentFile?.canonicalFile)
            assertEquals(prefix, owned.name)
            assertEquals(File(app.cacheDir.canonicalFile, prefix), owned.canonicalFile)
            assertTrue(owned.deleteRecursively())
            assertFalse(owned.exists())
            report.put("ownedTemporaryFilesRemoved", true)
        }
        report.put("cleanupFailures", JSONArray(failures))
            .put("assertionsPassed", bodyPassed)
            .put("passed", bodyPassed && failures.isEmpty())
            .put("finishedAtMillis", System.currentTimeMillis())
        val destination = File(app.getExternalFilesDir(null), "ripple128-device-clock-${testName.methodName}-$nonce.json")
        assertTrue(destination.createNewFile())
        destination.writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "LOCAL_DEVICE_TIME $report\n") })
        assertTrue("Clock fixture cleanup must complete: $failures", failures.isEmpty())
    }

    @Test fun productionComposerAnswersCurrentTimeDateAndZoneOfflineWithoutModelOrResettingStop() = verified {
        launchComposer()
        report.put("requestPath", "production LumoConversation and LumoChatContent Send in isolated ComponentActivity")
            .put("realComposerSend", true).put("actualMainActivityLayoutClaimed", false)
        for ((kind, question) in listOf(
            Kind.TIME to "What time is it right now?",
            Kind.DATE to "What is today's date?",
            Kind.ZONE to "What time zone is my phone using?")) {
            val before = Instant.now()
            val zone = ZoneId.systemDefault()
            val started = SystemClock.elapsedRealtime()
            val previousReplies = onMain { requireNotNull(chat).messages.count { it.role == "assistant" } }
            compose.onNode(hasSetTextAction()).performTextReplacement(question)
            compose.onNodeWithContentDescription("Send message").performClick()
            compose.waitUntil(10_000) { onMain {
                val active = requireNotNull(chat)
                active.error != null || !active.busy && active.messages.count { it.role == "assistant" } == previousReplies + 1
            } }
            val after = Instant.now()
            val elapsed = SystemClock.elapsedRealtime() - started
            assertTrue("One request has a single 10-second budget", elapsed <= 10_000)
            assertEquals(zone, ZoneId.systemDefault())
            val response = onMain {
                val active = requireNotNull(chat)
                assertNull(active.error)
                assertEquals(question, active.messages.last { it.role == "user" }.text)
                val events = requireNotNull(active.messages.last { it.role == "user" }.request).events
                assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), events.map { it.phase })
                assertTrue(events.all { it.name == LocalDeviceTime.TOOL })
                assertTrue(active.messages.all { it.attachments.isEmpty() })
                active.messages.last { it.role == "assistant" }
            }
            assertEquals(listOf(LocalDeviceTime.TOOL), response.tools)
            val events = onMain { requireNotNull(requireNotNull(chat).messages.last { it.role == "user" }.request).events }
            assertAnswer(kind, response.text, before, after, zone)
            compose.onNodeWithText(response.text).assertIsDisplayed()
            verifyNoModelOrHelperWork()
            turns.put(turn(kind, question, response.text, before, after, zone, elapsed)
                .put("tools", JSONArray(response.tools)).put("toolPhases", JSONArray(events.map { it.phase.name }))
                .put("displayed", true))
            capture("composer-${kind.name.lowercase(Locale.ROOT)}")
        }
    }

    @Test fun nextProductionLocalRequestReadsFreshDeviceClockInsteadOfReusingPreviousAnswer() = verified {
        report.put("requestPath", "actual ChatProviders.complete local boundary")
            .put("realComposerSend", false).put("systemClockArgumentProvided", true)
        val realClock = Clock.systemDefaultZone()
        val history = mutableListOf<LumoMessage>()
        val replies = mutableListOf<String>()
        var helperApprovals = 0
        var previousAfter: Instant? = null
        runBlocking {
            repeat(2) { index ->
                previousAfter?.let { prior ->
                    withTimeout(3_000) { while (realClock.instant().epochSecond <= prior.epochSecond) delay(10) }
                }
                val question = "What time is it right now?"
                history += LumoMessage("user", question)
                val originalHistory = history.toList()
                val tools = mutableListOf<String>()
                val events = mutableListOf<ToolEvent>()
                val updates = mutableListOf<String>()
                val before = realClock.instant()
                val started = SystemClock.elapsedRealtime()
                val reply = withTimeout(10_000) {
                    ChatProviders.complete(ChatProvider.LOCAL, isolated, history.toList(), "Answer the user's request.",
                        visualSearchPrompt = false, personalize = false,
                        authorizeOnlineHelper = { helperApprovals++; false },
                        toolUsed = { tools += it }, toolEvent = { events += it },
                        deviceClock = realClock, update = { updates += it })
                }
                val after = realClock.instant()
                val elapsed = SystemClock.elapsedRealtime() - started
                assertTrue(elapsed <= 10_000)
                assertEquals(originalHistory, history)
                assertEquals(listOf(LocalDeviceTime.TOOL), tools)
                assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), events.map { it.phase })
                assertTrue(events.all { it.name == LocalDeviceTime.TOOL })
                assertTrue(updates.contains(reply))
                assertEquals(0, helperApprovals)
                assertEquals(realClock.zone, ZoneId.systemDefault())
                assertAnswer(Kind.TIME, reply, before, after, realClock.zone)
                verifyNoModelOrHelperWork()
                turns.put(turn(Kind.TIME, question, reply, before, after, realClock.zone, elapsed)
                    .put("requestIndex", index).put("tools", JSONArray(tools))
                    .put("toolPhases", JSONArray(events.map { it.phase.name }))
                    .put("inputHistoryUnchanged", true).put("helperApprovalCalls", helperApprovals))
                history += LumoMessage("assistant", reply)
                replies += reply
                previousAfter = after
            }
        }
        assertNotEquals("A later whole-second clock read must produce a fresh answer", replies[0], replies[1])
        report.put("nextRequestAdvancedToNewSecond", true).put("orderedEarlierHistoryPreserved", true)
            .put("helperApprovalCalls", helperApprovals)
    }

    private enum class Kind { TIME, DATE, ZONE }

    private fun assertAnswer(kind: Kind, answer: String, before: Instant, after: Instant, zone: ZoneId) {
        assertFalse("Device clock must not run backwards during the bounded request", after.isBefore(before))
        assertTrue("Clock evidence window is bounded", after.toEpochMilli() - before.toEpochMilli() <= 10_000)
        assertTrue(answer.contains(zone.id))
        val seconds = (before.epochSecond..after.epochSecond).map { Instant.ofEpochSecond(it).atZone(zone) }
        val offsets = seconds.map { "UTC" + if (it.offset == ZoneOffset.UTC) "+00:00" else it.offset.id }.toSet()
        assertTrue("Current offset must match actual device-zone rules", offsets.any(answer::contains))
        when (kind) {
            Kind.TIME -> {
                val observed = Regex("\\b\\d{2}:\\d{2}:\\d{2}\\b").findAll(answer).map { it.value }.toList()
                assertEquals(1, observed.size)
                val allowed = seconds.map { it.format(DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)) }.toSet()
                assertTrue("Reply time must fall inside actual before/after clock reads", observed.single() in allowed)
                assertTrue(seconds.map { it.toLocalDate().toString() }.any(answer::contains))
                assertTrue(answer.contains("according to this device's clock"))
            }
            Kind.DATE -> {
                assertTrue(seconds.map { it.toLocalDate().toString() }.any(answer::contains))
                assertTrue(answer.contains("according to this device's clock"))
            }
            Kind.ZONE -> assertTrue(answer.contains("according to its current clock settings"))
        }
    }

    private fun turn(kind: Kind, question: String, answer: String, before: Instant, after: Instant,
        zone: ZoneId, elapsed: Long): JSONObject = JSONObject()
        .put("kind", kind.name).put("question", question).put("answer", answer)
        .put("beforeInstant", before.toString()).put("afterInstant", after.toString())
        .put("deviceZoneId", zone.id).put("elapsedMillis", elapsed).put("deadlineMillis", 10_000)
        .put("boundedRealDeviceClockMatch", true)

    private fun verifyNoModelOrHelperWork() {
        assertOffline()
        assertEquals(generationBefore, runtimeCounter("requestIds"))
        assertEquals(0L, runtimeCounter("activeRequest"))
        assertSame(usedBefore, LocalModelManager.lastUsedModel.value)
        assertTrue("Reading device time must preserve Stop", LocalVisionRuntime.paused.value)
        assertTrue(ModelDownloadWork.activeKinds().isEmpty())
        if (::isolated.isInitialized) assertFalse(LocalModelManager.hasUsableInstalledModel(isolated))
        report.put("generationRequestsAfter", runtimeCounter("requestIds"))
            .put("noModelInference", true).put("stopPreserved", true)
            .put("noActiveDownloads", true).put("onlineRoutingForbidden", true)
    }

    private fun assertOffline() {
        val manager = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val capabilities = manager.activeNetwork?.let(manager::getNetworkCapabilities)
        assertFalse("Root must disconnect internet before this supplemental group",
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
    }

    private fun runtimeCounter(name: String): Long =
        (LocalVisionRuntime::class.java.getDeclaredField(name).apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong).get()

    private fun launchComposer() {
        val application = app.applicationContext as Application
        var configured: ComponentActivity? = null
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity !is ComponentActivity || activity.intent.getStringExtra("device-clock-fixture") != nonce) return
                assertFalse(activity.window.decorView.isAttachedToWindow)
                activity.enableEdgeToEdge()
                val mode = activity.window.attributes.softInputMode
                activity.window.setSoftInputMode((mode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
                assertFalse(activity.window.decorView.isAttachedToWindow)
                configured = activity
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
                .putExtra("device-clock-fixture", nonce).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            scenario = launched
            launched.onActivity { host ->
                assertSame(configured, host)
                val conversation = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL)
                chat = conversation
                host.setContent {
                    CompositionLocalProvider(LocalContext provides isolated, LocalActivityResultRegistryOwner provides host,
                        LocalInterfaceAnimations provides false) {
                        MaterialTheme { Surface(Modifier.fillMaxSize()) {
                            LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null,
                                conversationOverride = conversation)
                        } }
                    }
                }
            }
            compose.waitForIdle()
            report.put("windowConfiguredBeforeAttach", true)
        } finally { application.unregisterActivityLifecycleCallbacks(callbacks) }
    }

    private fun capture(phase: String) {
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        val destination = File(app.getExternalFilesDir(null), "ripple128-device-clock-${testName.methodName}-$nonce-$phase.png")
        try {
            assertTrue(destination.createNewFile())
            destination.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            screenshots.put(JSONObject().put("phase", phase).put("file", destination.name)
                .put("capturedAtMillis", System.currentTimeMillis()).put("bytes", destination.length()))
        } finally { bitmap.recycle() }
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    private inline fun verified(block: () -> Unit) {
        try { block(); bodyPassed = true }
        catch (failure: Throwable) {
            report.put("failure", "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(500)}")
            if (scenario != null) runCatching { capture("failure") }
                .exceptionOrNull()?.let { report.put("failureCaptureError", it.javaClass.simpleName) }
            throw failure
        }
    }
}
