/* Original project: AKS-Labs. PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

data class LocalModelFiles(val modelPath: String, val projectorPath: String)
enum class LocalModelPhase { IDLE, DOWNLOADING, VERIFYING, READY, ERROR }
data class LocalModelStatus(
    val phase: LocalModelPhase = LocalModelPhase.IDLE,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = LocalModelManager.TOTAL_BYTES,
    val message: String? = null,
    val profileId: String = "quality",
) { val progress: Float get() = if (totalBytes <= 0L) 0f else (downloadedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f) }

/** Optional, explicit downloads only. A visible service protects transfers; no automatic preload or retry. */
object LocalModelManager {
    const val NAME = "Local AI"
    const val REVISION = "6ab461498e2023f6e3c1baea90a8f0fe38ab64d0"
    const val TOTAL_BYTES = 737504352L
    private const val SELECTED_PROFILE = "local_ai_model_profile"
    private const val AUTOMATIC = "local_ai_automatic_model"
    private val selections = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val selectionRevision: kotlinx.coroutines.flow.StateFlow<Long> = selections
    /** Existing explicit model selections remain manual; a fresh selection starts Automatic. */
    @JvmStatic fun automatic(context: Context): Boolean {
        migrateRemovedLiteRt(context)
        val prefs = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        val saved = prefs.all
        return saved[AUTOMATIC] as? Boolean ?: (LocalModelCatalog.migratedSelection(saved[SELECTED_PROFILE] as? String) == null)
    }
    private fun migrateRemovedLiteRt(context: Context) {
        if (LocalInferencePreferences.migrateRemovedLiteRt(context)) selections.value++
    }
    @JvmStatic fun selectionKey(context: Context): String = if (automatic(context)) "automatic" else selectedProfile(context).id
    @JvmStatic @Synchronized fun selectAutomatic(context: Context) {
        if (automatic(context)) return
        LocalVisionRuntime.stop(context)
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putBoolean(AUTOMATIC, true).apply()
        selections.value++
    }
    val profiles: List<LocalModelProfile> get() = LocalModelCatalog.profiles
    /** Includes removal-only tombstones; never use this list for selection or inference. */
    val storageProfiles: List<LocalModelProfile> get() = LocalModelCatalog.storageProfiles
    /** Larger packs are explicit individual downloads, never part of the standard bundle. */
    val standardProfiles: List<LocalModelProfile> get() = LocalModelCatalog.standardProfiles
    private val usedModel = kotlinx.coroutines.flow.MutableStateFlow<ResolvedLocalModel?>(null)
    val lastUsedModel: kotlinx.coroutines.flow.StateFlow<ResolvedLocalModel?> = usedModel
    fun recordUse(model: ResolvedLocalModel) { usedModel.value = model }
    private fun revision(profile: LocalModelProfile) = if (profile.id == "quality") profile.revision else "${profile.id}:${profile.revision}"
    /** Only an explicit fallback adds this constraint; normal primary routing stays unchanged. */
    internal fun supportsBackend(profile: LocalModelProfile, backend: RustInferenceWorkerBackend): Boolean {
        val native = runCatching { RustInferenceWorkerProfile.forCatalogId(profile.id) }.getOrNull()
        return when (backend) {
            RustInferenceWorkerBackend.CPU -> native?.supportsRustCpu != false
            RustInferenceWorkerBackend.VULKAN -> native?.supportsVulkan == true
            RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON -> DirectNpuPresentation.catalogCompatible(profile)
            else -> true
        }
    }
    /** One immutable choice per operation; callers reuse it through all inference batches. */
    suspend fun resolveForTask(context: Context, task: LocalModelTask, preferSmallForText: Boolean = false,
        textNeed: LocalTextRequestNeed = LocalTextRequestNeed.EVERYDAY,
        excludedProfileIds: Set<String> = emptySet()): ResolvedLocalModel? =
        resolveForTask(context, task, preferSmallForText, textNeed, onRejected = null,
            excludedProfileIds = excludedProfileIds)

    // The private summary has a short deadline. Do not change general chat routing,
    // force a download, or override a selected model or explicit accelerator.
    internal fun descriptionPreference(preferred: String?, eligible: Boolean,
        backend: RustInferenceWorkerBackend): String? {
        if (!eligible || preferred != null) return preferred
        return if (backend == RustInferenceWorkerBackend.CPU ||
            backend == RustInferenceWorkerBackend.AUTOMATIC) LocalModelCatalog.quality.id else null
    }

