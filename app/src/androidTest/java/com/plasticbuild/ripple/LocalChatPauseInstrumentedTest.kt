package com.plasticbuild.ripple

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real shared chat UI and Home callbacks; synthetic completion replaces only model/network work. */
@RunWith(AndroidJUnit4::class)
class LocalChatPauseInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val recovery get() = AtomicFile(File(app.cacheDir, "local-chat-pause-stop-recovery.json"))
    private val report = JSONObject().put("schema", 1).put("status", "running")
        .put("syntheticOnly", true).put("modelLoadedByTest", false)
        .put("limitations", "Real shared chat UI and Home lifecycle with a synthetic completion backend. This does not measure native cancellation, model quality, or downstream online consent transport.")

    @Test fun homePauseRetryAndLaterStopPreserveTheUnsentDraftWithoutAModel() = runBlocking {
        assumeTrue("Requires explicit exclusive-device opt-in: -e localChatPause true",
            InstrumentationRegistry.getArguments().getString("localChatPause") == "true")
        saveReport()
        val prefs = app.getSharedPreferences("circle_custom", 0)
        // Recover only the exact preference this diagnostic temporarily changes if its process died.
        if (recovery.baseFile.exists()) {
            val previous = JSONObject(recovery.openRead().bufferedReader().use { it.readText() })
            check(previous.getInt("schema") == 1 && previous.getBoolean("wasPresent") && !previous.getBoolean("value"))
            check(prefs.edit().putBoolean("local_ai_stopped", false).commit())
            recovery.delete()
        }
        check(prefs.contains("local_ai_stopped") && !prefs.getBoolean("local_ai_stopped", true)) {
            "Incomplete diagnostic: Local AI must already have stopped=false; do not reset the user's Stop choice"
        }
        var existingHosts = 0
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            existingHosts = listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)
                .flatMap { monitor.getActivitiesInStage(it) }.distinct().size
        }
        check(existingHosts == 0 && runtimeOwners() == 0 && runtimeLong("activeRequest").get() == 0L) {
            "Incomplete diagnostic: run with no existing app Activities or local operations"
        }
        val before = prefs.all.toMap()
        val requestId = runtimeLong("requestIds").get()
        val prefix = "local-chat-pause-${UUID.randomUUID()}-"
        val preferenceNames = mutableSetOf<String>()
        val isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return app.getSharedPreferences(prefix + name, mode)
            }
        }
        var scenario: ActivityScenario<ComponentActivity>? = null
        var chat: LumoConversation? = null
        var taskId = -1
        val stops = AtomicInteger()
        val calls = AtomicInteger()
        val active = AtomicInteger()
        var restoreStop = false
        try {
            ChatHistoryOptimizer.foregroundRequest {
                withTimeout(90_000) {
                    instrumentation.runOnMainSync { LocalVisionRuntime.initialize(app) }
                    check(!LocalVisionRuntime.paused.value) { "Incomplete diagnostic: Local AI is stopped" }
                    val output = recovery.startWrite()
                    try {
                        output.write(JSONObject().put("schema", 1).put("wasPresent", true).put("value", false).toString().toByteArray())
                        recovery.finishWrite(output); restoreStop = true
                    } catch (failure: Throwable) { recovery.failWrite(output); throw failure }
                    scenario = ActivityScenario.launch(Intent(app, ComponentActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
                    scenario!!.onActivity { host ->
                        taskId = host.taskId
                        host.lifecycle.addObserver(LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_STOP) stops.incrementAndGet()
                        })
                        chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                            completion = ChatCompletionBackend { _, history, _, _, _ ->
                                val attempt = calls.incrementAndGet(); active.incrementAndGet()
                                try {
                                    if (attempt == 2) {
                                        check(history.count { it.role == "user" } == 1)
                                        "Synthetic completed answer"
                                    } else awaitCancellation()
                                } finally { active.decrementAndGet() }
                            })
                        host.setContent {
                            CompositionLocalProvider(LocalContext provides isolated, LocalActivityResultRegistryOwner provides host) {
                                MaterialTheme { Surface(Modifier.fillMaxSize()) {
                                    LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null,
                                        conversationOverride = requireNotNull(chat))
                                } }
                            }
                        }
                    }
                    compose.onNode(hasSetTextAction()).performTextInput("Synthetic first question")
                    compose.onNodeWithContentDescription("Send message").performClick()
                    await { calls.get() == 1 && active.get() == 1 }
                    compose.onNode(hasSetTextAction()).performTextInput("Keep this unsent follow-up")
                    val firstStops = stops.get()
                    pressHome()
                    await { stops.get() > firstStops && active.get() == 0 }
                    returnHost(taskId)
                    await { scenario!!.state == Lifecycle.State.RESUMED }
                    compose.waitUntil(10_000) { compose.onAllNodesWithText("Retry").fetchSemanticsNodes().size == 1 }
                    compose.onNodeWithText("Paused when the app went into the background. Tap Retry to continue.").assertIsDisplayed()
                    compose.onNode(hasSetTextAction()).assertTextEquals("Keep this unsent follow-up")
                    assertEquals(1, calls.get())
                    compose.onNodeWithText("Retry").performClick()
                    compose.waitUntil(10_000) { compose.onAllNodesWithText("Synthetic completed answer").fetchSemanticsNodes().size == 1 }
                    compose.onNode(hasSetTextAction()).assertTextEquals("Keep this unsent follow-up")
                    instrumentation.runOnMainSync {
                        assertEquals(1, requireNotNull(chat).messages.count { it.role == "user" })
                        assertEquals(1, requireNotNull(chat).submitted)
                    }
                    assertEquals(2, calls.get())
                    report.put("homePauseVisible", true).put("explicitRetryReusedUserTurn", true).put("draftPreserved", true)
                    saveReport()

                    compose.onNode(hasSetTextAction()).performTextReplacement("Synthetic second question")
                    compose.onNodeWithContentDescription("Send message").performClick()
                    await { calls.get() == 3 && active.get() == 1 }
                    compose.onNode(hasSetTextAction()).performTextInput("Keep this second unsent draft")
                    val secondStops = stops.get()
                    pressHome(); await { stops.get() > secondStops && active.get() == 0 }
                    returnHost(taskId); await { scenario!!.state == Lifecycle.State.RESUMED }
                    compose.waitUntil(10_000) { compose.onAllNodesWithText("Retry").fetchSemanticsNodes().size == 1 }
                    // A settled notice must observe memory revocation even though Stop remains false.
                    instrumentation.runOnMainSync { app.onLowMemory() }
                    compose.waitUntil(10_000) { compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isEmpty() }
                    assertFalse(LocalVisionRuntime.paused.value)
                    compose.onNode(hasSetTextAction()).assertTextEquals("Keep this second unsent draft")
                    instrumentation.runOnMainSync { requireNotNull(chat).retry(explicitOnline = true) }
                    instrumentation.waitForIdleSync(); assertEquals(3, calls.get())
                    report.put("settledMemoryHidesRetry", true); saveReport()

                    compose.onNode(hasSetTextAction()).performTextReplacement("Synthetic third question")
                    compose.onNodeWithContentDescription("Send message").performClick()
                    await { calls.get() == 4 && active.get() == 1 }
                    compose.onNode(hasSetTextAction()).performTextInput("Keep this final unsent draft")
                    val thirdStops = stops.get()
                    pressHome(); await { stops.get() > thirdStops && active.get() == 0 }
                    returnHost(taskId); await { scenario!!.state == Lifecycle.State.RESUMED }
                    compose.waitUntil(10_000) { compose.onAllNodesWithText("Retry").fetchSemanticsNodes().size == 1 }
                    // Same operation as the Settings Stop control; no model or alternate UI is started.
                    instrumentation.runOnMainSync { LocalVisionRuntime.stop(app) }
                    compose.waitUntil(10_000) { compose.onAllNodesWithText("Retry").fetchSemanticsNodes().isEmpty() }
                    compose.onNode(hasSetTextAction()).assertTextEquals("Keep this final unsent draft")
                    // A click already queued on an old Compose frame must also be harmless.
                    instrumentation.runOnMainSync { requireNotNull(chat).retry(explicitOnline = true) }
                    instrumentation.waitForIdleSync()
                    assertEquals(4, calls.get()); assertEquals(0, active.get())
                    assertEquals(requestId, runtimeLong("requestIds").get())
                    report.put("settledStopHidesRetry", true).put("staleRetryRejected", true)
                        .put("nativeRequestIdsUnchanged", true).put("status", "complete")
                }
            }
        } catch (failure: Throwable) {
            report.put("status", "failed").put("failureClass", failure.javaClass.simpleName)
            throw failure
        } finally {
            withContext(NonCancellable) {
                var cleanupFailure: Throwable? = null
                try {
                    if (scenario != null) {
                        returnHost(taskId)
                        withTimeout(5_000) { while (scenario!!.state != Lifecycle.State.RESUMED) delay(25) }
                    }
                } catch (failure: Throwable) { cleanupFailure = failure }
                try { instrumentation.runOnMainSync { chat?.close() } }
                catch (failure: Throwable) { cleanupFailure = cleanupFailure ?: failure }
                try { scenario?.close() }
                catch (failure: Throwable) { cleanupFailure = cleanupFailure ?: failure }
                try {
                    if (restoreStop) {
                        // Restore the pre-existing false state through its actual runtime owner,
                        // without generating anything or selecting/downloading any model.
                        withTimeout(5_000) { LocalVisionRuntime.userRequest(app) { } }
                        check(prefs.edit().putBoolean("local_ai_stopped", false).commit())
                        recovery.delete()
                    }
                } catch (failure: Throwable) { cleanupFailure = cleanupFailure ?: failure }
                finally {
                    synchronized(preferenceNames) { preferenceNames.forEach { app.deleteSharedPreferences(prefix + it) } }
                    if (cleanupFailure != null) report.put("status", "failed_cleanup")
                        .put("cleanupFailureClass", cleanupFailure!!::class.java.simpleName)
                    report.put("preferencesUnchanged", before == prefs.all)
                        .put("activeSyntheticCompletionsAfterCleanup", active.get())
                    saveReport()
                }
                cleanupFailure?.let { throw it }
            }
        }
        assertEquals("complete", report.getString("status"))
        assertTrue(report.getBoolean("preferencesUnchanged"))
        assertEquals(0, active.get())
    }

    private suspend fun await(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(25) }
    private fun pressHome() {
        val down = SystemClock.uptimeMillis()
        check(instrumentation.uiAutomation.injectInputEvent(KeyEvent(down, down, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME, 0), true))
        check(instrumentation.uiAutomation.injectInputEvent(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME, 0), true))
    }
    private fun returnHost(taskId: Int) = checkNotNull(app.getSystemService(ActivityManager::class.java).appTasks
        .singleOrNull { it.taskInfo?.taskId == taskId }) { "Owned test host is unavailable" }.moveToFront()
    private fun runtimeLong(name: String) = LocalVisionRuntime::class.java.getDeclaredField(name).apply { isAccessible = true }
        .get(LocalVisionRuntime) as AtomicLong
    private fun runtimeOwners(): Int {
        val gate = LocalVisionRuntime::class.java.getDeclaredField("requests").apply { isAccessible = true }.get(LocalVisionRuntime)
        val lock = LocalAiRequestGate::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(gate)
        val owners = LocalAiRequestGate::class.java.getDeclaredField("owners").apply { isAccessible = true }
        return synchronized(lock) { (owners.get(gate) as Map<*, *>).size }
    }
    private fun saveReport() {
        val file = File(app.filesDir, "validation/local-chat-pause106.json")
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file); val output = atomic.startWrite()
        try { output.write(report.toString(2).toByteArray()); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "LOCAL_CHAT_PAUSE ${report.optString("status")}\n") })
    }
}
