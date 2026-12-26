package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class LocalAutomaticModelTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var app: Context
    private val mib = 1024L * 1024

    @Before fun reset() = runBlocking {
        LocalModelManager.cancel()
        val folder = temporary.newFolder("private")
        app = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = folder
        }
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        LocalModelManager.refresh(app).join()
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            availMem = 2_000 * mib; totalMem = 8_000 * mib; lowMemory = false
        })
    }

    @After fun cleanup() = runBlocking {
        LocalModelManager.refresh(app).join()
        LocalModelManager.cancel()
        LocalModelManager.configureDownloadFixture(null, null)
    }

    private suspend fun installTinyFixture(): LocalModelStorage {
        val bytes = listOf("test chat model".toByteArray(), "test projector".toByteArray())
        val files = bytes.mapIndexed { index, data -> LocalModelFile(LocalModelCatalog.quality.files[index].name, data.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }, "https://example.invalid/$index") }
        val storage = LocalModelStorage(temporary.newFolder("fixture"), files, "test", 0L) { url ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getContentLengthLong() = bytes[url.path.last().digitToInt()].size.toLong()
                override fun getInputStream() = ByteArrayInputStream(bytes[url.path.last().digitToInt()])
            }
        }
        storage.install()
        LocalModelManager.configureDownloadFixture("quality", storage)
        return storage
    }

    private suspend fun installMiniCpm5Fixture() {
        val data = "test minicpm5 router".toByteArray()
        val profile = OptionalTextModelCatalog.profiles.single { it.id == "text_minicpm5_2b_q4" }
        val files = listOf(LocalModelFile(profile.files.single().name, data.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }, "https://example.invalid/0"))
        val storage = LocalModelStorage(temporary.newFolder("fixture-minicpm5"), files, "test", 0L) { url ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getContentLengthLong() = data.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(data)
            }
        }
        storage.install()
        LocalModelManager.configureDownloadFixture("text_minicpm5_2b_q4", storage)
    }

    private suspend fun installBonsaiFixture() {
        val profile = LocalModelCatalog.requireProfile("bonsai2_4b_q2")
        val bytes = profile.files.mapIndexed { index, _ -> "test bonsai coordinator $index".toByteArray() }
        val files = profile.files.mapIndexed { index, expected ->
            val data = bytes[index]
            LocalModelFile(expected.name, data.size.toLong(),
                MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) },
                "https://example.invalid/$index")
        }
        val storage = LocalModelStorage(temporary.newFolder("fixture-bonsai"), files, "test", 0L) { url ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getContentLengthLong() = bytes[url.path.last().digitToInt()].size.toLong()
                override fun getInputStream() = ByteArrayInputStream(bytes[url.path.last().digitToInt()])
            }
        }
        storage.install()
        LocalModelManager.configureDownloadFixture(profile.id, storage)
    }

    @Test fun fusionCoordinatorUsesDefaultEnabledPolicyOnlyWithInstalledAdmittedBonsai() = runBlocking<Unit> {
        LocalFusion.setEnabled(app, true)
        assertNull(LocalModelManager.resolveAutomaticFastTasker(app))
        assertNull(LocalModelManager.resolvePreferredRouter(app))
        LocalFusion.setBonsaiCoordinatorEnabled(app, true)
        assertNull(LocalModelManager.resolveAutomaticFastTasker(app))
        assertNull(LocalModelManager.resolvePreferredRouter(app))
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            availMem = 4_000 * mib; totalMem = 8_000 * mib; lowMemory = false
        })
        installBonsaiFixture()
        val prefs = app.getSharedPreferences("circle_custom", 0).all.toMap()
        assertNull(LocalModelManager.resolveAutomaticFastTasker(app))
        val route = requireNotNull(LocalModelManager.resolvePreferredRouter(app))
        assertEquals("bonsai2_4b_q2", route.profile.id)
        assertEquals(LocalModelTask.CHAT, route.task)
        assertTrue(route.fusion)
        assertEquals(route, LocalModelManager.resolvePreferredRouter(app))
        assertEquals(prefs, app.getSharedPreferences("circle_custom", 0).all.toMap())
        LocalFusion.setBonsaiCoordinatorEnabled(app, false)
        assertNull(LocalModelManager.resolveAutomaticFastTasker(app))
        assertNull(LocalModelManager.resolvePreferredRouter(app))
    }

    @Test fun preferredRouterIsTheInstalledMiniCpm5PackOnly() = runBlocking<Unit> {
        assertNull(LocalModelManager.resolvePreferredRouter(app))
        val fastStorage = installTinyFixture()
        // The Fast pack alone is not the preferred router; it stays the caller's fallback.
        assertNull(LocalModelManager.resolvePreferredRouter(app))
        assertNotNull(LocalModelManager.resolveAutomaticFastTasker(app))
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            availMem = 6_000 * mib; totalMem = 8_000 * mib; lowMemory = false
        })
        installMiniCpm5Fixture()
        val prefs = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val router = requireNotNull(LocalModelManager.resolvePreferredRouter(app))
        assertEquals("text_minicpm5_2b_q4", router.profile.id)
        assertEquals(LocalModelTask.CHAT, router.task)
        assertFalse(router.fusion)
        assertEquals("", router.files.projectorPath)
        assertEquals("text_minicpm5_2b_q4:" + router.profile.revision, router.revision)
        assertEquals(prefs, app.getSharedPreferences("circle_custom", 0).all)
        // A tight budget refuses the router pack.
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            availMem = 2_000 * mib; totalMem = 8_000 * mib; lowMemory = false
        })
        assertNull(LocalModelManager.resolvePreferredRouter(app))
        // The single debug fixture slot swaps back: only the Fast fallback tasker is installed again.
        LocalModelManager.configureDownloadFixture("quality", fastStorage)
        assertNull(LocalModelManager.resolvePreferredRouter(app))
        assertNotNull(LocalModelManager.resolveAutomaticFastTasker(app))
    }

    @Test fun freshDefaultRoutesOneInstalledSafePackWithoutEnablingFusionOrDownloadingOthers() = runBlocking {
        assertTrue(LocalModelManager.automatic(app))
        installTinyFixture()
        val plan = LocalModelManager.downloadPlan.value
        assertEquals("automatic", LocalModelManager.selectionKey(app))
        val route = requireNotNull(LocalModelManager.resolveForTask(app, LocalModelTask.VISION))
        assertEquals("quality", route.profile.id)
        assertFalse(route.fusion)
        assertFalse(LocalFusion.enabled(app))
        assertTrue(LocalModelManager.hasUsableInstalledModel(app))
        assertTrue(LocalModelManager.modelAvailabilityFingerprint(app).startsWith("automatic:"))
        val fingerprint = LocalModelManager.modelAvailabilityFingerprint(app)
        OptionalModelSettings.setEnabled(app, false)
        assertEquals("quality", LocalModelManager.resolveForTask(app, LocalModelTask.VISION)?.profile?.id)
        assertEquals(fingerprint, LocalModelManager.modelAvailabilityFingerprint(app))
        assertEquals(plan, LocalModelManager.downloadPlan.value)
        assertTrue(LocalModelCatalog.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
        LocalFusion.setEnabled(app, true)
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.VISION))
    }

    @Test fun existingManualChoiceIsPreservedUntilAutomaticIsExplicitlySelected() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().putString("local_ai_model_profile", "lfm3_vl_2b_q4").remove("local_ai_automatic_model").commit()
        installTinyFixture()
        assertFalse(LocalModelManager.automatic(app))
        assertEquals("lfm3_vl_2b_q4", LocalModelManager.selectedProfile(app).id)
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT))
        LocalModelManager.selectAutomatic(app)
        assertTrue(LocalModelManager.automatic(app))
        assertEquals("lfm3_vl_2b_q4", LocalModelManager.selectedProfile(app).id)
        assertEquals("quality", LocalModelManager.resolveForTask(app, LocalModelTask.CHAT)?.profile?.id)
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            availMem = 800 * mib; totalMem = 8_000 * mib; lowMemory = true
        })
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT))
        LocalModelManager.selectProfile(app, "lfm3_vl_2b_q4").join()
        assertFalse(LocalModelManager.automatic(app))
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT))
    }

    @Test fun rejectionUsesTheActualRoutingSnapshotWithoutChangingPreferencesOrDownloads() = runBlocking {
        installTinyFixture()
        val available = 800L * mib + 245L
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            availMem = available; totalMem = 8_000 * mib; lowMemory = false
        })
        val prefs = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val downloads = LocalModelManager.downloadPlan.value
        val rejections = mutableListOf<LocalModelAdmissionRejection>()
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT, onRejected = rejections::add))
        val rejection = rejections.single()
        assertEquals(LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY, rejection.reason)
        assertEquals(available, rejection.availableBytes)
        assertEquals(1_600L * mib, rejection.requiredBytes)
        assertEquals(1, rejection.installedPacks)
        assertEquals(prefs, app.getSharedPreferences("circle_custom", 0).all)
        assertEquals(downloads, LocalModelManager.downloadPlan.value)
        // The public nullable API still returns null and never requires a callback.
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT))
    }

    @Test fun twoPackFusionCanRetryWithBalancedAfterBonsaiFailsButStillRequiresResources() = runBlocking<Unit> {
        val installed = LocalModelCatalog.standardProfiles.associate { it.id to LocalModelFiles(it.id, "projector") }
        val failed = setOf(LocalModelCatalog.bonsai2.id)
        val candidates = requireNotNull(LocalModelManager.routedCandidates(installed, true, failed,
            RustInferenceWorkerBackend.AUTOMATIC))
        assertEquals(setOf("quality"), candidates.keys)
        val healthy = LocalDeviceResources(4_000 * mib, false, true, 95, false, 0, true)
        suspend fun admit(resources: LocalDeviceResources) = LocalFusionAdmission.choose(
            candidates.keys, LocalModelTask.CHAT, resources, verifiedResidentProfileId = null,
            preferredProfileId = LocalModelCatalog.bonsai2.id, preferSmallForText = false,
            textNeed = LocalTextRequestNeed.COMPLEX, releaseIdle = null, readResources = { resources },
            bonsaiPrimary = true, excludedProfileIds = failed)
        assertEquals("quality", admit(healthy).choice?.profileId)
        assertEquals(LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY,
            admit(healthy.copy(availableBytes = 800 * mib)).rejection?.reason)
        assertEquals(LocalModelAdmissionRejection.Reason.SEVERE_HEAT,
            admit(healthy.copy(thermalStatus = android.os.PowerManager.THERMAL_STATUS_SEVERE)).rejection?.reason)
    }

    @Test fun fallbackCannotCountAnAbsentPrimaryOrReturnAnIncompatibleOrExcludedModel() {
        val primary = LocalModelCatalog.bonsai2.id
        val alternative = LocalModelCatalog.ultraQuality.id
        val installed = listOf(primary, alternative).associateWith { LocalModelFiles(it, "projector") }
        assertNull(LocalModelManager.routedCandidates(installed - primary, true, setOf(primary),
            RustInferenceWorkerBackend.AUTOMATIC))
        assertTrue(requireNotNull(LocalModelManager.routedCandidates(installed, true, setOf(primary),
            RustInferenceWorkerBackend.CPU)).isEmpty())
        assertTrue(requireNotNull(LocalModelManager.routedCandidates(installed, true, installed.keys,
            RustInferenceWorkerBackend.AUTOMATIC)).isEmpty())
        assertEquals(setOf(alternative), LocalModelManager.routedCandidates(installed, true, setOf(primary),
            RustInferenceWorkerBackend.AUTOMATIC)?.keys)
    }

    @Test fun fusionMissingPacksAndManualMissingSelectionHaveDifferentRequestLocalReasons() = runBlocking {
        installTinyFixture()
        LocalFusion.setEnabled(app, true)
        var rejection: LocalModelAdmissionRejection? = null
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT, onRejected = { rejection = it }))
        assertEquals(LocalModelAdmissionRejection.Reason.FUSION_NEEDS_PACKS, rejection?.reason)
        assertEquals(1, rejection?.installedPacks)
        assertNull(rejection?.availableBytes)
        LocalFusion.setEnabled(app, false)
        LocalModelManager.selectProfile(app, "lfm3_vl_2b_q4").join()
        rejection = null
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT, onRejected = { rejection = it }))
        assertEquals(LocalModelAdmissionRejection.Reason.SELECTED_PACK_MISSING, rejection?.reason)
        assertNull(rejection?.availableBytes)
    }

    @Test fun missingAutomaticPacksAndAFittingRouteDoNotShareAStaleFailure() = runBlocking {
        var rejection: LocalModelAdmissionRejection? = null
        assertNull(LocalModelManager.resolveForTask(app, LocalModelTask.CHAT, onRejected = { rejection = it }))
        assertEquals(LocalModelAdmissionRejection.Reason.NO_ELIGIBLE_PACKS, rejection?.reason)
        installTinyFixture()
        val successfulRejections = mutableListOf<LocalModelAdmissionRejection>()
        val route = LocalModelManager.resolveForTask(app, LocalModelTask.CHAT, onRejected = successfulRejections::add)
        assertEquals("quality", route?.profile?.id)
        assertTrue(successfulRejections.isEmpty())
    }

    @Test fun taskerRequiresInstalledFastAndPreservesSelectionAndDownloadState() = runBlocking<Unit> {
        assertNull(LocalModelManager.resolveAutomaticFastTasker(app))
        installTinyFixture()
        val prefs = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val downloads = LocalModelManager.downloadPlan.value
        val route = requireNotNull(LocalModelManager.resolveAutomaticFastTasker(app))
        assertEquals(LocalModelCatalog.smallestProfile, route.profile)
        assertEquals(LocalModelTask.CHAT, route.task)
        assertFalse(route.fusion)
        assertEquals(route.profile.revision, route.revision) // The smallest (quality) pack keeps its bare shared revision.
        assertEquals(LocalModelManager.installedModel(app, "quality"), route.files)
        assertEquals(prefs, app.getSharedPreferences("circle_custom", 0).all)
        assertEquals(downloads, LocalModelManager.downloadPlan.value)
        assertTrue(LocalModelCatalog.profiles.none { LocalModelManager.storageDirectory(app, it).exists() })
    }

    @Test fun taskerRejectsManualFusionAndUnsafeResourceBudgets() = runBlocking<Unit> {
        installTinyFixture()
        app.getSharedPreferences("circle_custom", 0).edit().putString("local_ai_model_profile", "quality")
            .remove("local_ai_automatic_model").commit()
        assertNull(LocalModelManager.resolveAutomaticFastTasker(app))
        LocalModelManager.selectAutomatic(app)
        assertNotNull(LocalModelManager.resolveAutomaticFastTasker(app))
        LocalFusion.setEnabled(app, true)
        assertNull(LocalModelManager.resolveAutomaticFastTasker(app))
        LocalFusion.setEnabled(app, false)
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            availMem = 800 * mib; totalMem = 8_000 * mib; lowMemory = true
        })
        val prefs = app.getSharedPreferences("circle_custom", 0).all.toMap()
        assertNull(LocalModelManager.resolveAutomaticFastTasker(app))
        assertTrue(LocalModelManager.automatic(app))
        assertFalse(LocalFusion.enabled(app))
        assertEquals(prefs, app.getSharedPreferences("circle_custom", 0).all)
    }
}
