package com.plasticbuild.ripple

import android.Manifest
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.BuildConfig
import com.plasticbuild.ripple.ui.LocalAiSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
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
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/** Actual Settings controls, managers, verified private storage and foreground
 * service on a synthetic emulator. Only the catalog file contents and HTTPS
 * transport are replaced by bounded deterministic fixtures; no inference runs.
 * Opt in with -e backgroundModelDownloads true and grant notification permission
 * before starting instrumentation on Android 13+.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class BackgroundModelDownloadInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation
    private val notices get() = app.getSystemService(NotificationManager::class.java)
    private val power get() = app.getSystemService(PowerManager::class.java)
    private val report = JSONObject().put("passed", false)
    private val stages = JSONArray()
    private val samples = CopyOnWriteArrayList<JSONObject>()
    private val ownedJobs = CopyOnWriteArrayList<Job>()
    private val observations = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var originalPreferences: Map<String, *> = emptyMap<String, Any>()
    private var prepared = false
    private var source: ActivityScenario<ComponentActivity>? = null
    private var host: ComponentActivity? = null
    private var screen by mutableStateOf("menu")
    private lateinit var fixtureDirectory: File
    private lateinit var local: TransferFixture
    private lateinit var speech: TransferFixture
    private val localProfile get() = LocalModelCatalog.smallestProfile
    private val speechProfile get() = requireNotNull(WhisperModelCatalog.profile("tiny"))

    @Before fun prepareBoundedActualManagerDownloads() {
        assumeTrue("Pass -e backgroundModelDownloads true on the leased synthetic AVD",
            InstrumentationRegistry.getArguments().getString("backgroundModelDownloads") == "true")
        assertEquals("This test may lock only the synthetic emulator", "1", shell("getprop ro.kernel.qemu").trim())
        assertTrue("Transient storage fixtures are available only in the debug test candidate", BuildConfig.DEBUG)
        assertFalse("Use the synthetic AVD without a secure PIN", app.getSystemService(KeyguardManager::class.java).isKeyguardSecure)
        assertTrue("Grant POST_NOTIFICATIONS before instrumentation to verify the real foreground notification",
            Build.VERSION.SDK_INT < 33 || app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        assertFalse("Do not interrupt a previously approved model download", ModelDownloadWork.hasWork())
        assertTrue("Do not replace a persisted model-download approval", ModelDownloadRequests(app.noBackupFilesDir).read().isEmpty())
        assertFalse(LocalModelManager.status.value.phase in setOf(LocalModelPhase.DOWNLOADING, LocalModelPhase.VERIFYING))
        assertFalse(WhisperModelDownloads.status.value.busy)
        originalPreferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
        prepared = true
        stopAndJoinManagers()
        // A fresh storage fixture must also replace the previous completed owner.
        // Select Fast through the real manager from a different valid preference.
        assertTrue(app.getSharedPreferences("circle_custom", 0).edit()
            .putString("local_ai_model_profile", LocalModelCatalog.quality.id)
            .putBoolean("local_ai_fusion", false).putBoolean("chat_history_saving", false).commit())
        fixtureDirectory = File(app.cacheDir, "background-model-${UUID.randomUUID()}").apply { assertTrue(mkdirs()) }
        local = TransferFixture(File(fixtureDirectory, "local"), localProfile.files.map { it.name }, 256 * 1024, "local")
        speech = TransferFixture(File(fixtureDirectory, "speech"), listOf(speechProfile.fileName), 512 * 1024, "speech")
        LocalModelManager.configureDownloadFixture(localProfile.id, local.storage)
        WhisperModelDownloads.configureDownloadFixture(speechProfile.id, speech.storage)
        runBlocking { withTimeout(10_000) { LocalModelManager.selectProfile(app, localProfile.id).join() } }
        val reset = LocalModelManager.status.value
        val localBeforeUi = local.evidence()
        val speechBeforeUi = speech.evidence()
        report.put("fixtureReset", JSONObject().put("actualModelSelection", true)
            .put("selectedProfile", LocalModelManager.selectedProfile(app).id).put("statusProfile", reset.profileId)
            .put("phase", reset.phase.name).put("bytes", reset.downloadedBytes).put("total", reset.totalBytes)
            .put("localPrivateBytes", local.storage.downloaded()).put("localVerifiedMarker", local.directory.resolve("installed.txt").exists())
            .put("speechPrivateBytes", speech.storage.downloaded()).put("speechVerifiedMarker", speech.directory.resolve("installed.txt").exists())
            .put("modelWorkActive", ModelDownloadWork.hasWork()).put("foregroundService", serviceForeground())
            .put("foregroundNotice", foregroundNotice() != null).put("persistedApprovals", ModelDownloadRequests(app.noBackupFilesDir).read().size)
            .put("localTransportBeforeUi", localBeforeUi).put("speechTransportBeforeUi", speechBeforeUi))
        assertEquals(localProfile.id, LocalModelManager.selectedProfile(app).id)
        assertEquals(localProfile.id, reset.profileId)
        assertEquals(LocalModelPhase.IDLE, reset.phase)
        assertEquals(0L, reset.downloadedBytes)
        assertEquals(local.storage.totalBytes, reset.totalBytes)
        listOf(local, speech).forEach { transfer ->
            assertFalse(transfer.storage.installed())
            assertFalse(transfer.directory.resolve("installed.txt").exists())
            assertEquals(0L, transfer.storage.downloaded())
        }
        listOf(localBeforeUi, speechBeforeUi).forEach { transport ->
            assertEquals(0, transport.getJSONArray("requests").length())
            assertEquals(0L, transport.getLong("actualTransportBytesRead"))
        }
        assertFalse(ModelDownloadWork.hasWork())
        assertFalse(serviceForeground())
        assertNull(foregroundNotice())
        assertTrue(ModelDownloadRequests(app.noBackupFilesDir).read().isEmpty())
        observations.launch { LocalModelManager.status.collect { state ->
            samples += JSONObject().put("kind", "LOCAL_AI").put("phase", state.phase.name)
                .put("profile", state.profileId).put("bytes", state.downloadedBytes).put("total", state.totalBytes).put("uptimeMs", SystemClock.uptimeMillis())
        } }
        observations.launch { WhisperModelDownloads.status.collect { state ->
            samples += JSONObject().put("kind", "SPEECH").put("phase", state.phase.name)
                .put("profile", state.profileId).put("bytes", state.downloadedBytes).put("total", state.totalBytes).put("uptimeMs", SystemClock.uptimeMillis())
        } }
        report.put("testSeam", "DEBUG-only per-manager transient private storage and injected throttled HTTPS HttpURLConnection; actual Settings Download controls, manager jobs/status, storage readloop/Range/SHA/marker, FGS notification and Pause run unchanged")
            .put("fixtureBytesPerKind", 512 * 1024).put("networkContacted", false).put("modelInferenceRun", false)
            .put("persistedSyntheticApprovals", false).put("stages", stages)
    }

    @After fun restoreAwakeEmulatorAndPrivateFixtures() {
        if (!prepared) { observations.cancel(); return }
        try {
            wake()
            closeHost()
            stopAndJoinManagers()
            observations.cancel()
            report.put("selector", testName.methodName).put("progressSamples", JSONArray(samples.toList()))
            if (::local.isInitialized) report.put("localTransport", local.evidence())
            if (::speech.isInitialized) report.put("speechTransport", speech.evidence())
            File(app.getExternalFilesDir(null), "ripple128-background-download-${testName.methodName}.json").writeText(report.toString(2))
            File(app.getExternalFilesDir(null), "ripple128-background-download-${testName.methodName}-service.txt")
                .writeText(shell("dumpsys activity services ${app.packageName}"))
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "BACKGROUND_MODEL_DOWNLOAD $report\n") })
        } finally {
            try {
                LocalModelManager.configureDownloadFixture(null, null)
                WhisperModelDownloads.configureDownloadFixture(null, null)
                if (::local.isInitialized) local.delete()
                if (::speech.isInitialized) speech.delete()
                if (::fixtureDirectory.isInitialized) assertTrue(fixtureDirectory.delete())
            } finally {
                notices.cancel(ModelDownloadService.PAUSED_NOTICE)
                val edit = app.getSharedPreferences("circle_custom", 0).edit().clear()
                originalPreferences.forEach { (key, value) -> putValue(edit, key, value) }
                assertTrue(edit.commit())
            }
        }
    }

    @Test fun localAiSettingsDownloadContinuesAfterHomeTaskRemovalAndScreenLockToVerifiedFiles() {
        runBackgroundCompletion(ModelDownloadKind.LOCAL_AI, local)
    }

    @Test fun whisperSettingsDownloadContinuesAfterHomeTaskRemovalAndScreenLockToVerifiedFiles() {
        runBackgroundCompletion(ModelDownloadKind.SPEECH, speech)
    }

    private fun runBackgroundCompletion(kind: ModelDownloadKind, transfer: TransferFixture) {
        report.put("requestedKind", kind.name)
        launchSettings(kind)
        startFromActualSettings(kind, resume = false)
        verifyProgress(kind, transfer, 64 * 1024L, "settings-visible")
        leaveModelSettings(kind)
        verifyProgress(kind, transfer, 64 * 1024L, "model-settings-dismissed")
        pressRealHome()
        verifyProgress(kind, transfer, 64 * 1024L, "after-home")
        removeSettingsTask()
        verifyProgress(kind, transfer, 64 * 1024L, "after-task-removal")
        lock()
        verifyProgress(kind, transfer, 64 * 1024L, "screen-off")
        assertFalse(power.isInteractive)
        transfer.grantAll()
        await(15_000, "The real manager finishes and verifies while the physical display is off") { ready(kind) && transfer.storage.installed() }
        assertFalse("The screen must remain off through actual verified completion", power.isInteractive)
        verifyInstalled(kind, transfer)
        awaitForegroundStopped()
        assertTrue(ModelDownloadRequests(app.noBackupFilesDir).read().isEmpty())
        report.put("completedWhileScreenOff", true).put("passed", true)
    }

    @Test fun notificationPauseStopsBothManagersKeepsPartialFilesAndSettingsResumeUsesVerifiedRanges() {
        report.put("requestedKinds", JSONArray(ModelDownloadKind.entries.map { it.name }))
        launchSettings(ModelDownloadKind.LOCAL_AI)
        startFromActualSettings(ModelDownloadKind.LOCAL_AI, resume = false)
        verifyProgress(ModelDownloadKind.LOCAL_AI, local, 64 * 1024L, "local-start")
        closeHost()
        launchSettings(ModelDownloadKind.SPEECH)
        startFromActualSettings(ModelDownloadKind.SPEECH, resume = false)
        verifyProgress(ModelDownloadKind.SPEECH, speech, 64 * 1024L, "speech-start")
        assertEquals(setOf(ModelDownloadKind.LOCAL_AI, ModelDownloadKind.SPEECH), ModelDownloadWork.activeKinds())
        pressRealHome()
        lock()
        verifyProgress(ModelDownloadKind.LOCAL_AI, local, 64 * 1024L, "both-active-screen-off-local")
        verifyProgress(ModelDownloadKind.SPEECH, speech, 64 * 1024L, "both-active-screen-off-speech")
        val notice = requireNotNull(foregroundNotice())
        assertEquals("Downloading Ripple models", notice.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        val pause = notice.notification.actions.single { it.title.toString() == "Pause" }
        val pausedAt = SystemClock.uptimeMillis()
        pause.actionIntent.send() // Invoke the real notification PendingIntent; no manager pause seam.
        await(8_000, "The notification Pause stops both actual transfer owners") {
            ModelDownloadWork.activeKinds().isEmpty() && !localBusy() &&
                WhisperModelDownloads.status.value.phase == WhisperDownloadPhase.PAUSED && ownedJobs.all { it.isCompleted }
        }
        awaitForegroundStopped()
        assertFalse(local.storage.installed()); assertFalse(speech.storage.installed())
        assertFalse(local.directory.resolve("installed.txt").exists()); assertFalse(speech.directory.resolve("installed.txt").exists())
        val localPartial = local.storage.downloaded()
        val speechPartial = speech.storage.downloaded()
        assertTrue(localPartial in 1L until local.storage.totalBytes)
        assertTrue(speechPartial in 1L until speech.storage.totalBytes)
        SystemClock.sleep(750)
        assertEquals("Paused Local AI bytes cannot advance", localPartial, local.storage.downloaded())
        assertEquals("Paused speech bytes cannot advance", speechPartial, speech.storage.downloaded())
        assertTrue("Pause disconnects the real owner-bound local transport", local.disconnections.get() > 0)
        assertTrue("Pause disconnects the real owner-bound speech transport", speech.disconnections.get() > 0)
        assertTrue(ModelDownloadRequests(app.noBackupFilesDir).read().isEmpty())
        stages.put(JSONObject().put("label", "notification-paused-both").put("pauseToStoppedMs", SystemClock.uptimeMillis() - pausedAt)
            .put("localPartialBytes", localPartial).put("speechPartialBytes", speechPartial)
            .put("stablePartialObservationMs", 750).put("foregroundServiceStopped", true)
            .put("screenRemainedOff", !power.isInteractive).put("noVerifiedMarkers", true))
        wake()
        closeHost()
        launchSettings(ModelDownloadKind.LOCAL_AI)
        startFromActualSettings(ModelDownloadKind.LOCAL_AI, resume = true)
        closeHost()
        launchSettings(ModelDownloadKind.SPEECH)
        startFromActualSettings(ModelDownloadKind.SPEECH, resume = true)
        local.grantAll(); speech.grantAll()
        await(15_000, "Both real managers resume their partial files and verify the completed content") {
            ready(ModelDownloadKind.LOCAL_AI) && ready(ModelDownloadKind.SPEECH) && local.storage.installed() && speech.storage.installed()
        }
        assertTrue("Local AI resume must request the actual partial-file Range", local.requestedOffsets.contains(localPartial))
        assertTrue("Speech resume must request the actual partial-file Range", speech.requestedOffsets.contains(speechPartial))
        verifyInstalled(ModelDownloadKind.LOCAL_AI, local)
        verifyInstalled(ModelDownloadKind.SPEECH, speech)
        awaitForegroundStopped()
        report.put("notificationPauseHonored", true).put("actualSettingsResumeUsedRanges", true).put("passed", true)
    }

    private fun launchSettings(kind: ModelDownloadKind) {
        wake()
        closeHost()
        screen = "menu"
        source = ActivityScenario.launch<ComponentActivity>(Intent(app, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)).also { scenario ->
            scenario.onActivity { activity ->
                host = activity
                activity.setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        Text("SYNTHETIC MODEL SETTINGS HOST")
                        if (screen == "local") {
                            TextButton(onClick = { screen = "menu" }) { Text("Leave model settings") }
                            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { LocalAiSettings() }
                        } else {
                            TextButton(onClick = { screen = "local" }) { Text("Local AI model settings") }
                            TextButton(onClick = { screen = "speech" }) { Text("Speech model settings") }
                        }
                        if (screen == "speech") WhisperModelSettingsDialog { screen = "menu" }
                    }
                } } }
            }
        }
        compose.onNodeWithText(if (kind == ModelDownloadKind.LOCAL_AI) "Local AI model settings" else "Speech model settings").performClick()
    }

    private fun startFromActualSettings(kind: ModelDownloadKind, resume: Boolean) {
        val button = if (kind == ModelDownloadKind.LOCAL_AI) {
            val text = if (resume) "Resume ${localProfile.title} download" else "Download ${localProfile.title} · ${localProfile.megabytes} MB"
            compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText(text)
        } else {
            val row = hasAnyAncestor(hasAnyDescendant(hasText(speechProfile.title)) and
                !hasAnyDescendant(hasText(WhisperModelCatalog.bundled.title)))
            val matcher = hasText(if (resume) "Resume" else "Download") and hasClickAction() and row
            compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
            compose.onNode(matcher)
        }
        button.performScrollTo().assertIsDisplayed().performClick()
        await(8_000, "The actual Settings action starts the requested production download owner") {
            kind in ModelDownloadWork.activeKinds() && activeJob(kind)?.isActive == true
        }
        activeJob(kind)?.let(ownedJobs::add)
        assertTrue("Transient fixtures cannot persist a catalog download approval", ModelDownloadRequests(app.noBackupFilesDir).read().isEmpty())
        stages.put(JSONObject().put("label", if (resume) "settings-resume" else "settings-download")
            .put("kind", kind.name).put("actualProductionSettingsControl", true).put("uptimeMs", SystemClock.uptimeMillis()))
    }

    private fun leaveModelSettings(kind: ModelDownloadKind) {
        if (kind == ModelDownloadKind.LOCAL_AI) compose.onNodeWithText("Leave model settings").performClick()
        else compose.onNodeWithContentDescription("Close speech models").performClick()
        compose.onNodeWithText("Local AI model settings").assertIsDisplayed()
        report.put("settingsCompositionDismissed", true)
    }

    private fun verifyProgress(kind: ModelDownloadKind, transfer: TransferFixture, additional: Long, label: String) {
        val before = progress(kind)
        val target = transfer.grant(additional)
        await(8_000, "Actual private-file bytes and production manager progress advance on $label") {
            transfer.storage.downloaded() >= target && progress(kind) > before && !ready(kind)
        }
        val kinds = ModelDownloadWork.activeKinds()
        val bytes = (if (ModelDownloadKind.LOCAL_AI in kinds) LocalModelManager.status.value.downloadedBytes else 0L) +
            (if (ModelDownloadKind.SPEECH in kinds) WhisperModelDownloads.status.value.downloadedBytes else 0L)
        val total = (if (ModelDownloadKind.LOCAL_AI in kinds) LocalModelManager.status.value.totalBytes else 0L) +
            (if (ModelDownloadKind.SPEECH in kinds) WhisperModelDownloads.status.value.totalBytes else 0L)
        val expectedNoticeProgress = (bytes.toDouble() / total * 1000).toInt()
        assertTrue(expectedNoticeProgress > 0)
        await(5_000, "The Android-owned foreground notification shows the actual manager transfer progress") {
            foregroundNotice()?.notification?.extras?.getInt(Notification.EXTRA_PROGRESS, 0)?.let { it >= expectedNoticeProgress } == true
        }
        val notice = requireNotNull(foregroundNotice())
        assertTrue(notice.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
        assertTrue(notice.notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(ModelDownloadService.CHANNEL, notice.notification.channelId)
        assertEquals(1000, notice.notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertTrue(notice.notification.actions.any { it.title.toString() == "Pause" })
        assertTrue("Android reports the real download Service in foreground", serviceForeground())
        val stateBytes = progress(kind)
        val physicalBytes = transfer.storage.downloaded()
        assertTrue(stateBytes > before && stateBytes <= physicalBytes)
        assertTrue(kind in ModelDownloadWork.activeKinds())
        stages.put(JSONObject().put("label", label).put("kind", kind.name).put("beforeManagerBytes", before)
            .put("actualManagerBytes", stateBytes).put("actualPrivateFileBytes", physicalBytes)
            .put("notificationProgress", notice.notification.extras.getInt(Notification.EXTRA_PROGRESS))
            .put("notificationProgressMax", notice.notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
            .put("notificationTitle", notice.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            .put("foregroundService", true).put("interactive", power.isInteractive).put("uptimeMs", SystemClock.uptimeMillis()))
        if (power.isInteractive) screenshot(label)
    }

    private fun verifyInstalled(kind: ModelDownloadKind, transfer: TransferFixture) {
        val installed = JSONArray()
        transfer.specs.forEachIndexed { index, spec ->
            val target = transfer.storage.path(spec)
            assertArrayEquals("The actual installed file must match the independent synthetic source bytes", transfer.contents[index], target.readBytes())
            assertEquals(spec.sha256, sha256(target.readBytes()))
            assertFalse(File(target.path + ".part").exists())
            installed.put(JSONObject().put("name", target.name).put("bytes", target.length()).put("sha256", sha256(target.readBytes())))
        }
        assertTrue(transfer.storage.installed())
        assertTrue(transfer.directory.resolve("installed.txt").isFile)
        assertEquals(transfer.storage.totalBytes, progress(kind))
        // StateFlow may conflate a short VERIFYING phase; independent bytes,
        // SHA-256 and the production installed marker prove the result itself.
        val verifyingObserved = samples.any { it.optString("kind") == kind.name && it.optString("phase") == "VERIFYING" }
        stages.put(JSONObject().put("label", "verified-install").put("kind", kind.name).put("files", installed)
            .put("privateVerifiedMarker", true).put("actualManagerReady", ready(kind)).put("verifyingPhaseObserved", verifyingObserved)
            .put("interactive", power.isInteractive))
    }

    private fun pressRealHome() {
        assertEquals(Lifecycle.State.RESUMED, source?.state)
        shell("input keyevent KEYCODE_HOME")
        await(5_000, "A real Android Home key leaves the resumed Settings Activity") { source?.state != Lifecycle.State.RESUMED }
        val home = shell("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME").trim()
        val activities = shell("dumpsys activity activities")
        val resumed = activities.lineSequence().filter { it.contains("mResumedActivity:") || it.contains("topResumedActivity=") }.joinToString("\n")
        assertTrue("Home must expose an actual launcher Activity: $resumed", home.lineSequence().last().substringBefore('/') in resumed)
        stages.put(JSONObject().put("label", "real-home").put("resolvedHome", home).put("resumedActivity", resumed))
    }

    private fun removeSettingsTask() {
        onMain { requireNotNull(host).finishAndRemoveTask() }
        await(5_000, "The Settings fixture task is actually removed") { source?.state == Lifecycle.State.DESTROYED }
        source?.close(); source = null; host = null
        report.put("settingsTaskRemoved", true)
    }

    private fun closeHost() {
        source?.close(); source = null; host = null
    }

    private fun lock() {
        shell("input keyevent 223")
        await(8_000, "The physical emulator display is off") { !power.isInteractive }
        stages.put(JSONObject().put("label", "physical-screen-off").put("interactive", false))
    }

    private fun wake() {
        shell("input keyevent 224")
        shell("wm dismiss-keyguard")
        await(8_000, "The synthetic emulator is awake and unlocked") {
            power.isInteractive && !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        }
    }

    private fun foregroundNotice(): StatusBarNotification? = notices.activeNotifications.singleOrNull {
        it.id == ModelDownloadService.NOTICE && it.packageName == app.packageName
    }

    @Suppress("DEPRECATION")
    private fun serviceForeground(): Boolean = app.getSystemService(ActivityManager::class.java).getRunningServices(100)
        .any { it.service.className == ModelDownloadService::class.java.name && it.foreground }

    private fun awaitForegroundStopped() {
        await(8_000, "Completed or paused work removes its actual foreground service and ongoing notification") {
            !ModelDownloadWork.hasWork() && !serviceForeground() && foregroundNotice() == null
        }
    }

    private fun localBusy() = LocalModelManager.status.value.phase in setOf(LocalModelPhase.DOWNLOADING, LocalModelPhase.VERIFYING)
    private fun ready(kind: ModelDownloadKind) = if (kind == ModelDownloadKind.LOCAL_AI)
        LocalModelManager.status.value.phase == LocalModelPhase.READY else WhisperModelDownloads.status.value.phase == WhisperDownloadPhase.READY
    private fun progress(kind: ModelDownloadKind) = if (kind == ModelDownloadKind.LOCAL_AI)
        LocalModelManager.status.value.downloadedBytes else WhisperModelDownloads.status.value.downloadedBytes

    private fun activeJob(kind: ModelDownloadKind): Job? {
        val owner: Any = if (kind == ModelDownloadKind.LOCAL_AI) LocalModelManager else WhisperModelDownloads
        return owner.javaClass.getDeclaredField("active").apply { isAccessible = true }.get(owner) as? Job
    }

    private fun stopAndJoinManagers() {
        val jobs = ModelDownloadKind.entries.mapNotNull(::activeJob) + ownedJobs.toList()
        LocalModelManager.cancel(); WhisperModelDownloads.pause()
        runBlocking { withTimeout(10_000) { jobs.distinct().forEach { it.join() } } }
        awaitForegroundStopped()
    }

    private fun screenshot(label: String) {
        val bitmap = requireNotNull(automation.takeScreenshot())
        try {
            File(app.getExternalFilesDir(null), "ripple128-background-download-${testName.methodName}-$label.png").outputStream()
                .use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
        .use { it.bufferedReader().readText() }

    private fun await(timeoutMs: Long, message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20)
        assertTrue(message, condition())
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    private fun putValue(edit: SharedPreferences.Editor, key: String, value: Any?) {
        when (value) {
            is Boolean -> edit.putBoolean(key, value)
            is String -> edit.putString(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private inner class TransferFixture(val directory: File, names: List<String>, bytesPerFile: Int, label: String) {
        val contents = names.mapIndexed { file, _ -> ByteArray(bytesPerFile) { index -> ((index * 31 + file * 79 + label.length * 11) and 255).toByte() } }
        val specs = names.mapIndexed { index, name -> LocalModelFile(name, bytesPerFile.toLong(), sha256(contents[index]), "https://ripple-fixture.invalid/$label/$name") }
        private val monitor = Object()
        private var granted = 0L
        private var read = 0L
        val requestedOffsets = CopyOnWriteArrayList<Long>()
        val disconnections = java.util.concurrent.atomic.AtomicInteger()
        private val requests = CopyOnWriteArrayList<JSONObject>()
        private val live = CopyOnWriteArrayList<ControlledConnection>()
        val storage = LocalModelStorage(directory, specs, "synthetic-background-$label", 0L) { url ->
            val index = specs.indexOfFirst { it.name == url.path.substringAfterLast('/') }
            check(index >= 0) { "The fixture must never contact a non-fixture catalog URL" }
            ControlledConnection(url, contents[index]).also(live::add)
        }

        fun grant(bytes: Long): Long = synchronized(monitor) { granted += bytes; monitor.notifyAll(); granted }
        fun grantAll() = synchronized(monitor) { granted = Long.MAX_VALUE; monitor.notifyAll() }
        fun evidence() = JSONObject().put("requests", JSONArray(requests.toList())).put("actualTransportBytesRead", synchronized(monitor) { read })
            .put("disconnectCalls", disconnections.get()).put("independentExpectedFiles", JSONArray(specs.map { JSONObject()
                .put("name", it.name).put("bytes", it.size).put("sha256", it.sha256) }))
        fun delete() { live.forEach { it.disconnect() }; storage.delete(); if (directory.exists()) assertTrue(directory.delete()) }

        private inner class ControlledConnection(url: URL, private val data: ByteArray) : HttpURLConnection(url) {
            private val closed = AtomicBoolean()
            private var announced = false
            private val offset get() = getRequestProperty("Range")?.let { range ->
                Regex("bytes=(\\d+)-").matchEntire(range)?.groupValues?.get(1)?.toInt()
                    ?: throw IOException("Unexpected actual Range request: $range")
            } ?: 0
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() {
                if (closed.compareAndSet(false, true)) disconnections.incrementAndGet()
                synchronized(monitor) { monitor.notifyAll() }
            }
            override fun getResponseCode(): Int {
                if (!announced) {
                    announced = true
                    requestedOffsets += offset.toLong()
                    requests += JSONObject().put("url", url.toString()).put("range", getRequestProperty("Range") ?: JSONObject.NULL)
                        .put("offset", offset).put("httpsOnly", url.protocol == "https").put("uptimeMs", SystemClock.uptimeMillis())
                }
                return if (offset == 0) 200 else 206
            }
            override fun getContentLengthLong() = data.size.toLong() - offset
            override fun getHeaderField(name: String?): String? = if (name.equals("Content-Range", true) && offset > 0)
                "bytes $offset-${data.size - 1}/${data.size}" else null
            override fun getInputStream(): InputStream = object : InputStream() {
                private var position = offset
                override fun read(): Int { val byte = ByteArray(1); return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255 }
                override fun read(buffer: ByteArray, start: Int, length: Int): Int {
                    if (position >= data.size) return -1
                    val count = synchronized(monitor) {
                        while (!closed.get() && this@TransferFixture.read >= granted) monitor.wait(50)
                        if (closed.get()) throw IOException("Synthetic HTTPS transport disconnected by its actual owner")
                        min(min(length, 8192), min(data.size - position, (granted - this@TransferFixture.read).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
                            .also { this@TransferFixture.read += it }
                    }
                    SystemClock.sleep(20)
                    if (closed.get()) throw IOException("Synthetic HTTPS transport closed during a bounded read")
                    data.copyInto(buffer, start, position, position + count)
                    position += count
                    return count
                }
                override fun close() = disconnect()
            }
        }
    }
}
