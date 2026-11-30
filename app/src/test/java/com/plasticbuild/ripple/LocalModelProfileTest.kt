package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class LocalModelProfileTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { LocalModelManager.cancel(); app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun catalogPinsSevenCompleteDistinctPairsAndKeepsQualityStorageCompatible() {
        val profiles = LocalModelManager.profiles.filter { it.supportsImages && it.automaticEligible }
        assertEquals(listOf("quality", "bonsai2_4b_q2", "max_quality", "ultra_quality", "lfm3_vl_2b_q4",
            "qwen35_2b_q4", "lfm3_vl_2b_q8"), profiles.map { it.id })
        assertEquals(listOf(737504352L, 1578998144L, 3413361504L, 4108779296L, 1302659680L, 1949063104L,
            2049270368L), profiles.map { it.totalBytes })
        assertEquals(listOf("Qwen3.5-0.8B", "Bonsai 2 4B", "Qwen3.5-4B", "Qwen3.5-9B", "LFM3-VL-2B",
            "Qwen3.5-2B", "LFM3-VL-2B"), profiles.map { it.modelName })
        assertEquals(listOf("Balanced", "Bonsai 2 4B (ternary)", "High Quality", "Ultra Efficient 9B", "LFM3 VL 2B",
            "Qwen3.5 2B VL", "LFM3 VL 2B Q8"), profiles.map { it.title })
        assertEquals(7, profiles.map { LocalModelManager.storageDirectory(app, it).path }.distinct().size)
        val quality = LocalModelCatalog.quality
        assertEquals(File(app.noBackupFilesDir, "local-vision/${LocalModelManager.REVISION}"), LocalModelManager.storageDirectory(app, quality))
        assertEquals(LocalModelManager.files, quality.files)
        profiles.forEach { profile ->
            assertEquals(2, profile.files.size)
            assertTrue(profile.files.all { it.url.startsWith("https://huggingface.co/") && it.url.contains("/resolve/${profile.revision}/") })
            assertTrue(profile.files.all { it.sha256.matches(Regex("[a-f0-9]{64}")) })
            assertTrue(profile.files[1].name.contains("mmproj"))
        }
    }

    @Test fun largerPacksAreIndividualOptInsWithTheirOwnPinnedProjectors() {
        assertEquals(listOf("quality", "bonsai2_4b_q2"), LocalModelCatalog.standardProfiles.map { it.id })
        assertTrue(LocalModelCatalog.standardProfiles.all { LocalModelCatalog.defaultModel(it) })
        val high = LocalModelCatalog.qwen352b
        val max = LocalModelCatalog.maxQuality
        assertFalse(LocalModelCatalog.defaultModel(high)); assertTrue(LocalModelCatalog.defaultModel(max))
        assertFalse(high.optionalLarge); assertTrue(max.optionalLarge)
        assertTrue(LocalModelCatalog.ultraQuality.optionalLarge)
        assertEquals(6016L, LocalModelCatalog.ultraQuality.minimumMemoryMiB)
        assertEquals("3885219b6810b007914f3a7950a8d1b469d598a5", LocalModelCatalog.ultraQuality.revision)
        assertEquals("570ce2bbc92545cffbcb01df43cba59d86093dadc34c25da9f554d256bc70b91", LocalModelCatalog.ultraQuality.files[0].sha256)
        assertEquals("f70dc3509053962b0d0d3ee8a7eacebf5d60aa560cad78254ae8698516ae029f", LocalModelCatalog.ultraQuality.files[1].sha256)
        assertEquals("f6d5376be1edb4d416d56da11e5397a961aca8ae", high.revision)
        assertEquals("e87f176479d0855a907a41277aca2f8ee7a09523", max.revision)
        assertEquals("Qwen3.5-2B-Q4_K_M.gguf", high.files[0].name)
        assertEquals("mmproj-F16.gguf", high.files[1].name)
        assertEquals("Qwen3.5-4B-Q4_K_M.gguf", max.files[0].name)
        assertEquals("aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223", high.files[0].sha256)
        assertEquals("00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4", max.files[0].sha256)
        assertEquals("7035e9cb8d7c6a9681d07eef9a364783e86ea4cd73faab2eabb4f43a101830c7", high.files[1].sha256)
        assertEquals("cd88edcf8d031894960bb0c9c5b9b7e1fea6ebee02b9f7ce925a00d12891f864", max.files[1].sha256)
        listOf(high to "unsloth/Qwen3.5-2B-GGUF", max to "unsloth/Qwen3.5-4B-GGUF").forEach { (profile, repository) ->
            assertTrue(profile.files.all { it.url.startsWith("https://huggingface.co/$repository/resolve/${profile.revision}/") })
        }
        assertTrue(high.source.contains("Apache 2.0"))
        assertTrue(max.source.contains("Apache 2.0"))
        // Shared filenames never imply an interchangeable vision projector.
        assertEquals(3, listOf(LocalModelCatalog.quality, high, max).map { it.files[1].sha256 }.distinct().size)
        assertEquals(listOf(204987232L, 668227264L, 672423616L), listOf(LocalModelCatalog.quality, high, max).map { it.files[1].size })
    }

    @Test fun optionalLargeSelectionDoesNotDownloadOrChangeOtherProfiles() = runBlocking {
        listOf("max_quality", "ultra_quality").forEach { id ->
            LocalModelManager.selectProfile(app, id).join()
            assertEquals(id, LocalModelManager.selectedProfile(app).id)
            assertNull(LocalModelManager.installedModel(app))
            assertTrue(LocalModelManager.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
            assertTrue(LocalVisionRuntime.paused.value)
            assertFalse(app.getSharedPreferences("circle_custom", 0).contains("home_chat_provider"))
        }
    }

    @Test fun explicitPackDownloadKeepsModelAndPreferencesWhenQueuedAndCancelled() = runBlocking {
        LocalModelManager.selectProfile(app, "qwen35_2b_q4").join()
        LocalFusion.setEnabled(app, true)
        val preferences = app.getSharedPreferences("circle_custom", 0)
        preferences.edit().putString("home_chat_provider", "lumo").commit()
        val before = preferences.all.toMap()
        val field = LocalModelManager::class.java.getDeclaredField("mutex").apply { isAccessible = true }
        val mutex = field.get(LocalModelManager) as kotlinx.coroutines.sync.Mutex
        // Hold the storage gate: no network or model bytes are needed to prove
        // that a pending explicit download cannot commit setup preferences.
        mutex.lock()
        try {
            val job = LocalModelManager.downloadPack(app, "lfm3_vl_2b_q4")
            assertEquals("lfm3_vl_2b_q4", LocalModelManager.status.value.profileId)
            assertSame(job, LocalModelManager.refresh(app))
            assertEquals("lfm3_vl_2b_q4", LocalModelManager.status.value.profileId)
            assertEquals(before, preferences.all)
            assertEquals("qwen35_2b_q4", LocalModelManager.selectedProfile(app).id)
            assertTrue(LocalFusion.enabled(app))
            LocalModelManager.cancel()
            job.join()
            assertSame(job, LocalModelManager.refresh(app))
            assertEquals("lfm3_vl_2b_q4", LocalModelManager.status.value.profileId)
            assertEquals(before, preferences.all)
            assertFalse(LocalModelManager.storageDirectory(app, LocalModelCatalog.lfm3Vl2b).exists())
        } finally { mutex.unlock(); LocalModelManager.cancel() }
        LocalModelManager.selectProfile(app, "quality").join()
        assertEquals("quality", LocalModelManager.status.value.profileId)
    }

    @Test fun savingMatchingModelChoicePreservesExplicitNamedTransfer() = runBlocking {
        LocalModelManager.selectProfile(app, "qwen35_2b_q4").join()
        val field = LocalModelManager::class.java.getDeclaredField("mutex").apply { isAccessible = true }
        val mutex = field.get(LocalModelManager) as kotlinx.coroutines.sync.Mutex
        mutex.lock()
        try {
            val job = LocalModelManager.downloadPack(app, "lfm3_vl_2b_q4")
            val selection = LocalModelManager.selectProfile(app, "lfm3_vl_2b_q4", preserveDownloadQueue = true)
            assertSame(job, selection)
            assertTrue(job.isActive)
            assertEquals("lfm3_vl_2b_q4", LocalModelManager.selectedProfile(app).id)
            assertEquals("lfm3_vl_2b_q4", LocalModelManager.status.value.profileId)
            LocalModelManager.cancel(); job.join()
            assertFalse(LocalModelManager.storageDirectory(app, LocalModelCatalog.lfm3Vl2b).exists())
        } finally { mutex.unlock(); LocalModelManager.cancel() }
    }

    @Test fun freshInstallSelectsSmallestWithoutDownloadingOrChoosingCloud() {
        assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertNull(LocalModelManager.installedModel(app))
        assertFalse(LocalModelManager.storageDirectory(app, LocalModelCatalog.smallestProfile).exists())
        assertFalse(app.getSharedPreferences("circle_custom", 0).contains("home_chat_provider"))
    }

    @Test fun explicitSavedChoiceWinsEvenWhenMissingAndSelectionPreservesOtherPackFiles() = runBlocking {
        val qualityDir = LocalModelManager.storageDirectory(app, LocalModelCatalog.quality).apply { mkdirs() }
        val partial = File(qualityDir, LocalModelCatalog.quality.files.first().name + ".part").apply { writeText("partial download") }
        LocalModelManager.selectProfile(app, "quality").join()
        assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertEquals(LocalModelManager.REVISION, LocalModelManager.selectedRevision(app))
        LocalModelManager.selectProfile(app, "lfm3_vl_2b_q4").join()
        assertEquals("lfm3_vl_2b_q4", LocalModelManager.selectedProfile(app).id)
        assertEquals("lfm3_vl_2b_q4", LocalModelManager.status.value.profileId)
        assertEquals(1302659680L, LocalModelManager.status.value.totalBytes)
        assertNull(LocalModelManager.installedModel(app))
        assertEquals("partial download", partial.readText())
        assertTrue(LocalVisionRuntime.paused.value)
        assertTrue(LocalModelManager.selectedRevision(app).startsWith("lfm3_vl_2b_q4:"))
        assertThrows(IllegalArgumentException::class.java) { LocalModelManager.selectProfile(app, "../unknown") }
        assertEquals("lfm3_vl_2b_q4", LocalModelManager.selectedProfile(app).id)
    }

    @Test fun lateReadyAndCancellationFromPreviousProfileCannotRelabelNewChoice() {
        val tracker = LocalModelStatusTracker()
        val old = tracker.begin(LocalModelCatalog.quality)
        val next = tracker.begin(LocalModelCatalog.lfm3Vl2b)
        assertFalse(tracker.publish(old, LocalModelStatus(LocalModelPhase.READY, LocalModelManager.TOTAL_BYTES)))
        assertFalse(tracker.publish(old, LocalModelStatus(message = "Download paused")))
        assertEquals("lfm3_vl_2b_q4", tracker.state.value.profileId)
        assertEquals(1302659680L, tracker.state.value.totalBytes)
        assertEquals(LocalModelPhase.IDLE, tracker.state.value.phase)
        assertTrue(tracker.publish(next, LocalModelStatus(LocalModelPhase.DOWNLOADING, 123, 1302659680L, profileId = "lfm3_vl_2b_q4")))
        assertEquals(123L, tracker.state.value.downloadedBytes)
    }

    @Test fun deletingUnselectedPackKeepsSelectionAndOtherPartialDownload() = runBlocking {
        LocalModelManager.selectProfile(app, "quality").join()
        val quality = LocalModelManager.storageDirectory(app, LocalModelCatalog.quality).apply { mkdirs() }
        val fast = LocalModelManager.storageDirectory(app, LocalModelCatalog.lfm3Vl2b).apply { mkdirs() }
        val keep = File(quality, LocalModelCatalog.quality.files[0].name + ".part").apply { writeText("keep quality") }
        val remove = File(fast, LocalModelCatalog.lfm3Vl2b.files[0].name + ".part").apply { writeText("remove fast") }
        val installations = LocalModelManager.installationRevision.value
        LocalModelManager.delete(app, "lfm3_vl_2b_q4").join()
        assertTrue(LocalModelManager.installationRevision.value > installations)
        assertFalse(remove.exists())
        assertEquals("keep quality", keep.readText())
        assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertEquals("quality", LocalModelManager.status.value.profileId)
        assertEquals(keep.length(), LocalModelManager.status.value.downloadedBytes)
    }

    @Test fun previousAttemptCannotOverwriteSameProfilesNewAttempt() {
        val tracker = LocalModelStatusTracker()
        val old = tracker.begin(LocalModelCatalog.smallestProfile)
        val next = tracker.begin(LocalModelCatalog.smallestProfile)
        assertFalse(tracker.publish(old, LocalModelStatus(LocalModelPhase.ERROR, message = "old failure", profileId = "balanced")))
        assertFalse(tracker.publish(next, LocalModelStatus(LocalModelPhase.READY, profileId = "lfm3_vl_2b_q4")))
        assertEquals(LocalModelPhase.IDLE, tracker.state.value.phase)
    }

    @Test fun setupCanPreserveExplicitQueueWhileSavingTheSingleModelChoice() = runBlocking {
        LocalModelManager.selectProfile(app, "lfm3_vl_2b_q4").join()
        // Supply an in-memory transfer owner through the manager's existing
        // controller. No actual model/network work is needed for this integration.
        val field = LocalModelManager::class.java.getDeclaredField("downloads").apply { isAccessible = true }
        val downloads = field.get(null) as LocalModelDownloadController
        val entered = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<Unit>()
        val initial = LocalModelDownloadPlan(LocalModelDownloadPhase.DOWNLOADING, "lfm3_vl_2b_q4", total = 3)
        val queue = downloads.start(this, initial) { entered.complete(Unit); pending.await() }
        try {
            entered.await()
            val refresh = LocalModelManager.selectProfile(app, "quality", preserveDownloadQueue = true)
            assertSame(queue, refresh)
            assertEquals("quality", LocalModelManager.selectedProfile(app).id)
            assertTrue(queue.isActive)
            assertEquals(LocalModelDownloadPhase.DOWNLOADING, LocalModelManager.downloadPlan.value.phase)
            assertTrue(LocalVisionRuntime.paused.value) // Inference still stops on a model change.
            LocalVisionRuntime.stop(app)
            assertTrue(queue.isActive) // Stop Local AI does not revoke approved downloads.
            LocalModelManager.selectProfile(app, "lfm3_vl_2b_q4").join()
            queue.join()
            assertTrue(queue.isCancelled)
            assertEquals(LocalModelDownloadPhase.PAUSED, LocalModelManager.downloadPlan.value.phase)
            assertEquals("lfm3_vl_2b_q4", LocalModelManager.selectedProfile(app).id)
        } finally {
            LocalModelManager.cancel()
            queue.join()
            downloads.reset()
        }
    }

    @Test fun queueStatusTracksSavedSelectionWithoutAcceptingOtherPacksOrOldOwners() = runBlocking {
        LocalModelManager.selectProfile(app, "lfm3_vl_2b_q4").join()
        val controllerField = LocalModelManager::class.java.getDeclaredField("downloads").apply { isAccessible = true }
        val downloads = controllerField.get(null) as LocalModelDownloadController
        val trackerField = LocalModelManager::class.java.getDeclaredField("tracker").apply { isAccessible = true }
        val tracker = trackerField.get(null) as LocalModelStatusTracker
        val publish = LocalModelManager::class.java.getDeclaredMethod("publishQueueProgress",
            android.content.Context::class.java, Long::class.javaPrimitiveType, LocalModelStatus::class.java).apply { isAccessible = true }
        val entered = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<Unit>()
        val queue = downloads.start(this, LocalModelDownloadPlan(LocalModelDownloadPhase.DOWNLOADING, total = 3)) {
            entered.complete(Unit); pending.await()
        }
        try {
            entered.await()
            val ticket = tracker.begin(LocalModelCatalog.lfm3Vl2b)
            publish.invoke(LocalModelManager, app, ticket, LocalModelStatus(LocalModelPhase.READY, profileId = "quality"))
            assertEquals("lfm3_vl_2b_q4", LocalModelManager.status.value.profileId)
            assertEquals(LocalModelPhase.IDLE, LocalModelManager.status.value.phase)
            LocalModelManager.selectProfile(app, "quality", preserveDownloadQueue = true)
            publish.invoke(LocalModelManager, app, ticket, LocalModelStatus(LocalModelPhase.READY, profileId = "lfm3_vl_2b_q4"))
            assertEquals(LocalModelPhase.IDLE, LocalModelManager.status.value.phase)
            publish.invoke(LocalModelManager, app, ticket, LocalModelStatus(LocalModelPhase.DOWNLOADING, 120, profileId = "quality"))
            assertEquals("quality", LocalModelManager.status.value.profileId)
            assertEquals(120L, LocalModelManager.status.value.downloadedBytes)
            publish.invoke(LocalModelManager, app, ticket, LocalModelStatus(LocalModelPhase.READY, profileId = "quality"))
            assertEquals(LocalModelPhase.READY, LocalModelManager.status.value.phase)
            // A normal subsequent owner supersedes every queued callback.
            LocalModelManager.selectProfile(app, "lfm3_vl_2b_q4").join()
            val current = LocalModelManager.status.value
            publish.invoke(LocalModelManager, app, ticket, LocalModelStatus(LocalModelPhase.ERROR, profileId = "lfm3_vl_2b_q4"))
            assertEquals(current, LocalModelManager.status.value)
        } finally { LocalModelManager.cancel(); queue.join(); downloads.reset() }
    }
    @Test fun retiredFastPreferenceMigratesWithoutMovingDeletingOrDownloadingFiles() {
        val old = File(app.noBackupFilesDir, "local-vision/fast-b9e4379657e1450d04d02eec8e345667265b0a00").apply { mkdirs() }
        val retained = File(old, "retained-old-model.part").apply { writeText("retired bytes") }
        val current = LocalModelManager.storageDirectory(app, LocalModelCatalog.smallestProfile).apply { mkdirs() }
        val survivor = File(current, LocalModelCatalog.smallestProfile.files[0].name + ".part").apply { writeText("current partial") }
        app.getSharedPreferences("circle_custom", 0).edit().putString("local_ai_model_profile", "fast").commit()
        val plan = LocalModelManager.downloadPlan.value
        assertEquals("quality", LocalModelManager.selectedProfile(app).id)
        assertEquals("quality", app.getSharedPreferences("circle_custom", 0).getString("local_ai_model_profile", null))
        assertEquals("retired bytes", retained.readText()); assertEquals("current partial", survivor.readText())
        assertEquals(plan, LocalModelManager.downloadPlan.value)
        assertThrows(IllegalArgumentException::class.java) { LocalModelCatalog.requireProfile("fast") }
    }

    @Test fun displayTierCommandsResolveToSurvivingIdentitiesWithoutRenamingStorage() {
        assertNull(LocalModelCatalog.profileForTitle("Fast")) // Retired LFM2.5 titles never name another model.
        assertEquals("quality", LocalModelCatalog.profileForTitle("Balanced")?.id)
        assertNull(LocalModelCatalog.profileForTitle("Quality"))
        assertEquals("max_quality", LocalModelCatalog.profileForTitle("High Quality")?.id)
        assertEquals("ultra_quality", LocalModelCatalog.profileForTitle("Ultra Efficient 9B")?.id)
        assertEquals("lfm3_vl_2b_q4", LocalModelCatalog.profileForTitle("LFM3 VL 2B")?.id)
        assertEquals("qwen35_2b_q4", LocalModelCatalog.profileForTitle("Qwen3.5 2B VL")?.id)
    }

}
