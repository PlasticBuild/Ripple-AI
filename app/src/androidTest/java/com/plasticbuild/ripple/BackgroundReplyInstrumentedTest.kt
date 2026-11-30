package com.plasticbuild.ripple

import android.app.ActivityManager
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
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

/** Actual Home, foreground service, local request lease and disk history; synthetic completion only. */
@RunWith(AndroidJUnit4::class)
class BackgroundReplyInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private var configuredHost: ComponentActivity? = null
    private var beforeAttachConfiguration: JSONObject? = null

    @Test fun firstTurnMapsLookupStillStopsOnHomeWhenBackgroundRepliesAreEnabled() = runBlocking {
        assumeTrue("Requires exclusive emulator: -e backgroundReply true",
            InstrumentationRegistry.getArguments().getString("backgroundReply") == "true")
        check(!BackgroundResponseWork.hasWork()) { "Finish existing responses before this diagnostic" }
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val savedKeys = listOf(BackgroundResponseSettings.KEY, "local_ai_stopped").associateWith { prefs.all[it] }
        val prefix = "foreground-map-${UUID.randomUUID()}-"
        val names = mutableSetOf<String>()
        val directory = File(app.cacheDir, prefix).apply { mkdirs() }
        val isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(names) { names += name }
                return app.getSharedPreferences(prefix + name, mode)
            }
        }
        val lookups = AtomicInteger()
        val active = AtomicInteger()
        val completed = AtomicInteger()
        val query = CompletableDeferred<String>()
        var chat: LumoConversation? = null
        var scenario: ActivityScenario<ComponentActivity>? = null
        var fixtureHost: ComponentActivity? = null
        var taskId = -1
        try {
            BackgroundResponseSettings.setEnabled(app, true)
            BackgroundResponseSettings.setEnabled(isolated, true)
            instrumentation.runOnMainSync { LocalVisionRuntime.initialize(app) }
            val ownedScenario = launchIndependentChatFixture(prefix)
            scenario = ownedScenario
            ownedScenario.onActivity { host ->
                fixtureHost = host
                check(configuredHost === host) { "The created fixture must be the configured host" }
                taskId = host.taskId
                chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                    completion = ChatCompletionBackend { _, _, _, _, _ ->
                        completed.incrementAndGet()
                        "{\"ripple_map_search\":{\"query\":\"cafes in Paris\"}}"
                    }, placeLookup = { _, requested ->
                        lookups.incrementAndGet(); active.incrementAndGet(); query.complete(requested)
                        try { awaitCancellation() } finally { active.decrementAndGet() }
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
            // This paraphrase uses the private model Maps decision rather than
            // the direct place parser; its first-turn policy must still be known.
            compose.onNode(hasSetTextAction()).performTextInput("Which cafes would you suggest in Paris?")
            compose.onNodeWithContentDescription("Send message").performClick()
            assertEquals("cafes in Paris", withTimeout(10_000) { query.await() })
            assertEquals(1, active.get())
            assertFalse("Location/Maps work must never receive a response lease", BackgroundResponseWork.hasWork())
            assertFalse(serviceRunning())
            pressHome()
            await { ownedScenario.state == Lifecycle.State.CREATED && active.get() == 0 && onMain { chat?.busy == false } }
            assertEquals(1, lookups.get()); assertEquals(1, completed.get())
            assertFalse(BackgroundResponseWork.hasWork()); assertFalse(serviceRunning())
            assertTrue(onMain { requireNotNull(chat).retryNotice.orEmpty().contains("paused after leaving Ripple") })
            assertEquals(0, onMain { requireNotNull(chat).messages.count { it.role == "assistant" } })
            returnHostAndAwaitDisplayed(requireNotNull(fixtureHost), ownedScenario, taskId, "Retry", "maps-retry")
            File(app.filesDir, "validation").apply { mkdirs() }.resolve("ripple127-foreground-map-pause.json")
                .writeText(JSONObject().put("passed", true).put("realHome", true)
                    .put("backgroundRepliesEnabled", true).put("firstTurnMapsDecision", true)
                    .put("lookupCancelled", true).put("backgroundLeaseGranted", false)
                    .put("networkUsed", false).put("gpsUsed", false).put("modelLoaded", false).toString(2))
        } finally {
            BackgroundResponseWork.cancelAll("Diagnostic finished")
            instrumentation.runOnMainSync {
                chat?.close()
                if (savedKeys["local_ai_stopped"] == true) LocalVisionRuntime.stop(app)
            }
            scenario?.close()
            val edit = prefs.edit()
            savedKeys.forEach { (key, value) -> if (value == null) edit.remove(key) else edit.putBoolean(key, value as Boolean) }
            check(edit.commit())
            synchronized(names) { names.toList() }.forEach { app.deleteSharedPreferences(prefix + it) }
            directory.deleteRecursively()
        }
    }

    @Test fun optedInReplyFinishesAfterHomeAndStopOrSettingOffOffersRetry() = runBlocking {
        assumeTrue("Requires exclusive emulator: -e backgroundReply true",
            InstrumentationRegistry.getArguments().getString("backgroundReply") == "true")
        check(!BackgroundResponseWork.hasWork()) { "Finish existing responses before this diagnostic" }
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val savedKeys = listOf(BackgroundResponseSettings.KEY, "local_ai_stopped",
            WorkspaceStore.ENABLED_KEY, "workspace_selected_id").associateWith { prefs.all[it] }
        val originalSelection = WorkspaceSelection(WorkspaceStore.enabled(app), WorkspaceStore.id(app))
        val prefix = "background-reply-${UUID.randomUUID()}-"
        var fixtureWorkspace: WorkspaceId? = null
        var isolated: Context = app
        var primaryFailure: Throwable? = null
        val writes = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = Channel<String>(Channel.UNLIMITED)
        val calls = AtomicInteger()
        val active = AtomicInteger()
        val persisted = CompletableDeferred<Unit>()
        val clock = AtomicLong(System.currentTimeMillis())
        val chatId = UUID.randomUUID().toString()
        var chat: LumoConversation? = null
        var scenario: ActivityScenario<ComponentActivity>? = null
        var fixtureHost: ComponentActivity? = null
        var taskId = -1
        val stageEvidence = File(app.filesDir, "validation").apply { mkdirs() }
            .resolve("ripple-background-reply-stages-$chatId.json")
        val stageSamples = JSONArray()
        var diagnosticStage = "setup"
        fun checkpoint(label: String, failure: Throwable? = null) {
            diagnosticStage = label
            val sample = JSONObject().put("stage", label).put("uptimeMs", SystemClock.uptimeMillis())
                .put("calls", calls.get()).put("active", active.get())
                .put("persistedCompleted", persisted.isCompleted).put("persistedCancelled", persisted.isCancelled)
                .put("applicationClass", app.javaClass.name)
                .put("isolatedClass", isolated.javaClass.name)
                .put("runtimeBaseClass", WorkspaceStore.base(isolated).javaClass.name)
                .put("runtimeBaseIsApplication", WorkspaceStore.base(isolated) is Application)
                .put("appBackgroundEnabled", BackgroundResponseSettings.enabled(app))
                .put("isolatedBackgroundEnabled", BackgroundResponseSettings.enabled(isolated))
                .put("historySavingEnabled", ChatHistoryStore.savingEnabled(isolated))
                .put("providerHistoryEnabled", ProviderPolicy.historyEnabled(isolated, "local"))
            sample.put("main", onMain {
                JSONObject().put("leaseHasWork", BackgroundResponseWork.hasWork())
                    .put("serviceRunning", serviceRunning())
                    .put("lifecycle", fixtureHost?.lifecycle?.currentState?.name ?: JSONObject.NULL)
                    .put("busy", chat?.busy ?: JSONObject.NULL)
                    .put("chatError", chat?.error?.take(600) ?: JSONObject.NULL)
                    .put("retryNotice", chat?.retryNotice?.take(600) ?: JSONObject.NULL)
                    .put("messageCount", chat?.messages?.size ?: 0)
                    .put("lastRole", chat?.messages?.lastOrNull()?.role ?: JSONObject.NULL)
                    .put("taskId", taskId)
            })
            failure?.let { sample.put("failureClass", it.javaClass.name).put("failureMessage", it.message.orEmpty().take(600)) }
            stageSamples.put(sample)
            stageEvidence.writeText(JSONObject().put("schema", 1).put("test", "optedInReplyFinishesAfterHomeAndStopOrSettingOffOffersRetry")
                .put("syntheticFixtureOnly", true).put("chatId", chatId).put("waitLimitMillis", 10_000)
                .put("lifecycleAlignedFixture", true).put("waitLimitsUnchanged", true).put("currentStage", label)
                .put("failed", failure != null).put("samples", stageSamples).toString(2))
        }
        try {
            checkpoint("setup")
            // Content isolation must preserve the real Application for lifecycle/service APIs.
            val owner = WorkspaceStore.create(app, "Reply fixture ${chatId.take(8)}")
            fixtureWorkspace = owner
            WorkspaceStore.commitSelection(app, WorkspaceSelection(true, owner))
            WorkspaceStore.refresh(app)
            isolated = WorkspaceStore.bound(app, owner)
            assertSame(app, WorkspaceStore.base(isolated))
            assertEquals(owner, WorkspaceStore.id(isolated))
            assertNotEquals(app.noBackupFilesDir.canonicalFile, WorkspaceStore.directory(isolated).canonicalFile)
            assertNotSame(prefs, WorkspaceStore.preferences(isolated))
            ChatHistoryStore.setSavingEnabled(isolated, true)
            ProviderPolicy.setHistoryEnabled(isolated, "local", true)
            BackgroundResponseSettings.setEnabled(app, true)
            instrumentation.runOnMainSync { LocalVisionRuntime.initialize(app) }
            val ownedScenario = launchIndependentChatFixture(prefix)
            scenario = ownedScenario
            ownedScenario.onActivity { host ->
                fixtureHost = host
                check(configuredHost === host) { "The created fixture must be the configured host" }
                taskId = host.taskId
                chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                    historyId = chatId,
                    completion = ChatCompletionBackend { _, _, _, _, update ->
                        calls.incrementAndGet(); active.incrementAndGet()
                        try { update("Synthetic reply in progress"); stream.receive() }
                        finally { active.decrementAndGet() }
                    }, changed = {
                        val messages = chat?.messages?.toList().orEmpty()
                        if (messages.lastOrNull()?.role == "assistant") {
                            val record = StoredLumoChat(chatId, "Background fixture", clock.get(), clock.incrementAndGet(),
                                messages, provider = "local", workspaceId = WorkspaceStore.id(isolated))
                            writes.launch {
                                try { ChatHistoryStore.save(isolated, record); persisted.complete(Unit) }
                                catch (failure: Throwable) { persisted.completeExceptionally(failure) }
                            }
                        }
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
            checkpoint("initial-send")
            compose.onNode(hasSetTextAction()).performTextInput("Reply with the fixture sentence")
            compose.onNodeWithContentDescription("Send message").performClick()
            checkpoint("initial-foreground-lease")
            await { calls.get() == 1 && active.get() == 1 && BackgroundResponseWork.hasWork() }
            assertFalse("Foreground work needs a lease but no background service", serviceRunning())
            checkpoint("press-home")
            pressHome()
            checkpoint("first-home-protection")
            await { ownedScenario.state == Lifecycle.State.CREATED && active.get() == 1 &&
                BackgroundResponseWork.hasWork() && serviceRunning() }
            assertEquals("Lease must preserve the already started response after Home", 1, active.get())
            val answer = "Synthetic completed answer after Home"
            checkpoint("send-completed-answer")
            stream.send(answer)
            checkpoint("persisted-callback")
            withTimeout(10_000) { persisted.await() }
            checkpoint("first-idle-service-teardown")
            await { active.get() == 0 && !BackgroundResponseWork.hasWork() && !serviceRunning() }
            checkpoint("disk-load")
            assertEquals(answer, requireNotNull(ChatHistoryStore.load(isolated, chatId)).messages.last().text)
            checkpoint("first-return-completed-answer")
            returnHostAndAwaitDisplayed(requireNotNull(fixtureHost), ownedScenario, taskId, answer, "completed-answer")

            // A new response must receive a fresh service session after idle teardown.
            checkpoint("second-send")
            compose.onNode(hasSetTextAction()).performTextInput("Reply with another fixture sentence")
            compose.onNodeWithContentDescription("Send message").performClick()
            checkpoint("second-foreground-lease")
            await { calls.get() == 2 && active.get() == 1 && BackgroundResponseWork.hasWork() }
            assertFalse("Returning to Ripple must retire background protection", serviceRunning())
            pressHome()
            checkpoint("second-home-protection")
            await { ownedScenario.state == Lifecycle.State.CREATED && active.get() == 1 &&
                BackgroundResponseWork.hasWork() && serviceRunning() }
            checkpoint("notification-stop")
            val notice = app.getSystemService(NotificationManager::class.java).activeNotifications
                .singleOrNull { it.id == 12602 }?.notification
                ?: error("Grant POST_NOTIFICATIONS on the isolated emulator to exercise the notification Stop action")
            checkNotNull(notice.actions.singleOrNull { it.title.toString() == "Stop" }).actionIntent.send()
            checkpoint("notification-stop-idle")
            await { active.get() == 0 && !BackgroundResponseWork.hasWork() && !serviceRunning() }
            checkpoint("return-after-notification-stop")
            returnHostAndAwaitDisplayed(requireNotNull(fixtureHost), ownedScenario, taskId, "Retry", "notification-stop-retry")
            compose.onNodeWithText("Retry").assertIsDisplayed()
            assertTrue(onMain { requireNotNull(chat).retryNotice.orEmpty().contains("Response stopped") })

            checkpoint("retry-send")
            compose.onNodeWithText("Retry").performClick()
            checkpoint("retry-foreground-lease")
            await { calls.get() == 3 && active.get() == 1 && BackgroundResponseWork.hasWork() }
            assertFalse("Retry in foreground must not leave a background service", serviceRunning())
            pressHome()
            checkpoint("retry-home-protection")
            await { ownedScenario.state == Lifecycle.State.CREATED && active.get() == 1 &&
                BackgroundResponseWork.hasWork() && serviceRunning() }
            checkpoint("disable-background-setting")
            BackgroundResponseSettings.setEnabled(app, false)
            checkpoint("setting-off-idle")
            await { active.get() == 0 && !BackgroundResponseWork.hasWork() && !serviceRunning() }
            checkpoint("return-after-setting-off")
            returnHostAndAwaitDisplayed(requireNotNull(fixtureHost), ownedScenario, taskId, "Retry", "setting-off-retry")
            compose.onNodeWithText("Retry").assertIsDisplayed()
            assertTrue(onMain { requireNotNull(chat).retryNotice.orEmpty().contains("turned off") })
            checkpoint("passed")
            val report = JSONObject().put("passed", true).put("syntheticCompletion", true).put("modelLoaded", false)
                .put("networkUsed", false).put("realHome", true).put("diskReplyRestored", true)
                .put("serviceReleased", true).put("stopOffersRetry", true).put("settingOffOffersRetry", true)
            File(app.filesDir, "validation").apply { mkdirs() }
                .resolve("ripple126-background-reply.json").writeText(report.toString(2))
        } catch (failure: Throwable) {
            primaryFailure = failure
            // Capture before cleanup changes the ownership state; preserve the original failure.
            runCatching { checkpoint(diagnosticStage, failure) }.onFailure { failure.addSuppressed(it) }
            throw failure
        } finally {
            // Attempt every restoration even if one cleanup step fails; retain the first failure.
            var cleanupFailure: Throwable? = null
            var writesRetired = false
            suspend fun cleanup(action: suspend () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
                }
            }
            withContext(NonCancellable) {
                cleanup { instrumentation.runOnMainSync { BackgroundResponseWork.cancelAll("Diagnostic finished") } }
                cleanup { instrumentation.runOnMainSync { chat?.close() } }
                cleanup { scenario?.close() }
                cleanup { stream.close(); writes.cancel(); withTimeout(5_000) { writes.coroutineContext.job.join() }; writesRetired = true }
                cleanup { WorkspaceStore.commitSelection(app, originalSelection) }
                cleanup { fixtureWorkspace?.let {
                    check(writesRetired) { "Fixture writes did not retire; keep its isolated workspace for recovery" }
                    WorkspaceStore.delete(app, it)
                } }
                cleanup { instrumentation.runOnMainSync {
                    if (savedKeys["local_ai_stopped"] == true) LocalVisionRuntime.stop(app)
                } }
                cleanup {
                    val edit = prefs.edit()
                    savedKeys.forEach { (key, value) -> when (value) {
                        null -> edit.remove(key)
                        is Boolean -> edit.putBoolean(key, value)
                        is String -> edit.putString(key, value)
                        else -> error("Unexpected saved fixture preference type: $key")
                    } }
                    check(edit.commit())
                    savedKeys.forEach { (key, value) -> assertEquals("Restore $key", value, prefs.all[key]) }
                }
                cleanup { WorkspaceStore.refresh(app) }
            }
            cleanupFailure?.let { failure ->
                if (primaryFailure == null) throw failure else primaryFailure!!.addSuppressed(failure)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun serviceRunning() = app.getSystemService(ActivityManager::class.java).getRunningServices(100)
        .any { it.service.className == ChatResponseService::class.java.name }
    private suspend fun await(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(25) }
    private fun pressHome() {
        val time = SystemClock.uptimeMillis()
        check(instrumentation.uiAutomation.injectInputEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME, 0), true))
        check(instrumentation.uiAutomation.injectInputEvent(KeyEvent(time, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME, 0), true))
    }
    private fun returnHost(taskId: Int) = checkNotNull(app.getSystemService(ActivityManager::class.java).appTasks
        .singleOrNull { it.taskInfo?.taskId == taskId }).moveToFront()

    private fun launchIndependentChatFixture(token: String): ActivityScenario<ComponentActivity> {
        val tokenKey = "ripple.background_reply_fixture"
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity.javaClass != ComponentActivity::class.java || activity.intent.getStringExtra(tokenKey) != token) return
                val host = activity as ComponentActivity
                check(configuredHost == null) { "Only one fixture host may be configured" }
                check(!host.window.decorView.isAttachedToWindow) { "Configure the fixture policy before window attachment" }
                val originalSoftInputMode = host.window.attributes.softInputMode
                configureIndependentChatWindow(host)
                configuredHost = host
                beforeAttachConfiguration = JSONObject().put("configuredBeforeAttachment", true)
                    .put("decorAttachedBeforeConfiguration", false).put("originalSoftInputMode", originalSoftInputMode)
                    .put("hostIdentity", System.identityHashCode(host)).put("taskId", host.taskId)
                    .put("uptimeMs", SystemClock.uptimeMillis()).put("decorAttachedAfterConfiguration", host.window.decorView.isAttachedToWindow)
                    .put("softInputMode", host.window.attributes.softInputMode)
                check(!host.window.decorView.isAttachedToWindow)
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(callbacks)
        var launched: ActivityScenario<ComponentActivity>? = null
        try {
            val scenario = ActivityScenario.launch<ComponentActivity>(Intent(app, ComponentActivity::class.java)
                .putExtra(tokenKey, token).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
            launched = scenario
            scenario.onActivity { check(configuredHost === it) { "The resumed fixture must be the configured host" } }
            return scenario
        } catch (failure: Throwable) {
            launched?.close()
            throw failure
        } finally { app.unregisterActivityLifecycleCallbacks(callbacks) }
    }

    private fun configureIndependentChatWindow(host: ComponentActivity) {
        // This fixture uses the independent chat's imePadding, as AssistantActivity does.
        // Let Compose own that inset once; retain the current keyboard visibility/focus policy.
        host.enableEdgeToEdge()
        host.window.setSoftInputMode((host.window.attributes.softInputMode and
            WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
    }

    private data class ReturnSample(val report: JSONObject, val geometry: String, val ready: Boolean)

    private fun returnHostAndAwaitDisplayed(host: ComponentActivity, scenario: ActivityScenario<ComponentActivity>,
        taskId: Int, targetText: String, label: String) {
        val started = SystemClock.uptimeMillis()
        val limitMs = 10_000L
        val stableMs = 200L
        val evidence = "ripple127-background-return-$label-${UUID.randomUUID()}"
        val report = JSONObject().put("passed", false).put("syntheticFixtureOnly", true)
            .put("target", targetText).put("taskId", taskId).put("hostIdentity", System.identityHashCode(host))
            .put("readinessLimitMs", limitMs).put("stableGeometryRequiredMs", stableMs)
            .put("scrollRequested", false).put("keyboardHidden", false)
            .put("windowPolicy", "enableEdgeToEdge; ADJUST_NOTHING; original keyboard state bits retained")
            .put("beforeAttachConfiguration", beforeAttachConfiguration ?: JSONObject.NULL)
        val observations = JSONArray()
        report.put("observations", observations)
        var polls = 0
        var stableSince = 0L
        var previousGeometry: String? = null
        var lastRecordedAt = 0L
        var lastSample: ReturnSample? = null
        try {
            returnHost(taskId)
            report.put("beforeReadiness", returnSample(host, scenario, taskId, targetText).report)
            saveReturnScreenshot(evidence, "before", report)
            val remaining = limitMs - (SystemClock.uptimeMillis() - started)
            check(remaining > 0) { "Returning the fixture consumed the single ${limitMs}ms readiness budget" }
            compose.waitUntil(remaining) {
                val sample = returnSample(host, scenario, taskId, targetText)
                val now = SystemClock.uptimeMillis()
                polls++
                lastSample = sample
                if (sample.ready && sample.geometry == previousGeometry) {
                    if (stableSince == 0L) stableSince = now
                } else {
                    stableSince = if (sample.ready) now else 0L
                }
                if (sample.geometry != previousGeometry || now - lastRecordedAt >= stableMs) {
                    if (observations.length() < 100) observations.put(sample.report)
                    lastRecordedAt = now
                }
                previousGeometry = sample.geometry
                sample.ready && stableSince > 0L && now - stableSince >= stableMs && now - started <= limitMs
            }
            val readyAt = SystemClock.uptimeMillis()
            check(readyAt - started <= limitMs) { "Fixture visibility exceeded the single ${limitMs}ms readiness budget" }
            report.put("readinessElapsedMs", readyAt - started).put("stableGeometryObservedMs", readyAt - stableSince)
            // Keep the same assertion after passive readiness; do not scroll, hide IME, or force lifecycle.
            compose.onNodeWithText(targetText).assertIsDisplayed()
            val after = returnSample(host, scenario, taskId, targetText)
            report.put("afterReadiness", after.report)
            check(after.ready && after.geometry == lastSample?.geometry) { "Returned chat geometry changed after stable readiness" }
            report.put("passed", true)
            saveReturnScreenshot(evidence, "after", report)
        } catch (failure: Throwable) {
            report.put("failure", failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(600))
            runCatching { report.put("failureSnapshot", returnSample(host, scenario, taskId, targetText).report) }
                .onFailure { report.put("failureSnapshotError", it.javaClass.simpleName) }
            runCatching {
                report.put("failureSemantics", compose.onRoot(useUnmergedTree = true).printToString(maxDepth = 8).take(24_000))
            }.onFailure { report.put("failureSemanticsError", it.javaClass.simpleName) }
            saveReturnScreenshot(evidence, "failure", report)
            throw failure
        } finally {
            report.put("elapsedIncludingDiagnosticsMs", SystemClock.uptimeMillis() - started).put("polls", polls)
            lastSample?.let { report.put("lastObserved", it.report) }
            File(app.getExternalFilesDir(null), "$evidence.json").writeText(report.toString(2))
        }
    }

    private fun returnSample(host: ComponentActivity, scenario: ActivityScenario<ComponentActivity>,
        taskId: Int, targetText: String): ReturnSample {
        fun windowSnapshot(): JSONObject {
            // ActivityScenario.state waits for instrumentation idle and must stay off the UI thread.
            val scenarioState = runCatching { scenario.state.name }.getOrDefault("TRANSITIONING")
            return onMain {
            val decor = host.window.decorView
            val visible = Rect()
            val hasVisibleRect = decor.getGlobalVisibleRect(visible)
            val ime = if (Build.VERSION.SDK_INT >= 30) decor.rootWindowInsets?.getInsets(WindowInsets.Type.ime()) else null
            val imeVisible = if (Build.VERSION.SDK_INT >= 30) decor.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) else null
            JSONObject().put("uptimeMs", SystemClock.uptimeMillis()).put("taskId", host.taskId)
                .put("hostIdentity", System.identityHashCode(host)).put("lifecycle", host.lifecycle.currentState.name)
                .put("scenarioState", scenarioState).put("attached", decor.isAttachedToWindow)
                .put("shown", decor.isShown).put("windowVisibility", decor.windowVisibility)
                .put("focused", decor.hasWindowFocus()).put("finishing", host.isFinishing).put("destroyed", host.isDestroyed)
                .put("width", decor.width).put("height", decor.height).put("globalVisibleRect", visible.toShortString())
                .put("hasGlobalVisibleRect", hasVisibleRect).put("imeVisible", imeVisible ?: JSONObject.NULL)
                .put("imeInsets", ime?.toString() ?: JSONObject.NULL).put("softInputMode", host.window.attributes.softInputMode)
                .put("viewAncestry", returnViewAncestry(decor))
            }
        }
        val before = windowSnapshot()
        val json = JSONObject().put("windowBefore", before)
        val nodes = runCatching {
            compose.onAllNodes(hasText(targetText) or hasTestTag("chat-messages") or hasTestTag("chat-composer") or hasSetTextAction())
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
        }.getOrElse {
            json.put("semanticsError", it.javaClass.simpleName)
            emptyList()
        }
        val nodeReports = JSONArray()
        var targetCount = 0
        var viewportPositive = false
        val nodeGeometry = mutableListOf<String>()
        nodes.forEach { node ->
            val tag = node.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
            val isTarget = node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == targetText } == true
            if (isTarget) targetCount++
            val bounds = node.boundsInWindow
            if (tag == "chat-messages") viewportPositive = bounds.width > 0f && bounds.height > 0f && node.layoutInfo.isPlaced
            val scroll = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
            val item = JSONObject().put("id", node.id).put("tag", tag).put("target", isTarget)
                .put("placed", node.layoutInfo.isPlaced).put("boundsInRoot", node.boundsInRoot.toString())
                .put("boundsInWindow", bounds.toString()).put("focused", node.config.getOrNull(SemanticsProperties.Focused) ?: false)
            if (scroll != null) item.put("scrollValue", scroll.value()).put("scrollMax", scroll.maxValue())
            nodeReports.put(item)
            nodeGeometry += "$tag/$isTarget/${node.layoutInfo.isPlaced}/$bounds/${scroll?.value()}/${scroll?.maxValue()}"
        }
        val displayed = runCatching { compose.onNodeWithText(targetText).isDisplayed() }.getOrElse {
            json.put("displayCheckError", it.javaClass.simpleName)
            false
        }
        val after = windowSnapshot()
        fun geometry(window: JSONObject) = listOf("taskId", "hostIdentity", "lifecycle", "scenarioState", "attached", "shown",
            "windowVisibility", "focused", "finishing", "destroyed", "width", "height", "globalVisibleRect", "hasGlobalVisibleRect",
            "imeVisible", "imeInsets", "softInputMode").joinToString("|") { "$it=${window.opt(it)}" }
        val beforeGeometry = geometry(before)
        val afterGeometry = geometry(after)
        val coherent = beforeGeometry == afterGeometry
        val ready = coherent && after.getInt("taskId") == taskId && after.getString("lifecycle") == Lifecycle.State.RESUMED.name &&
            after.getString("scenarioState") == Lifecycle.State.RESUMED.name && after.getBoolean("attached") && after.getBoolean("shown") &&
            after.getInt("windowVisibility") == View.VISIBLE && after.getBoolean("focused") && after.getBoolean("hasGlobalVisibleRect") &&
            !after.getBoolean("finishing") && !after.getBoolean("destroyed") && viewportPositive && targetCount == 1 && displayed
        json.put("windowAfter", after).put("nodes", nodeReports).put("targetMatchCount", targetCount)
            .put("messagesViewportPositive", viewportPositive).put("targetDisplayed", displayed).put("coherentWindow", coherent).put("ready", ready)
        return ReturnSample(json, "$afterGeometry|${nodeGeometry.joinToString("|")}|$targetCount|$displayed", ready)
    }

    private fun saveReturnScreenshot(prefix: String, label: String, report: JSONObject) {
        val started = SystemClock.uptimeMillis()
        runCatching {
            val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "Screenshot unavailable" }
            try {
                File(app.getExternalFilesDir(null), "$prefix-$label.png").outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                report.put("${label}Screenshot", "$prefix-$label.png")
            } finally { bitmap.recycle() }
        }.onFailure { report.put("${label}ScreenshotError", it.javaClass.simpleName) }
        report.put("${label}ScreenshotElapsedMs", SystemClock.uptimeMillis() - started)
    }

    // Public View geometry only; bounded to the fixture's decor and first Compose host chain.
    private fun returnViewAncestry(decor: View): JSONArray {
        fun viewReport(view: View): JSONObject {
            val window = IntArray(2); val screen = IntArray(2)
            view.getLocationInWindow(window); view.getLocationOnScreen(screen)
            return JSONObject().put("class", view.javaClass.name).put("identity", System.identityHashCode(view))
                .put("left", view.left).put("top", view.top).put("width", view.width).put("height", view.height)
                .put("windowX", window[0]).put("windowY", window[1]).put("screenX", screen[0]).put("screenY", screen[1])
                .put("scrollX", view.scrollX).put("scrollY", view.scrollY)
                .put("translationX", view.translationX).put("translationY", view.translationY).put("matrix", view.matrix.toShortString())
        }
        val result = JSONArray().put(viewReport(decor))
        val pending = ArrayDeque<View>().apply { add(decor) }
        var visited = 0
        var composeHost: View? = null
        while (pending.isNotEmpty() && visited++ < 100 && composeHost == null) {
            val view = pending.removeFirst()
            if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") composeHost = view
            else if (view is ViewGroup) for (index in 0 until view.childCount) pending.add(view.getChildAt(index))
        }
        var ancestor = composeHost
        var depth = 0
        while (ancestor != null && ancestor !== decor && depth++ < 12) {
            result.put(viewReport(ancestor))
            ancestor = ancestor.parent as? View
        }
        return result
    }

    private fun <T> onMain(action: () -> T): T {
        var result: T? = null
        instrumentation.runOnMainSync { result = action() }
        @Suppress("UNCHECKED_CAST") return result as T
    }
}
