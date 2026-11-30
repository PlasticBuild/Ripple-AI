package com.plasticbuild.ripple

import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.util.AtomicFile
import android.view.KeyEvent
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in, exclusive-device diagnostic. Uses the existing debug-only ComponentActivity host,
 * real Home input and production app callbacks. No MainActivity/chat/history/network is opened.
 * Unlike the stage benchmark, it never invokes onTrimMemory or cancels the request before
 * observing Home cancellation. This is not a production-chat UI or performance benchmark.
 */
@RunWith(AndroidJUnit4::class)
class LocalAiHomeLifecycleInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val activeRequest by lazy { atomicRuntimeField("activeRequest") }
    private val requestIds by lazy { atomicRuntimeField("requestIds") }
    private val rows = JSONArray()
    private val report = JSONObject().put("schema", 1).put("status", "running")
        .put("syntheticOnly", true).put("networkOperationsRequestedByTest", false).put("cases", rows)
        .put("runBudgetMillis", RUN_BUDGET_MILLIS).put("quietWindowMillis", 2_000)
        .put("textActiveObservationBudgetMillis", TEXT_ACTIVE_WINDOW_MILLIS)
        .put("photoActiveObservationBudgetMillis", PHOTO_ACTIVE_WINDOW_MILLIS)
        .put("limitations", "Blank debug host, not HomeApp/CTS/assistant UI. Actual Home input exercises the shared runtime Activity callbacks. No forced trim callback. Observation budgets and elapsed values are diagnostic only, not performance requirements. The photo starts after the previous Home case released its model; first output includes cold native/model/projector load and image preparation/prefill. An unobserved active decoding window is incomplete, never passing cancellation evidence.")
    private val destination get() = File(app.filesDir, "validation/local-ai-home-lifecycle.json")

    @Test fun fileIdentityProbeRecognizesDataDirectoryAliasesWithoutLinuxDeviceEncoding() {
        val expected = setOf(HomeModelFileIdentity(65079L, 360474L))
        val line = "1000-2000 r--p 00000000 fe:37 360474 /data/data/example/no_backup/fast.gguf"
        assertEquals(true, homeModelMappings(expected, sequenceOf(line)) { path ->
            assertEquals("/data/data/example/no_backup/fast.gguf", path)
            HomeModelFileIdentity(65079L, 360474L)
        })
        assertEquals(false, homeModelMappings(expected, sequenceOf(line)) { HomeModelFileIdentity(42L, 360474L) })
    }

    @Test fun unreadableMatchingInodeAndMalformedObservationCannotProveRelease() {
        val expected = setOf(HomeModelFileIdentity(65079L, 360474L))
        val line = "1000-2000 r--p 00000000 fe:37 360474 /data/data/example/fast.gguf (deleted)"
        assertNull(homeModelMappings(expected, sequenceOf(line)) { null })
        assertNull(homeModelMappings(expected, emptySequence()) { null })
        assertNull(homeModelMappings(expected, sequenceOf("unreadable mapping format")) { null })
        assertEquals(false, homeModelMappings(expected,
            sequenceOf("1000-2000 r--p 00000000 00:00 0 [anon]")) { error("Unrelated inode must not be stat'ed") })
    }

    @Test fun realHomeCancelsOwnedFastTextAndPhotoAndReleasesTheirMappings() = runBlocking {
        assumeTrue("Requires explicit exclusive-device opt-in",
            InstrumentationRegistry.getArguments().getString("runLocalAiHomeLifecycle") == "true")
        report.put("startedAtMillis", System.currentTimeMillis())
        save()
        val prefs = app.getSharedPreferences("circle_custom", 0)
        // userRequest preserves the production Stop contract by writing false. Require that
        // same key/value beforehand: this diagnostic must not create or reset a preference.
        requireDiagnosticCondition(prefs.contains("local_ai_stopped") && !prefs.getBoolean("local_ai_stopped", true),
            "Local AI must already have a present stopped=false preference")
        val preferencesBefore = prefs.all.toMap()
        requireDiagnosticCondition(requestOwnerCount() == 0 && activeRequest.get() == 0L,
            "No existing foreground/queued local operation is allowed")
        var existingHosts = 0
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            existingHosts = listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)
                .flatMap { monitor.getActivitiesInStage(it) }.distinct().size
        }
        requireDiagnosticCondition(existingHosts == 0,
            "Run with no existing app Activities; do not close a user's session for this test")
        val files = withContext(Dispatchers.IO) { LocalModelManager.installedModel(app, LocalModelCatalog.smallestProfile.id) }
        requireDiagnosticCondition(files != null, "Fast must already be installed; this test never downloads a model")
        val model = requireNotNull(files)
        instrumentation.runOnMainSync { LocalVisionRuntime.initialize(app) }
        requireDiagnosticCondition(!LocalVisionRuntime.paused.value, "Do not resume an explicitly stopped engine")
        @Suppress("DEPRECATION")
        val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        report.put("appVersionCode", packageInfo.longVersionCode).put("modelRevision", LocalModelCatalog.smallestProfile.revision).put("modelProfileId", LocalModelCatalog.smallestProfile.id).put("modelName", LocalModelCatalog.smallestProfile.modelName)
            .put("sdk", android.os.Build.VERSION.SDK_INT).put("deviceModel", android.os.Build.MODEL)
        val photo = syntheticPhoto()
        var scenario: ActivityScenario<ComponentActivity>? = null
        var taskId = -1
        val stopped = AtomicInteger()
        val resumed = AtomicInteger()
        val focused = AtomicBoolean()
        var observer: LifecycleEventObserver? = null
        var focusListener: android.view.ViewTreeObserver.OnWindowFocusChangeListener? = null
        save()
        try {
            // Excludes opted-in maintenance while Home is shown, without changing its settings.
            ChatHistoryOptimizer.foregroundRequest {
                withTimeout(RUN_BUDGET_MILLIS) {
                    scenario = ActivityScenario.launch(Intent(app, ComponentActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
                    scenario!!.onActivity { host ->
                        taskId = host.taskId
                        host.setContentView(TextView(host).apply {
                            text = "Local AI lifecycle diagnostic\nSynthetic inputs only"
                            setTextColor(Color.BLACK); setBackgroundColor(Color.WHITE); textSize = 20f
                            setPadding(24, 48, 24, 24)
                        })
                        observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_STOP) stopped.incrementAndGet()
                            if (event == Lifecycle.Event.ON_RESUME) resumed.incrementAndGet()
                        }.also(host.lifecycle::addObserver)
                        focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused.set(it) }
                            .also(host.window.decorView.viewTreeObserver::addOnWindowFocusChangeListener)
                        focused.set(host.hasWindowFocus())
                    }
                    awaitCondition(5_000) { scenario!!.state == Lifecycle.State.RESUMED && focused.get() }
                    // A short successful foreground hello establishes a usable installed model.
                    val hello = withTimeout(20_000) { LocalVisionRuntime.userRequest(app) {
                        LocalVisionRuntime.generate(model.modelPath, model.projectorPath, "Answer briefly.",
                            listOf(LocalVisionMessage("user", "Say hello.")), maxOutputTokens = 8) { }
                    } }
                    assertTrue("Synthetic hello must complete before the lifecycle diagnostic", hello.isNotBlank())
                    report.put("warmHelloComplete", true); save()
                    val cases = listOf(
                        "text" to LocalVisionMessage("user", "Say hello, then count the numbers from 1 to 200 in order."),
                        "photo" to LocalVisionMessage("user", "Name the large square's color, then count from 1 to 200 in order.", listOf(photo))
                    )
                    for ((name, input) in cases) {
                        if (!runHomeCase(name, model, input, stopped, focused)) {
                            report.put("status", "incomplete_no_active_decoding_window")
                            return@withTimeout
                        }
                        // Restore the same owned host, never launch MainActivity or a user's chat.
                        val previousResumes = resumed.get()
                        returnHost(taskId)
                        awaitCondition(5_000) { scenario!!.state == Lifecycle.State.RESUMED && focused.get() && resumed.get() > previousResumes }
                        assertQuiet(model, requestIds.get(), 750)
                    }
                    report.put("status", "complete")
                }
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            report.put("status", "incomplete_timeout")
        } catch (failure: Throwable) {
            report.put("status", "failed").put("failureClass", failure.javaClass.simpleName)
            throw failure
        } finally {
            // Cleanup is not lifecycle evidence: all success checks occur before this release.
            withContext(NonCancellable) {
                LocalVisionRuntime.release()
                withTimeoutOrNull(8_000) { while (activeRequest.get() != 0L || mapped(model) != false) delay(25) }
            }
            var restored = false
            var cleanupFailure: String? = null
            if (scenario != null) {
                try {
                    returnHost(taskId)
                    withTimeoutOrNull(5_000) { while (scenario!!.state != Lifecycle.State.RESUMED || !focused.get()) delay(25); restored = true }
                    scenario!!.onActivity { host ->
                        observer?.let(host.lifecycle::removeObserver)
                        focusListener?.let(host.window.decorView.viewTreeObserver::removeOnWindowFocusChangeListener)
                    }
                } catch (failure: Throwable) { cleanupFailure = failure.javaClass.simpleName }
                finally {
                    // Closes only this blank host; underlying launcher is safe.
                    try { scenario!!.close() } catch (failure: Throwable) { cleanupFailure = failure.javaClass.simpleName }
                }
            }
            report.put("safeHostReturnedBeforeClose", restored)
                .put("cleanupFailureClass", cleanupFailure ?: JSONObject.NULL)
                .put("preferencesUnchanged", preferencesBefore == prefs.all)
                .put("finalActiveRequest", activeRequest.get()).put("finalModelMapped", mapped(model) ?: JSONObject.NULL)
            save()
            assertTrue("This test must not alter app preferences", preferencesBefore == prefs.all)
        }
        assertEquals("Missing lifecycle evidence is not a passing result", "complete", report.optString("status"))
        assertTrue(report.optBoolean("safeHostReturnedBeforeClose"))
        assertTrue("The blank host must also close successfully", report.isNull("cleanupFailureClass"))
        assertEquals(0L, activeRequest.get())
        assertEquals(false, mapped(model))
    }

    private suspend fun runHomeCase(name: String, files: LocalModelFiles, input: LocalVisionMessage,
                                    stopped: AtomicInteger, focused: AtomicBoolean): Boolean = supervisorScope {
        val observationBudget = if (name == "photo") PHOTO_ACTIVE_WINDOW_MILLIS else TEXT_ACTIVE_WINDOW_MILLIS
        val row = JSONObject().put("case", name).put("status", "running")
            .put("activeObservationBudgetMillis", observationBudget)
            .put("startsAfterPreviousHomeModelRelease", name == "photo")
        val pieces = AtomicInteger()
        val observationStarted = SystemClock.elapsedRealtime()
        val firstPieceElapsed = AtomicLong(-1)
        val pending = async(Dispatchers.Default) { LocalVisionRuntime.userRequest(app) {
            LocalVisionRuntime.generate(files.modelPath, files.projectorPath, "Follow the user request.",
                listOf(input), maxOutputTokens = 128) {
                firstPieceElapsed.compareAndSet(-1, SystemClock.elapsedRealtime() - observationStarted)
                pieces.incrementAndGet()
            }
        } }
        try {
            // Require actual native output, not merely a queued preparation ticket. If a model
            // finishes too quickly, fail as incomplete instead of inventing cancellation proof.
            val observation = withTimeoutOrNull(observationBudget) {
                while (pieces.get() == 0 && !pending.isCompleted) delay(5)
                pieces.get() > 0 && activeRequest.get() != 0L && !pending.isCompleted && mapped(files) == true
            }
            val observed = observation == true
            row.put("activeNativeOutputObserved", observed)
                .put("observationWindowExpired", observation == null)
                .put("observationElapsedMillis", SystemClock.elapsedRealtime() - observationStarted)
                .put("firstPieceElapsedMillis", firstPieceElapsed.get().takeIf { it >= 0 } ?: JSONObject.NULL)
                .put("nativePiecesAtObservationEnd", pieces.get())
                .put("activeRequestAtObservationEnd", activeRequest.get())
                .put("pendingCompletedAtObservationEnd", pending.isCompleted)
                .put("pendingCancelledAtObservationEnd", pending.isCancelled)
                .put("modelMappedAtObservationEnd", mapped(files) ?: JSONObject.NULL)
            if (!observed) {
                row.put("status", "incomplete_no_active_decoding_window")
                if (pending.isCompleted) {
                    // A failed async request in a supervisor does not throw until awaited.
                    // Preserve its real outcome instead of labelling every absence of
                    // active output as a slow load/prefill or silently discarding errors.
                    try {
                        val answer = pending.await()
                        row.put("observationOutcome", "native_request_completed_before_home")
                            .put("completedAnswerCharacters", answer.length)
                    } catch (failure: Throwable) {
                        currentCoroutineContext().ensureActive()
                        row.put("observationOutcome", if (failure is CancellationException)
                            "native_request_cancelled_before_home" else "native_request_failed_before_home")
                            .put("completionFailureClass", failure.javaClass.simpleName)
                            .put("completionFailureMessage", failure.message?.take(300) ?: JSONObject.NULL)
                    }
                } else {
                    row.put("observationOutcome", if (observation == null && pieces.get() == 0)
                        "window_expired_waiting_for_first_native_piece" else "no_active_mapped_decoding_window")
                }
                return@supervisorScope false
            }
            row.put("observationOutcome", "active_native_piece_and_mapped_model_observed")
            val stoppedBefore = stopped.get()
            val requestBeforeHome = requestIds.get()
            val began = SystemClock.elapsedRealtime()
            assertTrue("Foreground owner must still exist before Home", requestOwnerCount() > 0)
            pressHome()
            awaitCondition(5_000) { stopped.get() > stoppedBefore && !focused.get() }
            row.put("hostStoppedAfterHome", true)
            withTimeout(8_000) { pending.join() }
            row.put("cancelledByHome", pending.isCancelled).put("activeAfterJoin", activeRequest.get())
            assertTrue("Home must cancel the actual owner, not just let the response finish", pending.isCancelled)
            assertEquals(0L, activeRequest.get())
            awaitCondition(8_000) { mapped(files) == false && activeRequest.get() == 0L }
            row.put("releaseAfterHomeMillis", SystemClock.elapsedRealtime() - began)
            assertQuiet(files, requestBeforeHome, 2_000)
            assertEquals(0, requestOwnerCount())
            row.put("status", "cancelled_and_released").put("modelMappedAfter", false)
                .put("noRestartInQuietWindow", true).put("requestIdBeforeHome", requestBeforeHome)
            true
        } finally {
            // If the native worker wedges, structured cancellation can exceed this budget;
            // the companion host watchdog is the hard bound and records an unverified run.
            pending.cancel()
            rows.put(row); save()
        }
    }

    private fun pressHome() {
        val down = SystemClock.uptimeMillis()
        val automation = instrumentation.uiAutomation
        assertTrue("System must accept Home down", automation.injectInputEvent(
            KeyEvent(down, down, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME, 0), true))
        assertTrue("System must accept Home up", automation.injectInputEvent(
            KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME, 0), true))
    }

    private fun returnHost(taskId: Int) {
        val task = app.getSystemService(ActivityManager::class.java).appTasks.singleOrNull { it.taskInfo?.taskId == taskId }
        checkNotNull(task) { "The diagnostic host task is no longer available" }.moveToFront()
    }
    private suspend fun awaitCondition(timeoutMillis: Long, condition: () -> Boolean) = withTimeout(timeoutMillis) {
        while (!condition()) delay(25)
    }
    private suspend fun assertQuiet(files: LocalModelFiles, expectedId: Long, duration: Long) {
        val until = SystemClock.elapsedRealtime() + duration
        while (SystemClock.elapsedRealtime() < until) {
            assertEquals("Stopped work must never issue another native request", expectedId, requestIds.get())
            assertEquals(0L, activeRequest.get())
            assertEquals("Released models must not reload without a new explicit action", false, mapped(files))
            delay(100)
        }
    }
    private fun atomicRuntimeField(name: String) = LocalVisionRuntime::class.java.getDeclaredField(name).apply {
        isAccessible = true
    }.get(LocalVisionRuntime) as AtomicLong
    private fun requestOwnerCount(): Int {
        val gate = LocalVisionRuntime::class.java.getDeclaredField("requests").apply { isAccessible = true }.get(LocalVisionRuntime)
        val lock = LocalAiRequestGate::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(gate)
        val owners = LocalAiRequestGate::class.java.getDeclaredField("owners").apply { isAccessible = true }
        return synchronized(lock) { (owners.get(gate) as Map<*, *>).size }
    }
    private fun mapped(files: LocalModelFiles): Boolean? = runCatching {
        val expected = setOf(fileIdentity(files.modelPath), fileIdentity(files.projectorPath))
        File("/proc/self/maps").useLines { lines -> homeModelMappings(expected, lines) { path ->
            runCatching { fileIdentity(path) }.getOrNull()
        } }
    }.getOrNull()
    private fun fileIdentity(path: String) = Os.stat(path).let { HomeModelFileIdentity(it.st_dev, it.st_ino) }
    private fun requireDiagnosticCondition(condition: Boolean, message: String) {
        if (!condition) {
            report.put("status", "incomplete_precondition").put("reason", message)
            save()
            fail("Incomplete diagnostic: $message")
        }
    }
    private fun save() {
        destination.parentFile?.mkdirs()
        val atomic = AtomicFile(destination); val output = atomic.startWrite()
        try { output.write(report.toString(2).toByteArray(Charsets.UTF_8)); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "LOCAL_AI_HOME ${report.optString("status")} cases=${rows.length()}\n") })
    }
    private fun syntheticPhoto(): ByteArray {
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bitmap).apply { drawColor(Color.WHITE); drawRect(80f, 80f, 432f, 432f, Paint().apply { color = Color.RED }) }
            ByteArrayOutputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray() }
        } finally { bitmap.recycle() }
    }

    companion object {
        private const val RUN_BUDGET_MILLIS = 150_000L
        private const val TEXT_ACTIVE_WINDOW_MILLIS = 20_000L
        private const val PHOTO_ACTIVE_WINDOW_MILLIS = 60_000L
    }
}

internal data class HomeModelFileIdentity(val device: Long, val inode: Long)

/** Match actual files, not /data/data versus /data/user/0 spellings. No dev_t bit encoding. */
internal fun homeModelMappings(expected: Set<HomeModelFileIdentity>, lines: Sequence<String>,
                              stat: (String) -> HomeModelFileIdentity?): Boolean? {
    var seen = false
    var unknown = false
    val whitespace = Regex("\\s+")
    for (line in lines) {
        seen = true
        val fields = line.trim().split(whitespace, limit = 6)
        val inode = fields.getOrNull(4)?.toLongOrNull() ?: return null
        if (expected.none { it.inode == inode }) continue
        val path = fields.getOrNull(5)
        val actual = path?.takeIf { it.startsWith("/") }?.let(stat)
        if (actual == null) unknown = true
        else if (actual in expected) return true
    }
    return if (!seen || unknown) null else false
}