    /** A caller-owned reason describes this exact admission; ordinary nullable callers keep their API. */
    internal suspend fun resolveForTask(context: Context, task: LocalModelTask, preferSmallForText: Boolean = false,
        textNeed: LocalTextRequestNeed = LocalTextRequestNeed.EVERYDAY,
        onRejected: ((LocalModelAdmissionRejection) -> Unit)?, releaseIdleOnInsufficientMemory: Boolean = false,
        excludedProfileIds: Set<String> = emptySet(),
        requiredBackend: RustInferenceWorkerBackend? = null,
        compactDescription: Boolean = false): ResolvedLocalModel? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val fusion = LocalFusion.enabled(context)
        val automatic = !fusion && automatic(context)
        val preferred = if (fusion) LocalFusion.preferredProfileId(context) else null
        val routing = fusion || automatic
        val available = if (routing) profiles.filter { it.automaticEligible && (OptionalModelSettings.enabled(context) || LocalModelCatalog.defaultModel(it)) && it.id !in excludedProfileIds &&
            (requiredBackend == null || supportsBackend(it, requiredBackend)) }.mapNotNull { profile ->
            currentCoroutineContext().ensureActive()
            installedModel(context, profile.id)?.let { profile.id to it }
        }.toMap() else emptyMap()
        // Fusion needs at least two installed chat-and-photo packs; it never downloads one.
        if (fusion && !LocalModelCatalog.fusionReady(available.keys)) {
            onRejected?.invoke(LocalModelAdmissionRejection(LocalModelAdmissionRejection.Reason.FUSION_NEEDS_PACKS,
                installedPacks = LocalModelCatalog.fusionCandidates.count { it.id in available }))
            return@withContext null
        }
        val resident = if (routing && task == LocalModelTask.CHAT)
            LocalVisionRuntime.verifiedResidentChatProfile(context, available) else null
        val resources = if (routing) LocalDeviceResources.read(context) else null
        val bonsaiPrimary = fusion && LocalFusion.bonsaiCoordinatorEnabled(context)
        val performanceOrder = lazy { LocalBenchmarkSuite.performanceOrder(context) }
        val admission = if (routing) LocalFusionAdmission.choose(available.keys, task, requireNotNull(resources), resident,
            descriptionPreference(preferred, compactDescription && task == LocalModelTask.VISION &&
                fusion && LocalModelCatalog.quality.id in available,
                LocalInferencePreferences.backend(context)), preferSmallForText, textNeed,
            releaseIdle = if (releaseIdleOnInsufficientMemory && task in setOf(LocalModelTask.CHAT, LocalModelTask.VISION))
                LocalVisionRuntime::releaseIdleWorkerForAdmission else null,
            readResources = { LocalDeviceResources.read(context) }, preferResponsiveVision = true,
            bonsaiPrimary = bonsaiPrimary, performanceOrder = performanceOrder,
            excludedProfileIds = excludedProfileIds,
            bonsaiNpuAvailable = bonsaiPrimary && DirectHexagonAvailability.available()) else null
        val chosen = admission?.choice
        currentCoroutineContext().ensureActive()
        if (routing && (LocalFusion.enabled(context) != fusion || (!fusion && LocalModelManager.automatic(context) != automatic) ||
            (fusion && LocalFusion.preferredProfileId(context) != preferred) ||
            available.any { (id, files) -> installedModel(context, id) != files }))
            throw CancellationException("The selected Local AI models changed during admission. Try again.")
        val profile = if (routing) {
            if (chosen == null) {
                onRejected?.invoke(requireNotNull(admission?.rejection))
                return@withContext null
            }
            LocalModelCatalog.requireProfile(chosen.profileId)
        } else selectedProfile(context)
        val files = if (routing) available[profile.id] else installedModel(context, profile.id)
        val directManual = !routing && DirectHexagonAvailability.available() &&
            LocalInferencePreferences.backend(context) == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
        val directAutomatic = files != null && !routing && DirectHexagonAvailability.available() &&
            LocalInferencePreferences.backend(context) == RustInferenceWorkerBackend.AUTOMATIC &&
            task in setOf(LocalModelTask.CHAT, LocalModelTask.VISION) &&
            DirectAutomaticEvidence.mayDeferManual(routing, LocalInferencePreferences.backend(context), true,
                DirectAutomaticEvidence.hasCurrentWinner(context, profile, files, task == LocalModelTask.VISION))
        if (files != null && (directManual || directAutomatic)) {
            // Resolve original identity only. The exact decoded request shape is known later;
            // Runtime repeats cold Direct admission before LOAD and after worker READY.
            val basic = DirectHexagonAdmission.basic(LocalDeviceResources.read(context))
            check(basic.accepted) { basic.message() }
            check(profile.supportsImages || task != LocalModelTask.VISION) { "This model requires a text request without photos." }
        } else if (files != null && !routing && !profile.supportsImages) {
            LocalVisionRuntime.requireTextModelAdmission(context, profile, files, task)
        } else if (files != null && !routing && profile.minimumMemoryMiB != null) {
            val namedChat = LocalFusionAdmission.manualChatEligible(profile, task)
            val namedPhoto = task == LocalModelTask.VISION && LocalModelCatalog.fusionCandidates.any { it === profile }
            val rejection = if (namedChat || namedPhoto) {
                fun stillSelected() {
                    if (LocalFusion.enabled(context) || LocalModelManager.automatic(context) || selectedProfile(context).id != profile.id ||
                        installedModel(context, profile.id) != files)
                        throw CancellationException("The selected Local AI model changed before admission.")
                }
                stillSelected()
                val manual = if (namedChat) {
                    val resident = LocalVisionRuntime.verifiedResidentChatProfile(context, mapOf(profile.id to files))
                    LocalFusionAdmission.chooseManualChat(profile, LocalDeviceResources.read(context), resident,
                        releaseIdle = if (releaseIdleOnInsufficientMemory) LocalVisionRuntime::releaseIdleWorkerForAdmission else null,
                        readResources = { LocalDeviceResources.read(context) })
                } else LocalFusionAdmission.chooseManualPhoto(profile, LocalDeviceResources.read(context),
                    releaseIdle = if (releaseIdleOnInsufficientMemory) LocalVisionRuntime::releaseIdleWorkerForAdmission else null,
                    readResources = { LocalDeviceResources.read(context) })
                currentCoroutineContext().ensureActive(); stillSelected()
                manual.rejection
            } else {
                val resources = LocalDeviceResources.read(context)
                if (LocalFusionPolicy.choose(setOf(profile.id), task, resources) == null)
                    LocalFusionPolicy.rejection(setOf(profile.id), resources, task) else null
            }
            if (rejection != null) {
                onRejected?.invoke(rejection)
                throw IllegalStateException(rejection.message())
            }
        }
        if (files == null) onRejected?.invoke(LocalModelAdmissionRejection(
            if (routing) LocalModelAdmissionRejection.Reason.NO_ELIGIBLE_PACKS else LocalModelAdmissionRejection.Reason.SELECTED_PACK_MISSING,
            installedPacks = 0))
        files?.let { ResolvedLocalModel(profile, it, revision(profile), chosen?.reason ?: "Selected model", fusion, task) }
    }

    /** A closed crop can relinquish only its captured exact idle worker, before new-photo RAM is measured.
     * Keep a fitting same-model cache. Ranking ignores only the old weights' RAM charge here; actual
     * admission below always rereads the device and never treats a witness as memory/residency credit. */
    internal suspend fun reclaimRetiredPhotoWorker(context: Context, witness: LocalVisionRuntime.RetirementWitness): Boolean = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val fusion = LocalFusion.enabled(context)
        val automatic = !fusion && automatic(context)
        val preferred = if (fusion) LocalFusion.preferredProfileId(context) else null
        val selected = selectedProfile(context).id
        val resources = LocalDeviceResources.read(context)
        if (resources.availableBytes?.let { it > 0L } != true ||
            resources.thermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE) return@withContext false
        val target = if (fusion || automatic) {
            val installed = profiles.filter { it.automaticEligible && (OptionalModelSettings.enabled(context) || LocalModelCatalog.defaultModel(it)) && installedModel(context, it.id) != null }.map { it.id }.toSet()
            if (fusion && !LocalModelCatalog.fusionReady(installed)) return@withContext false
            LocalFusionPolicy.choose(installed, LocalModelTask.VISION, resources.copy(availableBytes = Long.MAX_VALUE),
                preferredProfileId = preferred, preferResponsiveVision = true)?.profileId
        } else selected
        val profile = target?.let(LocalModelCatalog::requireProfile) ?: return@withContext false
        if (!profile.supportsImages) return@withContext false
        val files = installedModel(context, profile.id) ?: return@withContext false
        val fits = LocalFusionPolicy.choose(setOf(profile.id), LocalModelTask.VISION, resources) != null
        if (!LocalFusionAdmission.reclaimPhotoCache(LocalVisionRuntime.retiredWorkerMatches(witness, files), fits,
                resources.availableBytes)) return@withContext false
        fun stillCurrent() {
            if (LocalFusion.enabled(context) != fusion || (!fusion && LocalModelManager.automatic(context) != automatic) ||
                (fusion && LocalFusion.preferredProfileId(context) != preferred) ||
                (!fusion && !automatic && selectedProfile(context).id != selected) || installedModel(context, profile.id) != files)
                throw CancellationException("The selected Local AI model changed while releasing the previous crop.")
        }
        stillCurrent()
        val released = LocalVisionRuntime.releaseRetiredWorker(witness)
        currentCoroutineContext().ensureActive(); stillCurrent()
        released
    }
    /** Optional Automatic tasking uses only the installed Fast pack and existing resource admission. */
    internal suspend fun resolveAutomaticFastTasker(context: Context): ResolvedLocalModel? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (!automatic(context) || LocalFusion.enabled(context)) return@withContext null
        val profile = LocalModelCatalog.smallestProfile
        val files = installedModel(context, profile.id) ?: return@withContext null
        LocalFusionPolicy.choose(setOf(profile.id), LocalModelTask.CHAT, LocalDeviceResources.read(context))
            ?: return@withContext null
        currentCoroutineContext().ensureActive()
        if (!automatic(context) || LocalFusion.enabled(context) || installedModel(context, profile.id) != files)
            return@withContext null
        ResolvedLocalModel(profile, files, revision(profile), "Installed Fast pack for bounded local tasking", false, LocalModelTask.CHAT)
    }
    /** Bonsai supplies only a closed prepass label; Fusion owns primary/fallback answer admission. */
    private suspend fun resolveFusionBonsaiCoordinator(context: Context): ResolvedLocalModel? {
        if (!LocalFusion.enabled(context) || !LocalFusion.bonsaiCoordinatorEnabled(context)) return null
        val profile = LocalModelCatalog.requireProfile("bonsai2_4b_q2")
        val files = installedModel(context, profile.id) ?: return null
        LocalFusionPolicy.choose(setOf(profile.id), LocalModelTask.CHAT, LocalDeviceResources.read(context)) ?: return null
        currentCoroutineContext().ensureActive()
        if (!LocalFusion.enabled(context) || !LocalFusion.bonsaiCoordinatorEnabled(context) ||
            installedModel(context, profile.id) != files) return null
        return ResolvedLocalModel(profile, files, revision(profile),
            "Installed Bonsai 2 for default-enabled bounded Fusion coordination", true, LocalModelTask.CHAT)
    }
    /** MiniCPM5 remains Automatic's preferred router; opt-in Fusion uses only the Bonsai coordinator. */
    internal suspend fun resolvePreferredRouter(context: Context): ResolvedLocalModel? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (LocalFusion.enabled(context)) return@withContext resolveFusionBonsaiCoordinator(context)
        if (!automatic(context)) return@withContext null
        val profile = OptionalTextModelCatalog.profiles.single { it.id == "text_minicpm5_2b_q4" }
        val files = installedModel(context, profile.id) ?: return@withContext null
        if (!LocalTextModelAdmission.accepts(profile, LocalModelTask.CHAT, LocalDeviceResources.read(context)))
            return@withContext null
        currentCoroutineContext().ensureActive()
        if (!automatic(context) || LocalFusion.enabled(context) || installedModel(context, profile.id) != files)
            return@withContext null
        ResolvedLocalModel(profile, files, revision(profile), "Installed MiniCPM5 pack for bounded local task routing", false, LocalModelTask.CHAT)
    }
    /** Experiment-owned installed Fast admission; never changes answer selection or downloads a pack. */
    internal suspend fun resolveRamblerFastTasker(context: Context): ResolvedLocalModel? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val profile = LocalModelCatalog.smallestProfile
        val files = installedModel(context, profile.id) ?: return@withContext null
        LocalFusionPolicy.choose(setOf(profile.id), LocalModelTask.CHAT, LocalDeviceResources.read(context))
            ?: return@withContext null
        currentCoroutineContext().ensureActive()
        if (installedModel(context, profile.id) != files) return@withContext null
        ResolvedLocalModel(profile, files, revision(profile), "Installed Fast pack for local request preparation", false, LocalModelTask.CHAT)
    }
    @JvmStatic fun hasUsableInstalledModel(context: Context): Boolean = if (LocalFusion.enabled(context))
        LocalModelCatalog.fusionReady(LocalModelCatalog.fusionCandidates.filter { installedModel(context, it.id) != null }.map { it.id }.toSet(),
            OptionalModelSettings.enabled(context))
        else if (automatic(context)) profiles.any {
            it.automaticEligible && (OptionalModelSettings.enabled(context) || LocalModelCatalog.defaultModel(it)) &&
                installedModel(context, it.id) != null
        } else installedModel(context) != null
    @JvmStatic fun isCurrentResult(context: Context, modelRevision: String?): Boolean =
        if (LocalFusion.enabled(context) || automatic(context)) hasUsableInstalledModel(context) &&
            profiles.any { revision(it) == modelRevision && installedModel(context, it.id) != null }
        else selectedRevision(context) == modelRevision
    @JvmStatic fun modelAvailabilityFingerprint(context: Context): String =
        if (LocalFusion.enabled(context)) "fusion:${LocalFusion.preferredProfileId(context) ?: "automatic"}:" +
            "coordinator:${if (LocalFusion.bonsaiCoordinatorEnabled(context)) "on" else "off"}:" +
            profiles.filter { installedModel(context, it.id) != null }.joinToString(",") { revision(it) }
        else if (automatic(context)) "automatic:" + profiles.filter { installedModel(context, it.id) != null }.joinToString(",") { revision(it) }
        else "single:" + selectedRevision(context) + ":" + (installedModel(context) != null)
    // Compatibility for the existing Qwen import and integrity instrumentation.
    internal val files get() = LocalModelCatalog.quality.files
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val connection = AtomicReference<HttpURLConnection?>()
    private val tracker = LocalModelStatusTracker()
    private val downloads = LocalModelDownloadController()
    private val installations = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val installationRevision: kotlinx.coroutines.flow.StateFlow<Long> = installations
    private fun installationChanged() { synchronized(installations) { installations.value++ } }
    val status = tracker.state
    val downloadPlan = downloads.state
    private var active: Job? = null
    private var activeProfile: String? = null
    private var activeKind: String? = null
    @Volatile private var downloadFixture: Pair<String, LocalModelStorage>? = null
    /** Bounded emulator transport fixture; never persisted or available in release builds. */
    @Synchronized internal fun configureDownloadFixture(profileId: String?, storage: LocalModelStorage?) {
        check(com.plasticbuild.ripple.BuildConfig.DEBUG)
        check(active?.isActive != true && downloads.activeJob() == null) { "Pause and join downloads before changing a fixture" }
        require((profileId == null) == (storage == null))
        profileId?.let { LocalModelCatalog.requireProfile(it) }
        downloadFixture = if (profileId == null) null else profileId to storage!!
    }
    private fun fixture(profile: LocalModelProfile) = downloadFixture?.takeIf { it.first == profile.id }?.second
    private fun transferBytes(profile: LocalModelProfile) = fixture(profile)?.totalBytes ?: profile.totalBytes
    private fun store(context: Context, profile: LocalModelProfile) = fixture(profile) ?: LocalModelStorage(
        storageDirectory(context, profile), profile.files, profile.revision)
    internal fun storageDirectory(context: Context, profile: LocalModelProfile) =
        File(context.applicationContext.noBackupFilesDir, "local-vision/${profile.directoryName}")
    @JvmStatic @Synchronized fun selectedProfile(context: Context): LocalModelProfile {
        migrateRemovedLiteRt(context)
        val prefs = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        val saved = prefs.all[SELECTED_PROFILE] as? String
        val id = LocalModelCatalog.migratedSelection(saved)
        profiles.firstOrNull { it.id == id }?.let {
            if (id != saved) prefs.edit().putString(SELECTED_PROFILE, it.id).apply()
            return it
        }
        // Existing verified Qwen installations keep their pack. Fresh installs
        // start at the smallest option; choosing it never starts a download.
        val initial = if (store(context, LocalModelCatalog.quality).installed()) LocalModelCatalog.quality else LocalModelCatalog.smallestProfile
        val automatic = automatic(context)
        // Preserve unknown/future or malformed values; their effective fallback need not erase them.
        if (!prefs.contains(SELECTED_PROFILE)) {
            val edit = prefs.edit().putString(SELECTED_PROFILE, initial.id)
            if (!prefs.contains(AUTOMATIC)) edit.putBoolean(AUTOMATIC, automatic)
            edit.apply()
        }
        return initial
    }
    @JvmStatic fun selectedRevision(context: Context): String = selectedProfile(context).let {
        if (it.id == "quality") it.revision else "${it.id}:${it.revision}"
    }
    @JvmStatic @JvmOverloads @Synchronized fun selectProfile(context: Context, profileId: String, preserveDownloadQueue: Boolean = false): Job {
        val profile = LocalModelCatalog.requireProfile(profileId)
        val app = context.applicationContext
        if (selectedProfile(app).id != profile.id || automatic(app)) {
            // Saving the setup form may preserve a previously approved all-pack
            // queue. Ordinary model selection still pauses every download.
            val keepTransfer = preserveDownloadQueue && (downloads.activeJob() != null ||
                (active?.isActive == true && activeKind == "download" && activeProfile == profile.id))
            if (!keepTransfer) {
                cancel()
                activeProfile = null; activeKind = null
            }
            // Cancels queued preparation too, not just the current native decode.
            LocalVisionRuntime.stop(app)
            app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putString(SELECTED_PROFILE, profile.id).putBoolean(AUTOMATIC, false).apply()
            selections.value++
        }
        return refresh(app)
    }
    /** Menu gesture only; setup forms and downloads keep preference-only selection. */
    internal fun selectAndPrepareProfile(context: Context, profileId: String) {
        selectProfile(context, profileId)
        LocalVisionRuntime.prepareManualSelection(context, profileId)
    }

    private fun state(profile: LocalModelProfile, phase: LocalModelPhase = LocalModelPhase.IDLE, bytes: Long = 0L, message: String? = null) =
        LocalModelStatus(phase, bytes, transferBytes(profile), message, profile.id)

    /** Cheap manifest/length check. SHA-256 is checked before installation, never on the UI thread. */
    @JvmStatic @JvmOverloads fun installedModel(context: Context, profileId: String = selectedProfile(context).id): LocalModelFiles? {
        val profile = LocalModelCatalog.requireProfile(profileId)
        return installedFiles(context, profile)
    }

    /** Removal/accounting only: a returned tombstone is not an inference or download admission. */
    @JvmStatic fun installedStorageModel(context: Context, profileId: String): LocalModelFiles? =
        installedFiles(context, LocalModelCatalog.storageProfile(profileId))

    private fun installedFiles(context: Context, profile: LocalModelProfile): LocalModelFiles? {
        val store = store(context, profile)
        return if (store.installed()) LocalModelFiles(store.path(profile.files[0]).absolutePath,
            if (profile.supportsImages) store.path(profile.files[1]).absolutePath else "") else null
    }

    /** Bytes already on disk for one pack (complete or partial files); a length check only, never a download. */
    internal fun downloadedBytes(context: Context, profileId: String): Long = store(context, LocalModelCatalog.storageProfile(profileId)).downloaded()

    @JvmStatic @JvmOverloads @Synchronized fun download(context: Context, profileId: String = selectedProfile(context).id): Job {
        val profile = LocalModelCatalog.requireProfile(profileId)
        require(selectedProfile(context).id == profile.id) { "Select this model before downloading it" }
        return startDownload(context, profile)
    }

    internal const val NPU_QUEUE_BUSY = "Other model downloads are in progress. Pause them before downloading the Gemma NPU model."
    internal const val GENIEX_QUEUE_BUSY = "Other model downloads are in progress. Pause them before downloading the GenieX qualification model."

    /** An explicit pack download does not commit a setup form's model choice. */
    @JvmStatic @Synchronized fun downloadPack(context: Context, profileId: String): Job {
        val profile = LocalModelCatalog.requireProfile(profileId)
        // The standard queue never includes these NPU qualification packs. A stale UI click
        // must not silently return an unrelated queue's job without requesting the exact pack.
        check((profile.id != LiteRtNpuPolicy.PROFILE_ID && profile.id != RustInferenceNpuPolicy.PROFILE_ID) || downloads.activeJob() == null) {
            if (profile.id == RustInferenceNpuPolicy.PROFILE_ID) GENIEX_QUEUE_BUSY else NPU_QUEUE_BUSY
        }
        return startDownload(context, profile)
    }

    @Synchronized private fun startDownload(context: Context, profile: LocalModelProfile): Job {
        ModelDownloadWork.checkRestoringRequest(context)
        downloads.activeJob()?.let { return it } // The explicit all-pack queue already owns this pack.
        active?.takeIf { it.isActive && activeProfile == profile.id && activeKind == "download" }?.let { return it }
        cancel()
        val app = context.applicationContext
        val ticket = tracker.begin(profile)
        val background = try {
            ModelDownloadWork.begin(app, ModelDownloadKind.LOCAL_AI, profile.id, persistent = fixture(profile) == null)
        } catch (failure: Exception) {
            tracker.publish(ticket, state(profile, LocalModelPhase.ERROR,
                message = failure.message ?: "Background download could not start. Reopen Ripple and resume."))
            return scope.launch(start = CoroutineStart.LAZY) {}.also {
                active = it; activeProfile = profile.id; activeKind = "download"; it.start()
            }
        }
        return scope.launch(start = CoroutineStart.LAZY) {
            mutex.withLock {
                val store = store(app, profile)
                try {
                    background.awaitReady()
                    tracker.publish(ticket, state(profile, LocalModelPhase.DOWNLOADING, store.downloaded()))
                    store.install(onConnection = { connection.set(it) }) { phase, bytes ->
                        tracker.publish(ticket, state(profile, phase, bytes))
                    }
                    installationChanged()
                    tracker.publish(ticket, state(profile, LocalModelPhase.READY, transferBytes(profile)))
                } catch (cancelled: CancellationException) {
                    tracker.publish(ticket, state(profile, bytes = store.downloaded(), message = "Download paused. Resume when ready."))
                    throw cancelled
                } catch (failure: Exception) {
                    if (!currentCoroutineContext().isActive) {
                        tracker.publish(ticket, state(profile, bytes = store.downloaded(), message = "Download paused. Resume when ready."))
                        throw CancellationException("Model download paused").apply { initCause(failure) }
                    }
                    tracker.publish(ticket, state(profile, LocalModelPhase.ERROR, store.downloaded(), LocalModelStorageRecovery.failureMessage(failure, "Model download failed. Try again.")))
                } finally { connection.getAndSet(null)?.disconnect() }
            }
        }.also {
            active = it; activeProfile = profile.id; activeKind = "download"
            background.bind(it) { connection.getAndSet(null)?.disconnect() }
            it.start()
        }
    }

    @JvmStatic @Synchronized fun cancel() {
        ModelDownloadWork.revoke(ModelDownloadKind.LOCAL_AI)
        downloads.pause()
        active?.cancel()
        connection.getAndSet(null)?.disconnect()
    }

    /** Explicit standard-pack download; larger optional models need their own reviewed action. */
    @JvmStatic @Synchronized fun downloadAll(context: Context): Job {
        ModelDownloadWork.checkRestoringRequest(context)
        check(downloadFixture == null) { "Synthetic download fixtures support one model at a time" }
        downloads.activeJob()?.let { return it }
        val app = context.applicationContext
        val selectedBefore = selectedProfile(app) // Resolve a fresh-install default before new packs can affect it.
        val packs = standardProfiles // Freeze the reviewed bundle for this queue.
        val previous = active?.takeIf { it.isActive }
        val background = runCatching { ModelDownloadWork.begin(app, ModelDownloadKind.LOCAL_AI, ModelDownloadRequest.ALL_LOCAL) }
        val ticket = tracker.begin(selectedBefore)
        val initial = LocalModelDownloadPlan(LocalModelDownloadPhase.DOWNLOADING,
            total = packs.size, totalBytes = packs.sumOf { it.totalBytes },
            message = if (previous != null) "Waiting for the current model task…" else "Preparing model downloads…")
        return downloads.start(scope, initial) { update ->
            background.getOrThrow().awaitReady()
            // Let an existing single-pack download finish; skip it after its verified commit.
            previous?.join()
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                try {
                    val targets = packs.map { profile ->
                        val modelStore = store(app, profile)
                        LocalModelDownloadTarget(profile.id, profile.totalBytes, modelStore::installed, modelStore::downloaded) { progress ->
                            modelStore.install(onConnection = { connection.set(it) }) { phase, bytes ->
                                publishQueueProgress(app, ticket, state(profile, phase, bytes))
                                progress(phase, bytes)
                            }
                            installationChanged()
                            publishQueueProgress(app, ticket, state(profile, LocalModelPhase.READY, profile.totalBytes))
                        }
                    }
                    LocalModelDownloadRunner.run(targets, update)
                } finally {
                    connection.getAndSet(null)?.disconnect()
                    refreshQueueSelection(app, ticket)
                }
            }
        }.also { job -> background.getOrNull()?.bind(job) { connection.getAndSet(null)?.disconnect() } }
    }

    @JvmStatic fun pauseAll() = cancel()
    @Synchronized private fun publishQueueProgress(context: Context, ticket: Long, value: LocalModelStatus) {
        if (selectedProfile(context).id == value.profileId) tracker.publishQueueSelection(ticket, value)
    }
    @Synchronized private fun refreshQueueSelection(context: Context, ticket: Long) {
        val selected = selectedProfile(context)
        val selectedStore = store(context, selected)
        tracker.publishQueueSelection(ticket, if (selectedStore.installed()) state(selected, LocalModelPhase.READY, transferBytes(selected))
            else state(selected, bytes = selectedStore.downloaded()))
    }
    /** Cheap verified-marker/length checks only; this never downloads or switches a model. */
    @JvmStatic fun missingProfiles(context: Context): List<LocalModelProfile> =
        profiles.filter { installedModel(context, it.id) == null }

    @JvmStatic @Synchronized fun refresh(context: Context): Job {
        downloads.activeJob()?.let { return it }
        val app = context.applicationContext
        val profile = selectedProfile(app)
        // A setup download may target another pack without changing the saved
        // model. Opening Settings must retain its progress and cancellation owner.
        active?.takeIf { (it.isActive && activeProfile == profile.id) ||
            (activeKind == "download" && status.value.profileId == activeProfile) }?.let { return it }
        val ticket = tracker.begin(profile)
        return scope.launch(start = CoroutineStart.LAZY) { mutex.withLock {
            val store = store(app, profile)
            tracker.publish(ticket, if (store.installed()) state(profile, LocalModelPhase.READY, transferBytes(profile))
                else state(profile, bytes = store.downloaded()))
        } }.also { active = it; activeProfile = profile.id; activeKind = "refresh"; it.start() }
    }

    /** No cancellation or inference side effects: a stale discard request is refused. */
    suspend fun discardPartial(context: Context, profileId: String): Unit = withContext(Dispatchers.IO) {
        val profile = LocalModelCatalog.requireProfile(profileId)
        val app = context.applicationContext
        val coroutine = currentCoroutineContext()
        // Do not queue a destructive action behind a newly started model operation.
        if (!mutex.tryLock()) throw IOException("Model files are busy. Pause downloads and try again.")
        try {
            synchronized(this@LocalModelManager) {
                coroutine.ensureActive()
                // Download/select/delete entry points use this same monitor. Recheck
                // while holding it, and keep it through this short known-file deletion.
                val modelStore = store(app, profile)
                LocalModelStorageRecovery.requirePartialDiscard(
                    installed = modelStore.installed(),
                    working = downloads.activeJob() != null || active?.isActive == true)
                ModelDownloadWork.revoke(ModelDownloadKind.LOCAL_AI, app)
                modelStore.delete()
                // Only after a permitted discard can stale queue counts be cleared.
                downloads.reset()
                installationChanged()
                val selected = selectedProfile(app)
                val selectedStore = store(app, selected)
                val ticket = tracker.begin(selected)
                tracker.publish(ticket, if (selectedStore.installed()) state(selected, LocalModelPhase.READY, transferBytes(selected))
                    else state(selected, bytes = selectedStore.downloaded()))
            }
        } finally { mutex.unlock() }
    }

    @JvmStatic @JvmOverloads @Synchronized fun delete(context: Context, profileId: String = selectedProfile(context).id): Job {
        val profile = LocalModelCatalog.storageProfile(profileId)
        ModelDownloadWork.revoke(ModelDownloadKind.LOCAL_AI, context)
        cancel()
        downloads.reset()
        val app = context.applicationContext
        val selected = selectedProfile(app)
        val modelStore = store(app, profile)
        if (selected.id == profile.id) LocalVisionRuntime.stop(app)
        val ticket = tracker.begin(selected)
        return scope.launch(start = CoroutineStart.LAZY) { mutex.withLock {
            try {
                val originalPath = modelStore.path(profile.files[0]).absolutePath
                val projectorPath = if (profile.supportsImages) modelStore.path(profile.files[1]).absolutePath else ""
                if (profile.id == DirectOrcaPreparation.PROFILE) {
                    // Preparation retirement wraps BOTH derived cleanup and original removal.
                    // The inference key remains the original path even when native loaded Q8.
                    DirectOrcaModelPreparation.get(app).deleteAfterPreparationRetires { removeDerived ->
                        LocalVisionRuntime.withModelReleased(originalPath, projectorPath) {
                            removeDerived(); modelStore.delete()
                        }
                    }
                } else LocalVisionRuntime.withModelReleased(originalPath, projectorPath) { modelStore.delete() }
                val selectedStore = store(app, selected)
                tracker.publish(ticket, if (selectedStore.installed()) state(selected, LocalModelPhase.READY, transferBytes(selected))
                    else state(selected, bytes = selectedStore.downloaded()))
            } catch (failure: IOException) { tracker.publish(ticket, state(selected, LocalModelPhase.ERROR, message = failure.message)) }
            finally { installationChanged() }
        } }.also { active = it; activeProfile = selected.id; activeKind = "delete"; it.start() }
    }
}

