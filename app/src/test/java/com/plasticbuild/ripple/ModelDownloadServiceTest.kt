package com.plasticbuild.ripple

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.Context
import android.content.ContextWrapper
import android.content.ComponentName
import android.content.pm.ServiceInfo
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.android.controller.ServiceController
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ModelDownloadServiceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ServiceController<ModelDownloadService>>()
    private val approvals get() = ModelDownloadRequests(app.noBackupFilesDir)
    @Before fun reset() { app.noBackupFilesDir.mkdirs(); ModelDownloadWork.pauseAll(app) }
    @After fun clean() {
        ModelDownloadWork.pauseAll(app)
        controllers.reversed().forEach { it.destroy() }
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun request(kind: ModelDownloadKind, profile: String, at: Long = System.currentTimeMillis()) =
        ModelDownloadRequest(UUID.randomUUID().toString(), kind, profile, at)
    private fun service() = Robolectric.buildService(ModelDownloadService::class.java).create()
        .also(controllers::add).get()
    private fun work(kind: ModelDownloadKind, profile: String, persistent: Boolean = true): Pair<ModelDownloadWork.Lease, kotlinx.coroutines.CompletableJob> {
        val lease = ModelDownloadWork.begin(app, kind, profile, persistent)
        return lease to Job().also { lease.bind(it) }
    }

    @Test fun approvalsSurviveStoreRecreationAndCanceledTokenCannotRemoveReplacement() {
        val directory = temporary.newFolder()
        val store = ModelDownloadRequests(directory)
        val old = request(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4")
        val replacement = request(ModelDownloadKind.LOCAL_AI, ModelDownloadRequest.ALL_LOCAL)
        val speech = request(ModelDownloadKind.SPEECH, "tiny")
        store.put(old); store.put(speech); store.put(replacement)
        ModelDownloadRequests(directory).remove(old.kind, old.id)
        assertEquals(setOf(replacement, speech), ModelDownloadRequests(directory).read().toSet())
        store.remove(speech.kind)
        assertEquals(listOf(replacement), store.read())
        store.remove(replacement.kind)
        assertTrue(ModelDownloadRequests(directory).read().isEmpty())
        assertFalse(File(directory, "model-download-requests.json").exists())
    }

    @Test fun unknownBundledExpiredAndFutureApprovalsCannotResume() {
        val now = System.currentTimeMillis()
        assertFalse(request(ModelDownloadKind.LOCAL_AI, "../unknown").valid(now))
        assertFalse(request(ModelDownloadKind.SPEECH, "tiny.en").valid(now))
        assertFalse(request(ModelDownloadKind.SPEECH, "tiny", now - ModelDownloadWork.LIMIT_MILLIS).valid(now))
        assertFalse(request(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4", now + 1).valid(now))
        assertTrue(request(ModelDownloadKind.LOCAL_AI, "max_quality", now).valid(now))
        assertTrue(request(ModelDownloadKind.LOCAL_AI, "ultra_quality", now).valid(now))
        assertFalse("Retired Smol approval must not redirect to a new model", request(ModelDownloadKind.LOCAL_AI, "fast", now).valid(now))
        assertFalse("The previous bulk bundle did not approve the newly required 3B pack", request(ModelDownloadKind.LOCAL_AI, "all_standard", now).valid(now))
        assertTrue(request(ModelDownloadKind.LOCAL_AI, ModelDownloadRequest.ALL_LOCAL, now).valid(now))
    }

    @Test fun retiredIndividualAndBulkApprovalsCannotRestoreAnyTransfer() {
        for (retired in listOf("fast", "all_standard")) {
            approvals.put(request(ModelDownloadKind.LOCAL_AI, retired))
            assertTrue(approvals.read().isEmpty())
            assertEquals(Service.START_NOT_STICKY, service().onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1))
            assertFalse(ModelDownloadWork.hasWork())
            assertTrue(ModelDownloadWork.activeKinds().isEmpty())
        }
    }

    @Test fun newlyApprovedBulkQueueNamesExactlyTwoRequiredDefaultPacks() = runBlocking {
        assertEquals(listOf("quality", "bonsai2_4b_q2"), LocalModelManager.standardProfiles.map { it.id })
        val queue = LocalModelManager.downloadAll(app)
        try {
            assertEquals(2, LocalModelManager.downloadPlan.value.total)
            assertEquals(LocalModelManager.standardProfiles.sumOf { it.totalBytes }, LocalModelManager.downloadPlan.value.totalBytes)
            assertEquals(ModelDownloadRequest.ALL_LOCAL, approvals.read().single().profile)
            assertTrue(LocalModelManager.standardProfiles.all { LocalModelCatalog.defaultModel(it) })
        } finally { LocalModelManager.pauseAll(); queue.join() }
    }

    @Test fun corruptApprovalFileDoesNotStartAnyModelWork() {
        File(app.noBackupFilesDir, "model-download-requests.json").writeText("{broken")
        val service = service()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1))
        assertFalse(ModelDownloadWork.hasWork())
        assertTrue(approvals.read().isEmpty())
    }

    @Test fun foregroundOwnerReadiesBothTransfersAndTaskRemovalDoesNotPauseThem() = runBlocking {
        val (local, localJob) = work(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4")
        val (speech, speechJob) = work(ModelDownloadKind.SPEECH, "tiny")
        assertFalse(local.ready.isCompleted)
        assertFalse(speech.ready.isCompleted)
        val service = service()
        assertEquals(Service.START_REDELIVER_INTENT, service.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1))
        local.awaitReady(); speech.awaitReady()
        service.onTaskRemoved(Intent(app, ModelDownloadService::class.java))
        assertTrue(localJob.isActive); assertTrue(speechJob.isActive)
        assertEquals(2, approvals.read().size)
        val notification = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(ModelDownloadService.NOTICE)
        assertNotNull(notification)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Pause", notification.actions.single().title.toString())
        assertTrue(ReflectionHelpers.getField<PowerManager.WakeLock>(service, "wakeLock").isHeld)
    }

    @Test fun notificationPauseRevokesBothPlansAndLeavesNoRedeliverableWork() {
        val (_, local) = work(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4")
        val (_, speech) = work(ModelDownloadKind.SPEECH, "tiny")
        val service = service()
        service.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1)
        service.onStartCommand(Intent(app, ModelDownloadService::class.java).setAction(ModelDownloadService.PAUSE), 0, 2)
        assertTrue(local.isCancelled); assertTrue(speech.isCancelled)
        assertFalse(ModelDownloadWork.hasWork())
        assertTrue(approvals.read().isEmpty())
        assertNull(ReflectionHelpers.getField<PowerManager.WakeLock?>(service, "wakeLock"))
        val paused = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(ModelDownloadService.PAUSED_NOTICE)
        assertTrue(paused.extras.getString(Notification.EXTRA_TEXT)!!.contains("paused"))
        assertTrue(paused.flags and Notification.FLAG_ONGOING_EVENT == 0)
    }

    @Test fun androidTimeoutPausesInsteadOfPublishingCompletedModels() {
        val (_, local) = work(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4")
        val (_, speech) = work(ModelDownloadKind.SPEECH, "tiny")
        val service = service()
        service.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1)
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(local.isCancelled); assertTrue(speech.isCancelled)
        assertTrue(approvals.read().isEmpty())
        assertFalse(ModelDownloadWork.hasWork())
        val paused = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(ModelDownloadService.PAUSED_NOTICE)
        assertTrue(paused.extras.getString(Notification.EXTRA_TEXT)!!.contains("time limit"))
    }

    @Test fun finishingOldTransferCannotEraseNewQueueApproval() {
        val (_, old) = work(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4")
        val (replacement, current) = work(ModelDownloadKind.LOCAL_AI, ModelDownloadRequest.ALL_LOCAL)
        old.complete()
        assertEquals(listOf(replacement.request), approvals.read())
        assertTrue(current.isActive)
        current.complete()
        assertTrue(approvals.read().isEmpty())
    }

    @Test fun foregroundStartFailureIsAnErrorStateAndCannotLeaveAnApprovedDownload() = runBlocking {
        val denied = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent): ComponentName? = throw SecurityException("Synthetic foreground start denial")
        }
        LocalModelManager.downloadPack(denied, "qwen35_2b_q4").join()
        assertEquals(LocalModelPhase.ERROR, LocalModelManager.status.value.phase)
        assertEquals("qwen35_2b_q4", LocalModelManager.status.value.profileId)
        assertTrue(LocalModelManager.status.value.message!!.contains("could not start"))
        LocalModelManager.downloadAll(denied).join()
        assertEquals(LocalModelDownloadPhase.ERROR, LocalModelManager.downloadPlan.value.phase)
        assertFalse(ModelDownloadWork.hasWork())
        assertTrue(approvals.read().isEmpty())
    }

    @Test fun serviceRedeliveryRestoresBothActualManagersOnlyWhileApprovalStillExists() = runBlocking {
        val (local, _) = work(ModelDownloadKind.LOCAL_AI, "qwen35_2b_q4")
        val (speech, _) = work(ModelDownloadKind.SPEECH, "tiny")
        val prior = Robolectric.buildService(ModelDownloadService::class.java).create()
        prior.get().onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1)
        prior.destroy()
        assertEquals(setOf(local.request.id, speech.request.id), approvals.read().map { it.id }.toSet())
        val localMutex = ReflectionHelpers.getField<kotlinx.coroutines.sync.Mutex>(LocalModelManager, "mutex")
        val speechMutex = ReflectionHelpers.getField<kotlinx.coroutines.sync.Mutex>(WhisperModelDownloads, "mutex")
        localMutex.lock(); speechMutex.lock()
        try {
            val resumed = service()
            resumed.onStartCommand(Intent(app, ModelDownloadService::class.java), Service.START_FLAG_REDELIVERY, 2)
            assertEquals(setOf(ModelDownloadKind.LOCAL_AI, ModelDownloadKind.SPEECH), ModelDownloadWork.activeKinds())
            assertEquals(setOf(local.request.id, speech.request.id), approvals.read().map { it.id }.toSet())
            assertEquals("qwen35_2b_q4", LocalModelManager.status.value.profileId)
            assertEquals("tiny", WhisperModelDownloads.status.value.profileId)
            val localJob = ReflectionHelpers.getField<Job>(LocalModelManager, "active")
            val speechJob = ReflectionHelpers.getField<Job>(WhisperModelDownloads, "active")
            assertTrue(localJob.isActive); assertTrue(speechJob.isActive)
            // Locked real storage gates prevent any remote network request in this host test.
            ModelDownloadWork.pauseAll(app)
            localJob.join(); speechJob.join()
            assertTrue(approvals.read().isEmpty())
            assertFalse(ModelDownloadWork.hasWork())
        } finally { localMutex.unlock(); speechMutex.unlock() }
    }

    @Test fun locusApprovalNamesOnlyThePinnedOriginalBundleAndExpiresNormally() {
        val now = System.currentTimeMillis()
        assertTrue(request(ModelDownloadKind.LOCUS, LocusModelManager.PROFILE, now).valid(now))
        assertFalse(request(ModelDownloadKind.LOCUS, "locus-latest", now).valid(now))
        assertFalse(request(ModelDownloadKind.LOCUS, "../locus", now).valid(now))
        assertFalse(request(ModelDownloadKind.LOCUS, LocusModelManager.PROFILE, now - ModelDownloadWork.LIMIT_MILLIS).valid(now))
        assertFalse(request(ModelDownloadKind.LOCUS, LocusModelManager.PROFILE, now + 1).valid(now))
    }

    @Test fun pauseRevokesLocusTogetherWithOtherExplicitDownloadsWithoutStartingNetwork() {
        val (_, local) = work(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4")
        val (_, speech) = work(ModelDownloadKind.SPEECH, "tiny")
        val (_, locus) = work(ModelDownloadKind.LOCUS, LocusModelManager.PROFILE)
        val (_, npu) = work(ModelDownloadKind.LOCUS_NPU, LocusNpuDownloads.catalogId())
        val owner = service()
        owner.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1)
        assertEquals(ModelDownloadKind.entries.toSet(), ModelDownloadWork.activeKinds())
        assertEquals(4, approvals.read().size)
        assertEquals(4, approvals.read().map { it.id }.toSet().size)
        ModelDownloadWork.pauseAll(app)
        assertTrue(local.isCancelled); assertTrue(speech.isCancelled); assertTrue(locus.isCancelled); assertTrue(npu.isCancelled)
        assertTrue(approvals.read().isEmpty()); assertFalse(ModelDownloadWork.hasWork())
    }

    @Test fun unexpectedServiceLossRetainsExplicitApprovalButNeverRetainsSyntheticFixture() {
        val (local, localJob) = work(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4")
        val (_, speechFixture) = work(ModelDownloadKind.SPEECH, "tiny", persistent = false)
        val controller = Robolectric.buildService(ModelDownloadService::class.java).create()
        controller.get().onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1)
        controller.destroy()
        assertTrue(localJob.isCancelled); assertTrue(speechFixture.isCancelled)
        assertFalse(ModelDownloadWork.hasWork())
        assertEquals(listOf(local.request), ModelDownloadRequests(app.noBackupFilesDir).read())
        ModelDownloadWork.revoke(ModelDownloadKind.LOCAL_AI, app)
        assertTrue(approvals.read().isEmpty())
    }

    @Test fun startDeliveredWhileRetiringStillEntersForegroundAndKeepsTheRestartRequest() {
        val (_, old) = work(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4")
        val service = service()
        service.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1)
        old.complete()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ReflectionHelpers.getField<Boolean>(service, "retiring"))
        assertTrue(shadowOf(service).isForegroundStopped)
        // A new approved transfer's startForegroundService reaches the retiring instance.
        val (fresh, freshJob) = work(ModelDownloadKind.SPEECH, "tiny", persistent = false)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 2))
        assertFalse("startForeground must be called before this start stops", shadowOf(service).isForegroundStopped)
        assertEquals(ModelDownloadService.NOTICE, shadowOf(service).lastForegroundNotificationId)
        assertTrue(ReflectionHelpers.getField<Boolean>(service, "restartRequested"))
        // A later start that finds no new work cannot cancel the pending restart.
        ModelDownloadWork.revoke(ModelDownloadKind.SPEECH, app)
        service.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 3)
        assertTrue(ReflectionHelpers.getField<Boolean>(service, "restartRequested"))
        assertFalse(fresh.ready.isCompleted && fresh.owner != null)
        assertTrue(freshJob.isCancelled)
    }

    @Test fun requestAfterRetirementWaitsForFreshServiceInsteadOfUsingDestroyedOwner() {
        val (_, old) = work(ModelDownloadKind.LOCAL_AI, "lfm3_vl_2b_q4")
        val oldService = service()
        oldService.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 1)
        old.complete()
        shadowOf(Looper.getMainLooper()).idle()
        val (fresh, freshJob) = work(ModelDownloadKind.SPEECH, "tiny", persistent = false)
        assertFalse(fresh.ready.isCompleted)
        controllers.removeAt(0).destroy()
        assertTrue(freshJob.isActive)
        val newService = service()
        newService.onStartCommand(Intent(app, ModelDownloadService::class.java), 0, 2)
        assertTrue(fresh.ready.isCompleted)
        assertTrue(freshJob.isActive)
    }
}