internal data class LocalModelFile(val name: String, val size: Long, val sha256: String, val url: String)

/** Kept separate from Android/UI state so resume and integrity paths are testable with tiny files. */
internal class LocalModelStorage(
    private val directory: File,
    private val files: List<LocalModelFile>,
    private val revision: String,
    private val freeSpaceReserve: Long = 64L * 1024L * 1024L,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    internal val totalBytes: Long get() = files.sumOf { it.size }
    init { require(files.isNotEmpty() && files.all { it.name.matches(Regex("[A-Za-z0-9_.-]+")) && it.name != "." && it.name != ".." && it.size > 0L && it.sha256.matches(Regex("[a-f0-9]{64}")) }) }
    fun path(file: LocalModelFile) = File(directory, file.name)
    private fun partial(file: LocalModelFile) = File(directory, file.name + ".part")
    private val marker get() = File(directory, "installed.txt")
    private val manifest get() = revision + "\n" + files.joinToString("\n") { "${it.name}:${it.size}:${it.sha256}" }

    fun installed(): Boolean = try {
        marker.isFile && marker.length() <= 4096L && marker.readText() == manifest && files.all { path(it).isFile && path(it).length() == it.size }
    } catch (_: IOException) { false }

    fun downloaded(): Long = files.sumOf { file ->
        (if (path(file).isFile) path(file).length() else partial(file).length()).coerceIn(0L, file.size)
    }

    suspend fun install(
        onConnection: (HttpURLConnection?) -> Unit = {},
        progress: (LocalModelPhase, Long) -> Unit = { _, _ -> },
    ) {
        if (installed()) return
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create private model storage.")
        if (marker.exists() && !marker.delete()) throw IOException("Could not replace the incomplete model installation.")
        requireSpace(files.sumOf { (it.size - maxOf(path(it).length(), partial(it).length()).coerceAtMost(it.size)).coerceAtLeast(0L) })
        for (file in files) {
            currentCoroutineContext().ensureActive()
            val target = path(file)
            if (target.exists()) {
                progress(LocalModelPhase.VERIFYING, downloaded())
                if (verify(target, file)) continue
                if (!target.delete()) throw IOException("Could not replace a damaged model file.")
            }
            val part = partial(file)
            if (part.length() > file.size && !part.delete()) throw IOException("Could not restart the model download.")
            requireSpace(file.size - part.length())
            if (part.length() < file.size) transfer(file, part, onConnection, progress)
            currentCoroutineContext().ensureActive()
            progress(LocalModelPhase.VERIFYING, downloaded())
            if (!verify(part, file)) {
                part.delete()
                throw IOException("The downloaded model failed its integrity check. Please download it again.")
            }
            if (!part.renameTo(target)) throw IOException("Could not finish installing the downloaded model.")
        }
        currentCoroutineContext().ensureActive()
        val atomic = AtomicFile(marker)
        val output = atomic.startWrite()
        try { output.write(manifest.toByteArray(Charsets.UTF_8)); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
        if (!installed()) throw IOException("Model installation did not complete. Please retry.")
    }

    private fun requireSpace(remaining: Long) {
        if (directory.usableSpace < remaining + freeSpaceReserve)
            throw IOException("Not enough free storage for the offline model. Free at least ${((remaining + freeSpaceReserve) / (1024L * 1024L)) + 1L} MB and retry.")
    }

    private suspend fun transfer(file: LocalModelFile, part: File, onConnection: (HttpURLConnection?) -> Unit, progress: (LocalModelPhase, Long) -> Unit) {
        var url = URL(file.url)
        val offset = part.length()
        var live: HttpURLConnection? = null
        try {
            for (redirect in 0..5) {
                currentCoroutineContext().ensureActive()
                if (url.protocol != "https") throw IOException("The model download requires a secure connection.")
                val request = openConnection(url)
                live = request; onConnection(request)
                currentCoroutineContext().ensureActive()
                request.instanceFollowRedirects = false
                request.connectTimeout = 15000; request.readTimeout = 20000
                request.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0L) request.setRequestProperty("Range", "bytes=$offset-")
                val code = request.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = request.getHeaderField("Location") ?: throw IOException("Model server sent an invalid redirect.")
                    url = URL(url, location)
                    request.disconnect(); live = null; onConnection(null)
                    if (redirect == 5) throw IOException("The model server redirected too many times.")
                    continue
                }
                val append = code == 206 && offset > 0L
                if (code != 200 && code != 206) throw IOException("Model server returned HTTP $code. Please retry later.")
                if (code == 206) {
                    val range = request.getHeaderField("Content-Range") ?: ""
                    val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(range)
                    if (match == null || match.groupValues[1].toLongOrNull() != offset || match.groupValues[3].toLongOrNull() != file.size || match.groupValues[2].toLongOrNull() != file.size - 1L)
                        throw IOException("The model server returned an invalid download range. Please retry.")
                }
                val start = if (append) offset else 0L
                requireSpace(file.size - start)
                val advertised = request.contentLengthLong
                if (advertised >= 0L && advertised != file.size - start) throw IOException("The model server returned an unexpected file size.")
                var written = start
                var lastUpdate = 0L
                request.inputStream.use { input -> FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (written + count > file.size) throw IOException("The model server returned too much data.")
                        output.write(buffer, 0, count); written += count
                        val now = System.nanoTime()
                        if (now - lastUpdate > 100_000_000L) { progress(LocalModelPhase.DOWNLOADING, downloaded()); lastUpdate = now }
                    }
                    output.fd.sync()
                } }
                currentCoroutineContext().ensureActive()
                if (written != file.size) throw IOException("The download was interrupted. Tap Download to resume.")
                progress(LocalModelPhase.DOWNLOADING, downloaded())
                return
            }
        } finally { live?.disconnect(); onConnection(null) }
    }

    private suspend fun verify(file: File, expected: LocalModelFile): Boolean {
        if (!file.isFile || file.length() != expected.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer); if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val digits = "0123456789abcdef"
        val actual = buildString(64) { digest.digest().forEach { append(digits[(it.toInt() ushr 4) and 15]); append(digits[it.toInt() and 15]) } }
        return actual == expected.sha256
    }

    fun delete() {
        val owned = files.flatMap { listOf(path(it), partial(it)) } + listOf(marker, File(marker.path + ".new"), File(marker.path + ".bak"))
        // Marker goes first so partial deletion never advertises a usable model.
        if (marker.exists() && !marker.delete()) throw IOException("Could not remove the offline model. Try again.")
        owned.forEach { if (it.exists() && !it.delete()) throw IOException("Could not remove all offline model files. Try again.") }
    }
}
