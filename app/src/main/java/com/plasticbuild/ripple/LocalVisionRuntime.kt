package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collect
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/** Encoded JPEG/PNG/WebP images belong to the caller and are never modified. */
internal data class LocalVisionMessage(
    val role: String,
    val text: String,
    val images: List<ByteArray> = emptyList(),
)

/** Local Rust inference in an app-owned process. No network or cloud fallback. */
internal object LocalVisionRuntime {
    internal const val MAX_MESSAGES = 48
    internal const val MAX_IMAGES = 4
    internal const val MAX_TEXT_BYTES = 64 * 1024
    internal const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
    internal const val MAX_IMAGE_EDGE = 768
    internal const val DEFAULT_OUTPUT_TOKENS = 256
    internal const val MAX_OUTPUT_TOKENS = 1024
    private const val IDLE_RELEASE_MILLIS = 60_000L
    private val mutex = Mutex()
    private val exclusiveResident = LocalExclusiveResidentGate()
    /** Large capture models retire chat first and keep admission until the private worker is dead. */
    internal suspend fun <T> withExclusiveLocalCompute(context: Context,
        owner: LocalExclusiveResidentGate.Owner, block: suspend () -> T): T = userRequest(context) {
        mutex.withLock {
            check(experimentalOwner.get() == null && directBenchmarkOwner.get() == null) {
                "Finish the local compute experiment before using local vision."
            }
            retireWorker(requireJoin = true)
            currentCoroutineContext().ensureActive()
            exclusiveResident.use(owner, block)
        }
    }
    /** Optional local capture tools share native admission without retiring a useful chat model.
     * The block must return only after its native work, tensors and sessions have actually joined.
     */
    internal suspend fun <T> withAuxiliaryLocalCompute(block: suspend () -> T): T = mutex.withLock {
        exclusiveResident.retirePending()
        currentCoroutineContext().ensureActive()
        block()
    }
    private val preloadPriority = LocalAiPreloadPriority()
    private val pausedState = MutableStateFlow(false)
    val paused = pausedState.asStateFlow()
    @Volatile private var application: Context? = null
    private var directModelResolver: DirectHexagonModelResolver? = null
    private val requests = LocalAiRequestGate { paused ->
        pausedState.value = paused
        application?.getSharedPreferences("circle_custom", 0)?.edit()?.putBoolean("local_ai_stopped", paused)?.apply()
    }
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manualPreparation = LocalModelPreparation(worker)
    private val derivedPreparationUi = MutableStateFlow<LocalModelPreparationState?>(null)
    private val derivedPreparationJob = AtomicReference<Job?>()
    val preparation = if (BuildConfig.DIRECT_HEXAGON_ENABLED)
        combine(manualPreparation.state, derivedPreparationUi) { loading, preparing -> preparing ?: loading }
            .stateIn(worker, SharingStarted.Eagerly, manualPreparation.state.value)
        else manualPreparation.state
    private val loadingState = MutableStateFlow(false)
    val loadingAndWarming = loadingState.asStateFlow()
    private val loadingRequest = AtomicLong()
    private fun loadingObservation(request: Long, observation: RustInferenceWorkerObservation) {
        if (activeRequest.get() != request) return
        when (observation.stage) {
            RustInferenceWorkerStage.LOAD_START -> { loadingRequest.set(request); loadingState.value = true }
            RustInferenceWorkerStage.LOAD_END -> Unit // The load may still be warming before generation starts.
            RustInferenceWorkerStage.GENERATE_START -> finishLoading(request)
        }
    }
    private fun finishLoading(request: Long) {
        if (loadingRequest.compareAndSet(request, 0L)) loadingState.value = false
    }
    private val requestIds = AtomicLong()
    private val activeRequest = AtomicLong()
    private class GenerationOwner(val id: Long, private val job: Job?) {
        val cancelled = AtomicBoolean(false)
        fun cancel() {
            cancelled.set(true)
            job?.cancel(CancellationException("Local AI request cancelled"))
        }
        fun check() { if (cancelled.get()) throw CancellationException("Local AI request cancelled") }
    }
    private val generationOwner = AtomicReference<GenerationOwner?>()
    private val activeBackground = AtomicReference<BackgroundResponsePermit?>()
    @Volatile private var uiHidden = false
    private val autoExploration = AutomaticVulkanExplorationQuota()
    @Volatile private var pendingVulkanCapability: RustInferenceWorkerClient? = null
    // Issued only after an independently completed ordinary retirement, never from initial null fields.
    private var naturalEmptyRevision = 0L
    private var emptyRevisions = 0L
    private class AutoServingTrial(val claim: AutomaticVulkanExplorationQuota.Claim,
        val attempt: AutomaticVulkanAttempt, val client: RustInferenceWorkerClient,
        private val model: RustInferenceWorkerModel, private val residentOwner: Long,
        val guard: AutomaticVulkanServingGuard) {
        var succeeded = false
        suspend fun admit() { guard.admit(client.hasResidentModel(model, residentOwner)) }
    }
    private data class LoadedModel(val model: String, val projector: String, val request: Long) {
        var conversationOwner: LocalInferenceConversationOwner? = null // Set before publication only.
    }
    internal class RetirementWitness internal constructor(internal val state: Any)
    private data class RetirementState(val client: RustInferenceWorkerClient, val loaded: LoadedModel)
    private val loadedModel = AtomicReference<LoadedModel?>()
    @Volatile private var idleRelease: Job? = null
    @Volatile private var backgroundRelease: Job? = null
    @Volatile private var inferenceClient: RustInferenceWorkerClient? = null
    private var inferenceIdentity: LocalWorkerIdentity? = null
    @Volatile private var initialized = false
    private class ExperimentalOwner(val owner: GenerationOwner, val tasker: RustInferenceWorkerClient,
        val answer: RustInferenceWorkerClient, val files: List<LocalModelFiles>) {
        fun cancel() { owner.cancel(); tasker.cancelActive(); answer.cancelActive() }
    }
    private val experimentalOwner = AtomicReference<ExperimentalOwner?>()
    private class DirectBenchmarkOwner(val admission: LocalAiExperimentAdmission, val owner: GenerationOwner,
        val files: LocalModelFiles) {
        @Volatile var client: RustInferenceWorkerClient? = null
        fun cancel() { owner.cancel(); client?.cancelActive() }
    }
    private val directBenchmarkOwner = AtomicReference<DirectBenchmarkOwner?>()
    fun cancelExperimental() { experimentalOwner.get()?.cancel(); directBenchmarkOwner.get()?.cancel() }

    /** Call once from application/main UI setup. Native weights are not loaded here. */
    @Synchronized fun initialize(context: Context) {
        if (initialized) return
        val app = context.applicationContext as? Application ?: return
        initialized = true
        application = app
        if (BuildConfig.DIRECT_HEXAGON_ENABLED) directModelResolver = DirectHexagonModelResolver(app)
        if (BuildConfig.DIRECT_HEXAGON_ENABLED) worker.launch(start = CoroutineStart.UNDISPATCHED) {
            DirectOrcaModelPreparation.get(app).state.collect { state ->
                derivedPreparationUi.value = when (state.phase) {
                    DirectOrcaPreparation.Phase.PREPARING, DirectOrcaPreparation.Phase.STOPPING ->
                        LocalModelPreparationState(DirectOrcaPreparation.PROFILE, LocalModelPreparationPhase.LOADING,
                            operation = LocalModelPreparationOperation.PREPARE_FILES,
                            stopping = state.phase == DirectOrcaPreparation.Phase.STOPPING)
                    DirectOrcaPreparation.Phase.ERROR -> LocalModelPreparationState(DirectOrcaPreparation.PROFILE,
                        LocalModelPreparationPhase.ERROR, operation = LocalModelPreparationOperation.PREPARE_FILES)
                    else -> null // A prepared file is not a loaded/ready inference model.
                }
            }
        }
        if (app.getSharedPreferences("circle_custom", 0).getBoolean("local_ai_stopped", false)) {
            requests.stop()
        }
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() { requests.cancelForMemoryPressure(); release() }
            override fun onTrimMemory(level: Int) {
                when (LocalMemoryTrimPolicy.action(level, activeBackground.get()?.active() == true)) {
                    LocalMemoryTrimPolicy.Action.RELEASE -> {
                        requests.cancelForMemoryPressure()
                        release()
                    }
                    LocalMemoryTrimPolicy.Action.LEAVE_FOREGROUND -> {
                        autoExploration.park()
                        pendingVulkanCapability?.cancelActive()
                        requests.leaveForeground()
                        cancelManualPreparation()
                        cancelExperimental()
                        if (activeBackground.get()?.active() != true) release()
                    }
                    LocalMemoryTrimPolicy.Action.KEEP -> Unit
                }
            }
        })
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private val visible = LocalActivityVisibility()
            override fun onActivityStarted(activity: Activity) {
                visible.start(activity)
                autoExploration.foregroundObserved(android.os.SystemClock.elapsedRealtime())
                uiHidden = false
                backgroundRelease?.cancel()
            }
            override fun onActivityStopped(activity: Activity) {
                // Initialization can happen after the first Activity's onStart. Removing
                // an unknown host must not decrement another visible Activity's count.
                if (visible.stop(activity, activity.isChangingConfigurations)) {
                    uiHidden = true
                    autoExploration.park()
                    pendingVulkanCapability?.cancelActive()
                    requests.leaveForeground()
                    cancelManualPreparation()
                    cancelExperimental()
                    if (activeBackground.get()?.active() != true) cancel()
                    backgroundRelease?.cancel()
                    val leaving = loadedModel.get()
                    backgroundRelease = worker.launch {
                        delay(1_500)
                        mutex.withLock {
                            // Returning to the app may already have started a new request.
                            // A stale exit timer must never cancel or unload that request.
                            if (activeRequest.get() == 0L && loadedModel.get() === leaving) {
                                retireWorker()
                            }
                        }
                    }
                }
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /** Wrap once around a new explicit local action, before OCR or attachment preparation. */
    suspend fun <T> userRequest(context: Context, block: suspend () -> T): T {
        initialize(context)
        interruptManualPreparation()
        val timingScope = LocalComputeTimingScope.explicitUser(currentCoroutineContext()[LocalComputeTimingScope])
        return preloadPriority.foreground { requests.operation(explicitUser = true) { withContext(timingScope) { block() } } }
    }

    /** Optional capture preparation cannot clear Stop and yields to explicit local work. */
    suspend fun <T> preloadRequest(context: Context, key: String, block: suspend () -> T): T {
        initialize(context)
        return preloadPriority.preload(key) { withContext(LocalComputeTimingScope.excluded()) { requests.operation(block = block) } }
    }

    fun promotePreload(key: String) { preloadPriority.promote(key) }

    /** Opted-in idle maintenance never re-enables Local AI after the user stops it. */
    suspend fun <T> automaticRequest(context: Context, block: suspend () -> T): T {
        initialize(context)
        return withContext(LocalComputeTimingScope.excluded()) { requests.operation(automatic = true, block = block) }
    }

    /** Helpers inherit the user's original ticket; they never wake a stopped engine. */
    suspend fun <T> helperRequest(context: Context, block: suspend () -> T): T {
        initialize(context)
        return withContext(LocalComputeTimingScope.excluded()) { requests.continueOperation(block) }
    }

    /** Continue the already owned primary/helper phase; never clear Stop or acquire a new ticket. */
    internal suspend fun <T> assistantPhaseRequest(context: Context, primary: ChatProvider,
        invoked: ChatProvider, phase: AssistantHelpPhase, block: suspend () -> T): T {
        initialize(context)
        return LocalComputeTimingScope.assistantPhase(primary.isLocal, primary == invoked, phase) {
            requests.continueOperation(block)
        }
    }

    fun stop(context: Context) {
        initialize(context)
        requests.stop()
        release()
    }

    internal enum class TextAdmissionPhase { PREFLIGHT, DISPATCH }
    private val textAdmissionObserverLock = Any()
    @Volatile private var textAdmissionObserver: ((TextAdmissionPhase, LocalTextModelAdmission.Decision) -> Unit)? = null
    internal fun observeTextAdmissionForTest(context: Context,
        observer: (TextAdmissionPhase, LocalTextModelAdmission.Decision) -> Unit): java.io.Closeable {
        check(BuildConfig.DEBUG && context.packageName == "com.plasticbuild.ripple.qa59" &&
            application?.packageName == context.packageName && context.applicationInfo.uid == android.os.Process.myUid())
        synchronized(textAdmissionObserverLock) {
            check(textAdmissionObserver == null)
            textAdmissionObserver = observer
        }
        return java.io.Closeable { synchronized(textAdmissionObserverLock) {
            if (textAdmissionObserver === observer) textAdmissionObserver = null
        } }
    }

    /** Preflight credit requires exact managed files and the idle joined generation, never a last-used label alone. */
    internal suspend fun verifiedResidentChatProfile(context: Context, available: Map<String, LocalModelFiles>): String? {
        val client = inferenceClient ?: return null
        val prior = loadedModel.get() ?: return null
        if (activeRequest.get() != 0L || experimentalOwner.get() != null) return null
        val entry = available.entries.singleOrNull {
            it.value.modelPath == prior.model && it.value.projectorPath == prior.projector
        } ?: return null
        val profile = LocalModelCatalog.fusionCandidates.singleOrNull { it.id == entry.key } ?: return null
        if (LocalModelManager.installedModel(context, profile.id) != entry.value) return null
        val assets = RustInferenceModelAssets.resolve(context, entry.value.modelPath, entry.value.projectorPath)
        if (assets.profile != RustInferenceWorkerProfile.forCatalogId(profile.id)) return null
        val expected = LocalComputePolicy.resolve(RustInferenceWorkerModel(assets.profile, entry.value.modelPath,
            entry.value.projectorPath, assets.originalAssets, LocalInferencePreferences.backend(context),
            LocalInferencePreferences.cache(context)), LocalModelManager.automatic(context), LocalFusion.enabled(context))
        val same = client.hasResidentModel(expected, prior.request)
        currentCoroutineContext().ensureActive()
        return profile.id.takeIf { same && inferenceClient === client && loadedModel.get() === prior &&
            activeRequest.get() == 0L && experimentalOwner.get() == null }
    }

    /** Restore only still-authenticated predecessor weights after a same-path attempt never replaced them. */
    private suspend fun restoreProvenWarmPredecessor(current: LoadedModel, prior: LoadedModel?,
        client: RustInferenceWorkerClient?, owner: GenerationOwner): Boolean {
        if (prior == null || client == null || prior.request <= 0L || prior.request >= current.request ||
            prior.model != current.model || prior.projector != current.projector) return false
        val currentJob = currentCoroutineContext()[Job]
        fun owns() = currentJob?.isActive == true && !owner.cancelled.get() && owner.id == current.request &&
            generationOwner.get() === owner && activeRequest.get() == current.request &&
            loadedModel.get() === current && inferenceClient === client && experimentalOwner.get() == null
        if (!owns()) return false
        // Only a bounded main-thread state check; no IPC, new inference, loading or cancellation.
        return withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
            val retained = client.hasResidentGeneration(prior.request, prior.model, prior.projector)
            retained && owns() && loadedModel.compareAndSet(current, prior)
        }
    }

    private fun requireDirectResources(context: Context, profile: LocalModelProfile, shape: DirectHexagonAdmission.Shape,
        authenticatedResident: Boolean = false) {
        val wire = if (profile.supportsImages) RustInferenceWorkerProfile.forCatalogId(profile.id)
            else RustInferenceModelAssets.nativeTextProfile(profile.id)
        val decision = DirectHexagonAdmission.evaluate(profile, shape, LocalDeviceResources.read(context), authenticatedResident,
            DirectHexagonAdmission.operatingPoint(wire))
        check(decision.accepted) { decision.message() }
    }

    /** Under the existing inference/delete mutex, BEFORE client LOAD/watchdog. Never converts. */
    private fun requireDirectPrepared(model: RustInferenceWorkerModel, current: () -> Unit) {
        current()
        if (model.profile == RustInferenceWorkerProfile.ORCAMINI7)
            checkNotNull(directModelResolver).resolve(model, current)
        current()
    }

    /** Dispatch repeats resource admission after READY; a stale witness gets only the original cold budget. */
    private fun requireRoutedPhotoResources(context: Context, profile: LocalModelProfile,
        task: LocalModelTask, same: Boolean, hasImages: Boolean = false) {
        val decision = LocalFusionAdmission.photoDispatch(profile, task, hasImages,
            LocalDeviceResources.read(context), same)
        check(decision.choice != null) { requireNotNull(decision.rejection).message() }
    }

    /** Manager preflight is advisory; generation/PREPARE repeats this under the runtime mutex. */
    internal suspend fun requireTextModelAdmission(context: Context, profile: LocalModelProfile,
        files: LocalModelFiles, task: LocalModelTask, model: RustInferenceWorkerModel? = null) {
        check(LocalModelCatalog.requireProfile(profile.id) === profile && !profile.supportsImages)
        check(LocalModelManager.installedModel(context, profile.id) == files) { "The selected model installation changed. Try again." }
        val client = inferenceClient
        val identity = model ?: if (client != null && experimentalOwner.get() == null) {
            RustInferenceModelAssets.resolve(context, files.modelPath, files.projectorPath).let {
                LocalComputePolicy.resolve(RustInferenceWorkerModel(it.profile, files.modelPath, files.projectorPath, it.originalAssets,
                    LocalInferencePreferences.backend(context), LocalInferencePreferences.cache(context)),
                    LocalModelManager.automatic(context), LocalFusion.enabled(context))
            }
        } else null
        val same = if (client != null && identity != null &&
            (identity.backend == RustInferenceWorkerBackend.CPU || identity.backend == RustInferenceWorkerBackend.VULKAN) &&
            experimentalOwner.get() == null) {
            check(identity.profile == RustInferenceModelAssets.nativeTextProfile(profile.id) &&
                identity.model == files.modelPath && identity.projector == files.projectorPath &&
                identity.cache == LocalInferencePreferences.cache(context))
            client.hasResidentModel(identity) && inferenceClient === client
        } else false
        if (identity?.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) {
            check(task != LocalModelTask.VISION) { "This model requires a text request without photos." }
            val directResident = client?.hasDirectResidentModel(identity) == true
            requireDirectResources(context, profile, DirectHexagonAdmission.Shape(DirectHexagonPolicy.context(identity.profile), emptyList(), 2), directResident)
        } else requireTextModelResources(context, profile, task, same, TextAdmissionPhase.PREFLIGHT)
    }

    private fun requireTextModelResources(context: Context, profile: LocalModelProfile,
        task: LocalModelTask, same: Boolean, phase: TextAdmissionPhase) {
        check(LocalModelCatalog.requireProfile(profile.id) === profile && !profile.supportsImages)
        val decision = LocalTextModelAdmission.evaluate(profile, task, LocalDeviceResources.read(context), same)
        if (BuildConfig.DEBUG && application?.packageName == "com.plasticbuild.ripple.qa59") {
            try { textAdmissionObserver?.invoke(phase, decision) } catch (_: Throwable) { }
        }
        check(decision.accepted) { decision.message() }
    }

    /** Explicit installed manual selection loads once without a prompt or generated tokens. */
    fun prepareManualSelection(context: Context, profileId: String) {
        initialize(context)
        val app = application ?: return
        if (!LocalModelPreparation.eligible(LocalModelManager.automatic(app), LocalFusion.enabled(app),
                LocalModelManager.installedModel(app, profileId) != null) || LocalModelManager.selectedProfile(app).id != profileId) return
        val requestedBackend = LocalInferencePreferences.backend(app)
        val requestedProvider = LocalInferencePreferences.npuProvider(app)
        interruptManualPreparation(clearReady = true)
        if (profileId == DirectOrcaPreparation.PROFILE && requestedBackend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) {
            DirectHexagonPolicy.requireEnabled()
            val preparationStamp = requests.capturePreparationStamp()
            val job = worker.launch(start = CoroutineStart.LAZY) {
                val scope = currentCoroutineContext()
                fun selected() {
                    scope.ensureActive()
                    check(!LocalModelManager.automatic(app) && !LocalFusion.enabled(app) &&
                        LocalModelManager.selectedProfile(app).id == profileId &&
                        LocalInferencePreferences.backend(app) == requestedBackend &&
                        LocalInferencePreferences.npuProvider(app) == requestedProvider)
                }
                try {
                    selected()
                    val original = DirectOrcaModelPreparation.captureOriginal(app)
                    withTimeout(DirectOrcaProtocol.MAX_TOTAL_MS) {
                        DirectOrcaModelPreparation.get(app).prepare(original) {
                            selected(); check(DirectOrcaModelPreparation.captureOriginal(app) == original)
                        }
                    }
                    selected()
                    // Only now may the old explicit-inference reservation/mutex/60s LOAD start.
                    startManualSelectionLoad(app, profileId, requestedBackend, requestedProvider) {
                        requests.reserveExplicitPreparation(preparationStamp)
                    }
                } catch (_: TimeoutCancellationException) {
                    derivedPreparationUi.value = LocalModelPreparationState(profileId, LocalModelPreparationPhase.ERROR,
                        operation = LocalModelPreparationOperation.PREPARE_FILES)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    derivedPreparationUi.value = LocalModelPreparationState(profileId, LocalModelPreparationPhase.ERROR,
                        operation = LocalModelPreparationOperation.PREPARE_FILES)
                } finally { derivedPreparationJob.compareAndSet(scope[Job], null) }
            }
            derivedPreparationJob.set(job); job.start()
            return
        }
        startManualSelectionLoad(app, profileId, requestedBackend, requestedProvider)
    }

    private fun stillSelectedForDirect(app: Context, profileId: String, backend: RustInferenceWorkerBackend) {
        check(!LocalModelManager.automatic(app) && !LocalFusion.enabled(app) &&
            LocalModelManager.selectedProfile(app).id == profileId && LocalInferencePreferences.backend(app) == backend)
    }

    private fun startManualSelectionLoad(app: Context, profileId: String, requestedBackend: RustInferenceWorkerBackend,
        requestedProvider: LocalNpuProvider, admission: () -> LocalAiPreparationAdmission = requests::reserveExplicitPreparation) {
        manualPreparation.start(profileId, admission) {
            withContext(Dispatchers.IO) {
                suspend fun stillSelected() {
                    check(!LocalModelManager.automatic(app) && !LocalFusion.enabled(app) && LocalModelManager.selectedProfile(app).id == profileId &&
                        LocalInferencePreferences.backend(app) == requestedBackend && LocalInferencePreferences.npuProvider(app) == requestedProvider)
                    currentCoroutineContext().ensureActive()
                }
                stillSelected()
                val resolved = LocalModelManager.resolveForTask(app, LocalModelTask.CHAT)
                    ?: error("Install the selected model before loading")
                check(resolved.profile.id == profileId)
                val files = resolved.files
                mutex.withLock {
                    stillSelected()
                    check(LocalModelManager.installedModel(app, profileId) == files)
                    requireModelFile(files.modelPath)
                    if (files.projectorPath.isNotEmpty()) requireModelFile(files.projectorPath)
                    val assets = RustInferenceModelAssets.resolve(app, files.modelPath, files.projectorPath)
                    val concrete = LocalComputePolicy.resolve(RustInferenceWorkerModel(assets.profile, files.modelPath, files.projectorPath,
                        assets.originalAssets, requestedBackend, LocalInferencePreferences.cache(app)), automaticModel = false, fusion = false)
                    val model = concrete.copy(model = RustInferenceNpuPolicy.modelPath(concrete.backend, concrete.model))
                    LocalNpuPairing.requirePaired(model.profile, model.backend, requestedProvider)
                    RustInferenceWorkerProtocol.validate(model)
                    prepareModelMemory(app, files.modelPath, files.projectorPath)
                    val direct = model.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
                    val directShape = DirectHexagonAdmission.Shape(DirectHexagonPolicy.context(model.profile), emptyList(), 2)
                    if (direct) {
                        requireDirectResources(app, resolved.profile, directShape,
                            inferenceClient?.hasDirectResidentModel(model) == true)
                        val scope = currentCoroutineContext()
                        requireDirectPrepared(model) {
                            scope.ensureActive()
                            check(LocalModelManager.selectedProfile(app).id == profileId &&
                                LocalModelManager.installedModel(app, profileId) == files &&
                                LocalInferencePreferences.backend(app) == requestedBackend)
                        }
                    } else if (!resolved.profile.supportsImages) requireTextModelAdmission(app, resolved.profile, files, LocalModelTask.CHAT, model)
                    stillSelected()
                    idleRelease?.cancel()
                    val request = requestIds.incrementAndGet()
                    val owner = GenerationOwner(request, currentCoroutineContext()[Job])
                    val priorLoaded = loadedModel.get()
                    val priorClient = inferenceClient
                    val manualPhoto = LocalFusionAdmission.manualChatEligible(resolved.profile, LocalModelTask.CHAT)
                    val loadingModel = LoadedModel(files.modelPath, files.projectorPath, request)
                    generationOwner.set(owner)
                    activeRequest.set(request)
                    loadedModel.set(loadingModel)
                    try {
                        stillSelected(); owner.check()
                        val client = ensureWorker(app, LocalWorkerIdentity.of(model))
                        client.prepare(model, 60_000L, request,
                            admitModel = when {
                                direct -> { _ ->
                                    owner.check()
                                    check(activeRequest.get() == request && generationOwner.get() === owner &&
                                        LocalModelManager.installedModel(app, profileId) == files)
                                }
                                !resolved.profile.supportsImages -> { same ->
                                    requireTextModelResources(app, resolved.profile, LocalModelTask.CHAT, same, TextAdmissionPhase.DISPATCH)
                                }
                                manualPhoto -> { same ->
                                    owner.check()
                                    check(activeRequest.get() == request && generationOwner.get() === owner && experimentalOwner.get() == null)
                                    check(LocalModelManager.installedModel(app, resolved.profile.id) == files) { "The selected model installation changed. Try again." }
                                    val sameFiles = priorLoaded?.let { it.model == files.modelPath && it.projector == files.projectorPath } == true
                                    requireRoutedPhotoResources(app, resolved.profile, LocalModelTask.CHAT,
                                        same && sameFiles && priorClient === client && inferenceClient === client)
                                }
                                else -> null
                            }, expectedResidentOwner = if (manualPhoto) priorLoaded?.request ?: 0L else null,
                            admitDirectModel = if (direct) { same ->
                                owner.check(); stillSelectedForDirect(app, profileId, requestedBackend)
                                check(activeRequest.get() == request && generationOwner.get() === owner &&
                                    LocalModelManager.installedModel(app, profileId) == files)
                                requireDirectResources(app, resolved.profile, directShape, same)
                            } else null)
                        stillSelected(); owner.check()
                        request
                    } finally {
                        try { if (manualPhoto) restoreProvenWarmPredecessor(loadingModel, priorLoaded, priorClient, owner) }
                        catch (_: Exception) { /* No proof means no predecessor credit. */ }
                        finally {
                            generationOwner.compareAndSet(owner, null)
                            activeRequest.compareAndSet(request, 0)
                            scheduleIdleRelease(loadedModel.get()?.request ?: request)
                        }
                    }
                }
            }
        }
    }

    /** onDelta receives new, complete UTF-8 answer text on the main dispatcher. */
    suspend fun generate(
        modelPath: String,
        projectorPath: String,
        systemPrompt: String,
        messages: List<LocalVisionMessage>,
        maxOutputTokens: Int = DEFAULT_OUTPUT_TOKENS,
        onDelta: (String) -> Unit,
    ): String = generateRequest(modelPath, projectorPath, systemPrompt, messages, maxOutputTokens,
        RustInferenceWorkerOutputMode.NONE, null, onDelta = onDelta)

    /** Only a manager-bound route supplies a task hint; legacy/unbound utility callers keep cold admission. */
    internal suspend fun generate(modelPath: String, projectorPath: String, systemPrompt: String,
        messages: List<LocalVisionMessage>, maxOutputTokens: Int = DEFAULT_OUTPUT_TOKENS,
        modelTask: LocalModelTask, samplingPurpose: LocalInferenceSamplingPurpose = LocalInferenceSamplingPurpose.ORDINARY,
        onDelta: (String) -> Unit): String =
        generateRequest(modelPath, projectorPath, systemPrompt, messages, maxOutputTokens,
            RustInferenceWorkerOutputMode.NONE, modelTask, samplingPurpose = samplingPurpose, onDelta = onDelta)

    internal suspend fun generateTaskRoute(modelPath: String, projectorPath: String, systemPrompt: String,
        messages: List<LocalVisionMessage>, maxOutputTokens: Int,
        backend: RustInferenceWorkerBackend = RustInferenceWorkerBackend.CPU): String {
        require(backend in setOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
        return generateRequest(modelPath, projectorPath, systemPrompt, messages, maxOutputTokens,
            RustInferenceWorkerOutputMode.TASK_ROUTE, null, taskRouteBackend = backend) { }
    }

    /** Hidden, installed Fast CPU preparation. It cannot route tools or publish answer deltas. */
    internal suspend fun generateRamblerPreparation(modelPath: String, projectorPath: String, input: String): String =
        generateRequest(modelPath, projectorPath, RamblerPreparer.SYSTEM,
            listOf(LocalVisionMessage("user", input)), RamblerPreparer.OUTPUT_TOKENS,
            RustInferenceWorkerOutputMode.NONE, LocalModelTask.CHAT, ramblerPreparation = true) { }

    private suspend fun generateRequest(modelPath: String, projectorPath: String, systemPrompt: String,
        messages: List<LocalVisionMessage>, maxOutputTokens: Int, outputMode: RustInferenceWorkerOutputMode,
        modelTask: LocalModelTask?, ramblerPreparation: Boolean = false,
        samplingPurpose: LocalInferenceSamplingPurpose = LocalInferenceSamplingPurpose.ORDINARY,
        taskRouteBackend: RustInferenceWorkerBackend = RustInferenceWorkerBackend.CPU,
        onDelta: (String) -> Unit): String = requests.operation { withContext(Dispatchers.IO) {
        val diagnosticTicket = DebugDiagnostics.beginLocal(application,
            currentCoroutineContext()[GhostOnlinePolicy] != null && !GhostOnlinePolicy.active())
        try {
            validateRequest(systemPrompt, messages, maxOutputTokens)
            requireModelFile(modelPath)
            if (projectorPath.isNotEmpty()) requireModelFile(projectorPath)
            interruptManualPreparation(clearReady = true)
            mutex.withLock {
                // Capture before ordinary RAM preparation: it cannot create an exploration opportunity.
                val naturalEmptyAtEntry = naturalEmptyRevision.takeIf { it > 0 && inferenceClient == null &&
                    loadedModel.get() == null && pendingVulkanCapability == null && experimentalOwner.get() == null }
                // A queued request may have waited while a model was deleted.
                requireModelFile(modelPath)
                if (projectorPath.isNotEmpty()) requireModelFile(projectorPath)
                if (outputMode != RustInferenceWorkerOutputMode.TASK_ROUTE && !ramblerPreparation)
                    prepareModelMemory(requireNotNull(application), modelPath, projectorPath)
                idleRelease?.cancel()
                val request = requestIds.incrementAndGet()
                val owner = GenerationOwner(request, currentCoroutineContext()[Job])
                val priorLoaded = loadedModel.get()
                val priorClient = inferenceClient
                generationOwner.set(owner)
                val loadingModel = LoadedModel(modelPath, projectorPath, request)
                loadingModel.conversationOwner = currentCoroutineContext()[LocalInferenceConversationOwner]
                loadedModel.set(loadingModel)
                activeRequest.set(request)
                activeBackground.set(currentCoroutineContext()[BackgroundResponsePermit])
                val images = ArrayList<LocalRgbImage>()
                var autoTrial: AutoServingTrial? = null
                try {
                    val app = requireNotNull(application) { "Initialize Local AI before starting." }
                    owner.check()
                    val continuationRoute = if (!ramblerPreparation && outputMode == RustInferenceWorkerOutputMode.NONE)
                        currentCoroutineContext()[AssistantContinuationRoute] else null
                    val requestedBackend = when {
                        outputMode == RustInferenceWorkerOutputMode.TASK_ROUTE -> taskRouteBackend
                        ramblerPreparation -> RustInferenceWorkerBackend.CPU
                        else -> currentCoroutineContext()[LocalBenchmarkBackend]?.backend
                            ?: continuationRoute?.backend ?: LocalInferencePreferences.backend(app)
                    }
                    continuationRoute?.backend = requestedBackend
                    // One immutable provider choice per request; the worker derives it again from the validated profile only.
                    val requestedProvider = continuationRoute?.provider ?: LocalInferencePreferences.npuProvider(app)
                    continuationRoute?.provider = requestedProvider
                    val metadata = RustInferenceModelAssets.resolve(app, modelPath, projectorPath)
                    if (ramblerPreparation) require(metadata.profile == RustInferenceWorkerProfile.BALANCED &&
                        systemPrompt == RamblerPreparer.SYSTEM && maxOutputTokens == RamblerPreparer.OUTPUT_TOKENS &&
                        outputMode == RustInferenceWorkerOutputMode.NONE && messages.size == 1 &&
                        messages.single().role == "user" && messages.single().images.isEmpty() &&
                        messages.single().text.toByteArray(Charsets.UTF_8).size <= RamblerPolicy.MAX_INPUT_BYTES)
                    val requestedModel = RustInferenceWorkerModel(metadata.profile, modelPath, projectorPath,
                        metadata.originalAssets, requestedBackend,
                        if (outputMode == RustInferenceWorkerOutputMode.TASK_ROUTE || ramblerPreparation) RustInferenceWorkerCache.DENSE
                        else continuationRoute?.cache ?: LocalInferencePreferences.cache(app))
                    continuationRoute?.cache = requestedModel.cache
                    if (!metadata.profile.supportsImages) {
                        require(messages.all { it.images.isEmpty() }) { "This model supports text only. Choose a chat and photo model for images." }
                    }
                    messages.forEach { message ->
                        message.images.forEach { encoded ->
                            currentCoroutineContext().ensureActive()
                            images += decodeImage(encoded)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    owner.check()
                    // Only real user generation teaches compute selection. Ghost and hidden task/preparation
                    // calls do not persist evidence. Neither prompt/image content nor hashes of it are stored.
                    val timing = if (continuationRoute?.concrete == null && samplingPurpose.eligibleForUserComputeEvidence && !ramblerPreparation && outputMode == RustInferenceWorkerOutputMode.NONE &&
                        currentCoroutineContext()[LocalComputeTimingScope]?.eligible == true &&
                        !DirectHexagonPolicy.usesEngine(requestedBackend) && LocalComputeTimingStore.eligible(requestedModel) &&
                        !GhostOnlinePolicy.active())
                        LocalComputeTimingStore.request(app, requestedModel,
                            LocalReplyTokenBudget.textPromptUpperBound(systemPrompt, messages),
                            images.map { it.width.toLong() * it.height },
                            LocalReplyTokenBudget.forConcreteRequest(maxOutputTokens, metadata.profile,
                                RustInferenceWorkerBackend.CPU, systemPrompt, messages)) else null
                    // Read-only exact synthetic evidence; this path never writes user or Ghost samples to V2.
                    val visibleAutomaticRequest = continuationRoute?.concrete == null &&
                        samplingPurpose.eligibleForUserComputeEvidence && requestedBackend == RustInferenceWorkerBackend.AUTOMATIC &&
                        !ramblerPreparation && outputMode == RustInferenceWorkerOutputMode.NONE
                    val directTiming = if (visibleAutomaticRequest &&
                        currentCoroutineContext()[LocalComputeTimingScope]?.eligible == true &&
                        !GhostOnlinePolicy.active()) DirectAutomaticEvidence.request(app, requestedModel,
                            LocalReplyTokenBudget.textPromptUpperBound(systemPrompt, messages), images.map { it.width.toLong() * it.height },
                            LocalReplyTokenBudget.forConcreteRequest(maxOutputTokens, metadata.profile,
                                RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON, systemPrompt, messages)) else null
                    val currentClient = inferenceClient
                    val cpuWarm = (timing != null || directTiming != null) && currentClient?.hasResidentModel(
                        requestedModel.copy(backend = RustInferenceWorkerBackend.CPU)) == true
                    val vulkanWarm = timing != null && currentClient?.hasResidentModel(
                        requestedModel.copy(backend = RustInferenceWorkerBackend.VULKAN)) == true
                    val ghostAutomaticRequest = visibleAutomaticRequest && GhostOnlinePolicy.active()
                    val directWarm = (directTiming != null || ghostAutomaticRequest) && currentClient?.hasDirectResidentModel(
                        requestedModel.copy(backend = RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)) == true
                    // A new prompt bucket (for example OCR selected text) has no completed Direct
                    // benchmark. The exact qualified Bonsai default may supply that bucket; existing
                    // incomplete/failed evidence and all non-Bonsai paths retain their CPU fallback.
                    val qualifiedBonsaiDefault = requestedBackend == RustInferenceWorkerBackend.AUTOMATIC &&
                        LocalComputePolicy.automaticDefault(requestedModel, DirectHexagonAvailability.available()) ==
                            RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
                    var directLearned = if (qualifiedBonsaiDefault && ghostAutomaticRequest)
                        RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
                    else if (qualifiedBonsaiDefault)
                        DirectAutomaticEvidence.chooseOrDefault(app, directTiming, cpuWarm, directWarm,
                            RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
                    else if (directTiming != null) DirectAutomaticEvidence.choose(app, directTiming, cpuWarm, directWarm)
                    else LocalComputePolicy.automaticDefault(requestedModel, DirectHexagonAvailability.available())
                    if (directLearned == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) {
                        // Availability is intersected before committing a backend. No conversion or inference replay.
                        val directCandidate = requestedModel.copy(backend = RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
                        val profile = DirectHexagonPolicy.catalog(directCandidate)
                        try {
                            requireDirectResources(app, profile, DirectHexagonAdmission.Shape(DirectHexagonPolicy.context(metadata.profile),
                                images.map { it.width to it.height }, LocalReplyTokenBudget.forConcreteRequest(maxOutputTokens,
                                    metadata.profile, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON, systemPrompt, messages),
                                LocalReplyTokenBudget.textPromptUpperBound(systemPrompt, messages)), directWarm)
                            val scope = currentCoroutineContext()
                            requireDirectPrepared(directCandidate) { scope.ensureActive(); owner.check() }
                        } catch (failure: Exception) {
                            currentCoroutineContext().ensureActive(); owner.check()
                            if (failure is CancellationException) throw failure
                            directLearned = RustInferenceWorkerBackend.CPU
                        }
                    }
                    val learnedBackend = if (requestedBackend == RustInferenceWorkerBackend.AUTOMATIC) {
                        if (directLearned == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) directLearned
                        else LocalComputeTimingStore.choose(app, timing, cpuWarm, vulkanWarm)
                    } else RustInferenceWorkerBackend.CPU
                    if (requestedBackend == RustInferenceWorkerBackend.AUTOMATIC && learnedBackend == RustInferenceWorkerBackend.CPU && timing != null)
                        autoTrial = prepareAutomaticVulkan(app, requestedModel, timing, naturalEmptyAtEntry,
                            loadingModel, priorLoaded, priorClient, owner, modelTask ?: LocalModelTask.VISION,
                            messages.any { it.images.isNotEmpty() })
                    val concrete = continuationRoute?.concrete?.also { captured ->
                        check(captured.profile == requestedModel.profile && captured.model == requestedModel.model &&
                            captured.projector == requestedModel.projector && captured.originalAssets == requestedModel.originalAssets &&
                            captured.cache == requestedModel.cache) { "The continuation model changed. The partial reply is kept." }
                    } ?: LocalComputePolicy.resolve(requestedModel, LocalModelManager.automatic(app), LocalFusion.enabled(app),
                        automaticBackend = if (autoTrial != null) RustInferenceWorkerBackend.VULKAN else learnedBackend)
                    continuationRoute?.concrete = concrete
                    // Capture exactly once. PREPARE/admission/worker ownership and this GENERATE descriptor
                    // never re-resolve Automatic after selecting a backend for the current request.
                    val backend = concrete.backend
                    LocalNpuPairing.requirePaired(concrete.profile, backend,
                        if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) LocalNpuProvider.DIRECT_HEXAGON else requestedProvider)
                    val iterator = images.iterator()
                    val input = RustInferenceWorkerRequest(concrete.profile, RustInferenceNpuPolicy.modelPath(backend, concrete.model), concrete.projector, concrete.originalAssets,
                        systemPrompt, messages.map { message ->
                            RustInferenceWorkerMessage(if (message.role == "user") RustInferenceWorkerRole.USER else RustInferenceWorkerRole.ASSISTANT,
                                message.text, List(message.images.size) {
                                    iterator.next().let { RustInferenceWorkerImage(it.width, it.height, it.rgb) }
                                })
                        }, LocalReplyTokenBudget.forConcreteRequest(maxOutputTokens, concrete.profile, backend, systemPrompt, messages),
                        sampler = RustInferenceNpuPolicy.sampler(backend, samplingPurpose.sampler(backend, RustInferenceWorkerSampler())),
                        backend=backend,cache=concrete.cache, outputMode=outputMode)
                    RustInferenceWorkerProtocol.validate(input)
                    val textFiles = LocalModelFiles(modelPath, projectorPath)
                    val directProfile = if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
                        DirectHexagonPolicy.catalog(RustInferenceWorkerModel.from(input)) else null
                    val directShape = directProfile?.let { DirectHexagonAdmission.shape(input) }
                    if (directProfile != null) {
                        requireDirectResources(app, directProfile, checkNotNull(directShape),
                            inferenceClient?.hasDirectResidentModel(RustInferenceWorkerModel.from(input), priorLoaded?.request) == true)
                        val scope = currentCoroutineContext()
                        requireDirectPrepared(RustInferenceWorkerModel.from(input)) {
                            scope.ensureActive(); owner.check()
                            check(generationOwner.get() === owner && activeRequest.get() == request &&
                                LocalModelManager.installedModel(app, directProfile.id) == textFiles)
                        }
                    }
                    val manualText = if (directProfile == null && !metadata.profile.supportsImages && !LocalModelManager.automatic(app) && !LocalFusion.enabled(app)) {
                        LocalModelCatalog.profiles.single { !it.supportsImages && LocalModelManager.installedModel(app, it.id) == textFiles }
                            .also { requireTextModelAdmission(app, it, textFiles, LocalModelTask.CHAT, RustInferenceWorkerModel.from(input)) }
                    } else null
                    val admissionTask = modelTask ?: LocalModelTask.VISION
                    val routedPhoto = if (directProfile == null && metadata.profile.supportsImages) {
                        LocalFusionAdmission.routedCandidate(app, metadata.profile, textFiles)?.takeIf {
                            LocalModelManager.automatic(app) || LocalFusion.enabled(app) ||
                                LocalFusionAdmission.manualChatEligible(it, admissionTask)
                        }
                    } else null
                    currentCoroutineContext().ensureActive()
                    owner.check()
                    DebugDiagnostics.dispatch(diagnosticTicket, input.profile, input.backend, input.maxOutputTokens)
                    val budget = currentCoroutineContext()[LocalInferenceBudget]
                    var timingWarm = if (backend == RustInferenceWorkerBackend.VULKAN) vulkanWarm else cpuWarm
                    var dispatched = false
                    val timingStarted = autoTrial?.attempt?.takeIf { it.cold }?.beganMs ?: android.os.SystemClock.elapsedRealtime()
                    val computeTrace = currentCoroutineContext()[LocalComputeTraceScope]?.takeIf {
                        currentCoroutineContext()[LocalComputeTimingScope]?.eligible == true
                    }?.begin(request, input.profile.name, requestedBackend, when {
                        autoTrial != null -> "Automatic: bounded Vulkan timing trial"
                        requestedBackend == RustInferenceWorkerBackend.AUTOMATIC -> "Automatic: capability, timing and resource policy"
                        backend != requestedBackend -> "Requested runtime adjusted by compatibility policy"
                        else -> "Selected runtime"
                    })
                    try {
                        val remaining = budget?.remainingWorkerMs() ?: RustInferenceWorkerProtocol.MAX_TIMEOUT_MS
                        val client = autoTrial?.client ?: ensureWorker(app, LocalWorkerIdentity.of(RustInferenceWorkerModel.from(input)))
                        autoTrial?.admit()
                        autoTrial?.attempt?.beforeGenerate()
                        val result = client.generate(input,
                            if (ramblerPreparation) minOf(remaining, RamblerPreparer.DEADLINE_MILLIS) else if (outputMode == RustInferenceWorkerOutputMode.TASK_ROUTE) minOf(remaining, LocalTaskRouter.DEADLINE_MILLIS) else remaining, request,
                            onObservation = { observation ->
                                loadingObservation(request, observation)
                                computeTrace?.observe(observation)
                                if (diagnosticTicket != null) DebugDiagnostics.observe(diagnosticTicket, observation)
                            }, admitModel = { same ->
                                autoTrial?.guard?.admit(same)
                                // A PREPARE within this same cold request cannot earn warm timing credit.
                                timingWarm = if (autoTrial?.attempt?.cold == true) false else same
                                computeTrace?.admitted(timingWarm)
                                val admission: ((Boolean) -> Unit)? = when {
                                directProfile != null -> { _ ->
                                    owner.check()
                                    check(activeRequest.get() == request && generationOwner.get() === owner &&
                                        LocalModelManager.installedModel(app, directProfile.id) == textFiles)
                                }
                                manualText != null -> { same ->
                                    requireTextModelResources(app, manualText, LocalModelTask.CHAT, same, TextAdmissionPhase.DISPATCH)
                                }
                                routedPhoto != null -> { same ->
                                    owner.check()
                                    check(activeRequest.get() == request && generationOwner.get() === owner && experimentalOwner.get() == null)
                                    val sameFiles = priorLoaded?.let { it.model == modelPath && it.projector == projectorPath } == true
                                    check(LocalModelManager.installedModel(app, routedPhoto.id) == textFiles) { "The selected model installation changed. Try again." }
                                    requireRoutedPhotoResources(app, routedPhoto, admissionTask,
                                        same && sameFiles && priorClient === client && inferenceClient === client,
                                        hasImages = messages.any { it.images.isNotEmpty() })
                                }
                                else -> null
                                }
                                admission?.invoke(same)
                                if (directProfile == null) dispatched = true
                            }, admitDirectModel = if (directProfile != null) { same ->
                                owner.check()
                                check(activeRequest.get() == request && generationOwner.get() === owner &&
                                    LocalModelManager.installedModel(app, directProfile.id) == textFiles)
                                requireDirectResources(app, directProfile, checkNotNull(directShape), same)
                                computeTrace?.admitted(same)
                                dispatched = true
                            } else null, expectedResidentOwner = if (directProfile != null) priorLoaded?.request else if (autoTrial != null) {
                                if (autoTrial?.attempt?.cold == true) request else priorLoaded?.request ?: 0L
                            } else if (routedPhoto != null) priorLoaded?.request ?: 0L else null) { channel, text ->
                            autoTrial?.guard?.check()
                            if (channel == 0) {
                                DebugDiagnostics.firstAnswerDelta(diagnosticTicket)
                                if (text.isNotEmpty()) computeTrace?.firstText()
                                onDelta(text)
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        owner.check()
                        autoTrial?.guard?.check()
                        computeTrace?.finish(result.outputTokens)
                        if (dispatched && result.text.isNotBlank() && result.outputTokens > 0) {
                            autoTrial?.let { trial ->
                                trial.succeeded = true
                                autoExploration.succeeded(trial.claim, client)
                            }
                            val now = System.currentTimeMillis()
                            LocalComputeTimingStore.record(app, if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) null else timing, timingWarm, LocalComputeTimingPolicy.Sample(backend,
                                (android.os.SystemClock.elapsedRealtime() - timingStarted).coerceAtLeast(1L), now,
                                LocalComputeTimingPolicy.Outcome.SUCCESS, result.promptTokens, result.outputTokens), now)
                        }
                        result
                    } catch (failure: RustInferenceWorkerFailure) {
                        currentCoroutineContext().ensureActive()
                        owner.check()
                        val timingOutcome = LocalComputeTimingPolicy.failureOutcome(failure.kind)
                        if (dispatched && timingOutcome != null) {
                            if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
                                DirectAutomaticEvidence.invalidate(app, directTiming)
                            val now = System.currentTimeMillis()
                            LocalComputeTimingStore.record(app, if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) null else timing, timingWarm, LocalComputeTimingPolicy.Sample(backend,
                                (android.os.SystemClock.elapsedRealtime() - timingStarted).coerceIn(1L, LocalComputeTimingPolicy.MAX_DURATION_MS),
                                now, timingOutcome), now)
                        }
                        // Only this exact runtime owner may correlate a child failure with a user turn.
                        throw LocalInferenceFailure.fromCurrentWorker(failure, request)
                    } finally {
                        // Completion is idempotent; a cancellation/error never becomes a success sample.
                        computeTrace?.finish(failed = true)
                    }
                } catch (failure: Throwable) {
                    if (ramblerPreparation) {
                        // A preparation failure cannot start the answer above uncertain native state.
                        // The same mutex owns retirement; no other chat/worker is cancelled here.
                        try { withContext(kotlinx.coroutines.NonCancellable) { retireWorker(requireJoin = true) } }
                        catch (retirement: Throwable) { throw RamblerRetirementFailure(retirement) }
                    }
                    throw failure
                } finally {
                    try { restoreProvenWarmPredecessor(loadingModel, priorLoaded, priorClient, owner) }
                    catch (_: Exception) { /* Without proof, retain the current conservative label. */ }
                    finally {
                        try {
                            autoTrial?.takeUnless { it.succeeded }?.let { autoExploration.failed(it.claim) }
                            autoTrial?.guard?.close()
                        } finally {
                            finishLoading(request)
                            images.forEach { it.rgb.fill(0) }
                            generationOwner.compareAndSet(owner, null)
                            activeRequest.compareAndSet(request, 0)
                            activeBackground.set(null)
                            // A refused dispatch may still own predecessor weights, never prior prompt/image/KV state.
                            scheduleIdleRelease(loadedModel.get()?.request ?: request)
                        }
                    }
                }
            }.also { result ->
                DebugDiagnostics.finish(diagnosticTicket, DiagnosticOutcome.SUCCESS, result.promptTokens, result.outputTokens,
                    completion = AssistantCompletionReason.fromWorker(result.finishReason))
                if (!ramblerPreparation && outputMode == RustInferenceWorkerOutputMode.NONE)
                    currentCoroutineContext()[AssistantCompletionCapture]?.record(AssistantCompletionReason.fromWorker(result.finishReason))
            }.text
        } catch (failure: LocalInferenceFailure) {
            DebugDiagnostics.finish(diagnosticTicket, if (failure.kind == RustInferenceFailureKind.DEADLINE)
                DiagnosticOutcome.TIMEOUT else DiagnosticOutcome.UNEXPECTED)
            throw failure
        } catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
            DebugDiagnostics.finish(diagnosticTicket, DiagnosticOutcome.TIMEOUT); throw failure
        } catch (failure: CancellationException) {
            DebugDiagnostics.finish(diagnosticTicket, DiagnosticOutcome.CANCELLED); throw failure
        } catch (failure: IllegalArgumentException) {
            DebugDiagnostics.finish(diagnosticTicket, DiagnosticOutcome.INVALID_REQUEST); throw failure
        } catch (failure: IOException) {
            DebugDiagnostics.finish(diagnosticTicket, DiagnosticOutcome.IO); throw failure
        } catch (failure: OutOfMemoryError) {
            DebugDiagnostics.finish(diagnosticTicket, DiagnosticOutcome.MEMORY); throw failure
        } catch (failure: Exception) {
            DebugDiagnostics.finish(diagnosticTicket, DiagnosticOutcome.UNEXPECTED); throw failure
        }
    } }

    /** Explicit Developer action. Fixed samples only; no preference, chat or Ghost content is read/replayed. */
    suspend fun optimizeAutomatic(context: Context, profileId: String, photo: Boolean,
        progress: (Int, RustInferenceWorkerBackend, Boolean) -> Unit): String = withContext(Dispatchers.IO) {
        initialize(context); check(DirectHexagonAvailability.available()) { "Direct Hexagon is not available on this device." }
        val app = requireNotNull(application)
        check(!uiHidden && !DebugDiagnostics.status.value.privateBlocked && activeRequest.get() == 0L && generationOwner.get() == null &&
            preparation.value.phase != LocalModelPreparationPhase.LOADING && experimentalOwner.get() == null &&
            pendingVulkanCapability == null) { "Finish other Local AI work before comparing engines." }
        check(mutex.tryLock()) { "Finish other Local AI work before comparing engines." }
        try {
            // An earlier uncertain cleanup remains owned until this explicit action proves retirement.
            directBenchmarkOwner.get()?.let { old ->
                withContext(kotlinx.coroutines.NonCancellable) { old.client?.closeAndJoin() }
                old.admission.confirmRetired(); check(directBenchmarkOwner.compareAndSet(old, null))
            }
            val files = LocalModelManager.installedModel(app, profileId) ?: error("Install this model first.")
            val profile = LocalModelCatalog.requireProfile(profileId)
            check(!photo || profile.supportsImages)
            requests.operation(explicitUser = true) { withContext(LocalComputeTimingScope.excluded()) {
                val admission = requests.reserveExperiment() ?: error("Other Local AI work must finish first.")
                val scope = currentCoroutineContext()
                val owner = GenerationOwner(requestIds.incrementAndGet(), scope[Job])
                val held = DirectBenchmarkOwner(admission, owner, files)
                check(directBenchmarkOwner.compareAndSet(null, held))
                val installed = LocalModelManager.installationRevision.value
                val selected = LocalModelManager.selectionRevision.value
                val preferences = LocalInferencePreferences.revision.value
                fun current() {
                    scope.ensureActive(); owner.check(); admission.ensureCurrent()
                    check(!uiHidden && !DebugDiagnostics.status.value.privateBlocked && installed == LocalModelManager.installationRevision.value &&
                        selected == LocalModelManager.selectionRevision.value && preferences == LocalInferencePreferences.revision.value &&
                        LocalModelManager.installedModel(app, profileId) == files) { "The benchmark selection changed." }
                }
                var retired = false
                var primary: Throwable? = null
                try {
                    current(); interruptManualPreparation(clearReady = true); idleRelease?.cancel()
                    withContext(kotlinx.coroutines.NonCancellable) { retireWorker(requireJoin = true) }
                    current()
                    val assets = RustInferenceModelAssets.resolve(app, files.modelPath, files.projectorPath)
                    val model = RustInferenceWorkerModel(assets.profile, files.modelPath, files.projectorPath,
                        assets.originalAssets, RustInferenceWorkerBackend.CPU, RustInferenceWorkerCache.DENSE)
                    val system = DirectAutomaticSyntheticAnswer.SYSTEM
                    val question = DirectAutomaticSyntheticAnswer.question(photo)
                    val localMessages = listOf(LocalVisionMessage("user", question))
                    val pixels = if (photo) listOf(768L * 768L) else emptyList()
                    val evidence = DirectAutomaticEvidence.request(app, model,
                        LocalReplyTokenBudget.textPromptUpperBound(system, localMessages), pixels, DEFAULT_OUTPUT_TOKENS)
                        ?: error("This exact model or device cannot be compared.")
                    val rgb = if (photo) ByteArray(768 * 768 * 3) { if (it % 3 == 0) -1 else 0 } else null
                    try {
                        val cohorts = withTimeout(20 * 60_000L) { DirectAutomaticCollector.collect(open = { backend ->
                            current(); check(held.client == null)
                            val concrete = model.copy(backend = backend)
                            val input = RustInferenceWorkerRequest(concrete.profile, concrete.model, concrete.projector, concrete.originalAssets,
                                system, listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, question,
                                    if (rgb != null) listOf(RustInferenceWorkerImage(768, 768, rgb)) else emptyList())),
                                DEFAULT_OUTPUT_TOKENS, backend = backend, cache = concrete.cache)
                            RustInferenceWorkerProtocol.validate(input)
                            val client = RustInferenceWorkerClient(app); held.client = client
                            var lastOwner = 0L
                            suspend fun residentMatches() = if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
                                client.hasDirectResidentModel(concrete, lastOwner) else client.hasResidentModel(concrete, lastOwner)
                            object : DirectAutomaticCollector.Session {
                                override suspend fun retained() = residentMatches()
                                override suspend fun generate(warm: Boolean): LocalComputeTimingPolicy.Sample {
                                    current(); if (warm) check(residentMatches())
                                    fun resources(same: Boolean) {
                                        current()
                                        if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
                                            requireDirectResources(app, profile, DirectHexagonAdmission.shape(input), same) // Exact QA operating point, never model-byte credit.
                                        else if (profile.supportsImages)
                                            requireRoutedPhotoResources(app, profile, if (photo) LocalModelTask.VISION else LocalModelTask.CHAT, same, photo)
                                        else requireTextModelResources(app, profile, LocalModelTask.CHAT, same, TextAdmissionPhase.PREFLIGHT)
                                    }
                                    val began = android.os.SystemClock.elapsedRealtime()
                                    resources(warm)
                                    if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) requireDirectPrepared(concrete, ::current)
                                    val requestId = requestIds.incrementAndGet()
                                    try {
                                        val result = client.generate(input, 120_000L, requestId, admitModel = { same ->
                                            current()
                                            if (backend != RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) {
                                                check(!warm || same); resources(warm && same)
                                            }
                                        }, admitDirectModel = if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) { same ->
                                            check(!warm || same); resources(warm && same)
                                        } else null, expectedResidentOwner = if (warm) lastOwner else null) { _, _ -> }
                                        current()
                                        if (result.needsReload || result.thinking.isNotEmpty() || !DirectAutomaticSyntheticAnswer.accepted(photo, result.text)) {
                                            DirectAutomaticEvidence.failed(app, evidence, LocalComputeTimingPolicy.Sample(backend,
                                                (android.os.SystemClock.elapsedRealtime() - began).coerceIn(1L, LocalComputeTimingPolicy.MAX_DURATION_MS),
                                                System.currentTimeMillis(), LocalComputeTimingPolicy.Outcome.FAILURE))
                                            error("The fixed benchmark answer was not correct.")
                                        }
                                        lastOwner = requestId
                                        return LocalComputeTimingPolicy.Sample(backend,
                                            (android.os.SystemClock.elapsedRealtime() - began).coerceAtLeast(1L), System.currentTimeMillis(),
                                            LocalComputeTimingPolicy.Outcome.SUCCESS, result.promptTokens, result.outputTokens)
                                    } catch (failure: RustInferenceWorkerFailure) {
                                        if (LocalComputeTimingPolicy.failureOutcome(failure.kind) == LocalComputeTimingPolicy.Outcome.FAILURE)
                                            DirectAutomaticEvidence.failed(app, evidence, LocalComputeTimingPolicy.Sample(backend,
                                                (android.os.SystemClock.elapsedRealtime() - began).coerceIn(1L, LocalComputeTimingPolicy.MAX_DURATION_MS),
                                                System.currentTimeMillis(), LocalComputeTimingPolicy.Outcome.FAILURE))
                                        throw failure
                                    }
                                }
                                override suspend fun closeAndJoin() {
                                    client.closeAndJoin(); check(held.client === client); held.client = null
                                }
                            }
                        }, current = ::current, progress = progress) }
                        current()
                        check(held.client == null)
                        admission.confirmRetired(); retired = true; check(directBenchmarkOwner.compareAndSet(held, null))
                        scope.ensureActive(); owner.check()
                        DirectAutomaticEvidence.publish(app, evidence, cohorts)
                        "Comparison saved for this model and sample size. Automatic keeps CPU unless the matched local measurements favor Direct Hexagon."
                    } finally { rgb?.fill(0) }
                } catch (failure: Throwable) { primary = failure; throw failure }
                finally {
                    if (!retired) try { withContext(kotlinx.coroutines.NonCancellable) {
                        // On uncertainty keep the exact client and admission for Stop/retry/deletion fencing.
                        held.client?.closeAndJoin(); held.client = null
                        admission.confirmRetired(); check(directBenchmarkOwner.compareAndSet(held, null))
                    } } catch (cleanup: Throwable) { if (primary != null) primary.addSuppressed(cleanup) else throw cleanup }
                }
            } }
        } finally { mutex.unlock() }
    }

    /** Explicit Dev Automatic exception: two loads, one answer, and both processes die before admission reopens. */
    suspend fun experimentalText(context: Context, models: LocalExperimentModels, systemPrompt: String,
        question: String, answerText: String, accepted: AssistantHelpRecoverySnapshot,
        experimentRecovery: LocalExperimentRecovery,
        localModelUsed: suspend (LocalModelExecution) -> Unit,
        localModelFinished: suspend (LocalModelExecution) -> Unit, onDelta: (String) -> Unit): String =
        requests.continueOperation { withContext(Dispatchers.IO) {
            val admission = requests.reserveExperiment()
                ?: throw IOException("Other local work must finish before the experimental mode can start.")
            var entered = false
            try {
                experimentRecovery.started()
                mutex.withLock {
                    currentCoroutineContext().ensureActive(); admission.ensureCurrent()
                    entered = true
                    interruptManualPreparation(clearReady = true); idleRelease?.cancel()
                    // Includes any warm CPU/Vulkan/NPU owner. No new endpoint exists until joined release.
                    retireWorker(requireJoin = true)
                    val app = requireNotNull(application)
                    val request = requestIds.incrementAndGet()
                    val owner = GenerationOwner(request, currentCoroutineContext()[Job])
                    val cpu = RustInferenceWorkerClient.experimentTasker(app)
                    val npu = RustInferenceWorkerClient.experimentAnswer(app)
                    val held = ExperimentalOwner(owner, cpu, npu, listOf(models.tasker.files, models.answer.files))
                    check(experimentalOwner.compareAndSet(null, held))
                    generationOwner.set(owner); activeRequest.set(request)
                    loadedModel.set(LoadedModel(models.answer.files.modelPath, models.answer.files.projectorPath, request))
                    val settings = LocalExperimentSettings(app, held::cancel)
                    val scope = currentCoroutineContext()
                    val cpuDeathReported = AtomicBoolean(false)
                    val npuDeathReported = AtomicBoolean(false)
                    LocalExperimentDiagnostics.emit(request, LocalExperimentDebugPhase.RESERVED)
                    fun death(client: RustInferenceWorkerClient, phase: LocalExperimentDebugPhase, once: AtomicBoolean) {
                        try {
                            if (LocalExperimentDiagnostics.attached && once.compareAndSet(false, true))
                                client.debugProcessDeathReceipt()?.let { receipt ->
                                    LocalExperimentDiagnostics.emit(request, phase, death = receipt)
                                }
                        } catch (_: Throwable) { }
                    }
                    val turn = requireNotNull(scope[AssistantRecoveryOwner])
                    val memoryDocument = UserMemoryStore.document.value
                    val selections = LocalModelManager.selectionRevision.value
                    val installations = LocalModelManager.installationRevision.value
                    var primary: Throwable? = null
                    fun checkOwner() {
                        scope.ensureActive(); owner.check(); admission.ensureCurrent(); settings.check()
                        check(accepted.ownerCurrent && turn.current() == accepted && UserMemoryStore.document.value == memoryDocument) {
                            "The experimental accepted turn or privacy policy changed."
                        }
                    }
                    fun checkCurrent() {
                        checkOwner()
                        check(!uiHidden && LocalHeterogeneousPreferences.enabled(app) && LocalModelManager.automatic(app) &&
                            !LocalFusion.enabled(app) && LocalAutomaticTaskingPreferences.enabled(app) &&
                            AutomaticTaskingAiPreferences.selection(app) == AutomaticTaskingAi.LocalFast &&
                            selections == LocalModelManager.selectionRevision.value && installations == LocalModelManager.installationRevision.value &&
                            LocalModelManager.installedModel(app, models.tasker.profile.id) == models.tasker.files &&
                            LocalModelManager.installedModel(app, models.answer.profile.id) == models.answer.files &&
                            GenieXRuntimePack.installed(app) && LocalHeterogeneousPolicy.resourcesRemainSafe(LocalDeviceResources.read(app))) {
                            "The experimental model, foreground or resource admission changed."
                        }
                    }
                    fun timeout(maximum: Long) = minOf(maximum,
                        scope[LocalInferenceBudget]?.remainingWorkerMs() ?: maximum)
                    try {
                        try {
                            checkCurrent()
                            check(LocalHeterogeneousPolicy.resourcesAllow(LocalDeviceResources.read(app)))
                            val fastAssets = RustInferenceModelAssets.resolve(app, models.tasker.files.modelPath, models.tasker.files.projectorPath)
                            val answerAssets = RustInferenceModelAssets.resolve(app, models.answer.files.modelPath, models.answer.files.projectorPath)
                            check(fastAssets.profile in setOf(RustInferenceWorkerProfile.BALANCED, RustInferenceWorkerProfile.MINICPM5) &&
                                answerAssets.profile == RustInferenceWorkerProfile.QWEN35_TEXT)
                            val answerModel = RustInferenceWorkerModel(answerAssets.profile,
                                File(models.answer.files.modelPath).canonicalPath, "", answerAssets.originalAssets,
                                RustInferenceWorkerBackend.QUALCOMM_NPU, RustInferenceWorkerCache.DENSE)
                            val input = RustInferenceWorkerRequest(answerModel.profile, answerModel.model, answerModel.projector,
                                answerModel.originalAssets, systemPrompt,
                                listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, answerText)), DEFAULT_OUTPUT_TOKENS,
                                sampler = RustInferenceNpuPolicy.sampler(answerModel.backend, RustInferenceWorkerSampler()),
                                backend = answerModel.backend, cache = answerModel.cache)
                            RustInferenceNpuPolicy.validate(input)
                            validateRequest(systemPrompt, listOf(LocalVisionMessage("user", answerText)), DEFAULT_OUTPUT_TOKENS)
                            kotlinx.coroutines.coroutineScope {
                                val monitor = launch {
                                    while (true) { checkCurrent(); delay(250) }
                                }
                                try {
                                    LocalExperimentSession.run(object : LocalExperimentTasker {
                                        override suspend fun classify(): AutomaticTaskDecision {
                                            checkCurrent()
                                            val execution = LocalModelExecution.builtin(models.tasker, LocalModelExecutionPhase.ROUTING)
                                            LocalModelManager.recordUse(models.tasker)
                                            return LocalRoutingLifetime.run(execution, localModelUsed, localModelFinished) {
                                                LocalExperimentDiagnostics.emit(request, LocalExperimentDebugPhase.TASKER_DISPATCH,
                                                    backend = RustInferenceWorkerBackend.CPU)
                                                val raw = cpu.generate(RustInferenceWorkerRequest(fastAssets.profile,
                                                    models.tasker.files.modelPath, models.tasker.files.projectorPath, fastAssets.originalAssets,
                                                    LocalTaskRouter.SYSTEM, listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, question)),
                                                    LocalTaskRouter.OUTPUT_TOKENS, outputMode = RustInferenceWorkerOutputMode.TASK_ROUTE),
                                                    timeout(LocalTaskRouter.DEADLINE_MILLIS), request, onObservation = if (LocalExperimentDiagnostics.attached) { observation ->
                                                        LocalExperimentDiagnostics.observe(request, true, observation)
                                                    } else null) { _, _ -> }
                                                checkCurrent(); check(!raw.needsReload)
                                                val decision = LocalTaskRouter.decode(raw.text)
                                                    ?: throw IOException("The experimental tasker returned no valid plain-text route.")
                                                LocalExperimentDiagnostics.emit(request, LocalExperimentDebugPhase.TASKER_COMPLETE,
                                                    tier = decision.tier, context = decision.context, backend = RustInferenceWorkerBackend.CPU,
                                                    promptTokens = raw.promptTokens, outputTokens = raw.outputTokens,
                                                    finish = LocalExperimentDebugFinish.from(raw.finishReason))
                                                decision
                                            }
                                        }
                                        override fun cancel() = cpu.cancelActive()
                                        override suspend fun closeAndProveDead() {
                                            cpu.closeAndProveProcessDeath()
                                            death(cpu, LocalExperimentDebugPhase.TASKER_DEAD, cpuDeathReported)
                                        }
                                    }, object : LocalExperimentAnswer {
                                        override suspend fun prepare() {
                                            checkCurrent()
                                            LocalExperimentDiagnostics.emit(request, LocalExperimentDebugPhase.PREPARE_DISPATCH,
                                                backend = RustInferenceWorkerBackend.QUALCOMM_NPU)
                                            npu.prepare(answerModel, timeout(60_000L), request); checkCurrent()
                                            LocalExperimentDiagnostics.emit(request, LocalExperimentDebugPhase.PREPARED,
                                                backend = RustInferenceWorkerBackend.QUALCOMM_NPU)
                                        }
                                        override suspend fun answer(): String {
                                            checkCurrent()
                                            LocalExperimentDiagnostics.emit(request, LocalExperimentDebugPhase.ANSWER_DISPATCH,
                                                backend = RustInferenceWorkerBackend.QUALCOMM_NPU)
                                            val firstDelta = AtomicBoolean(false)
                                            val result = try {
                                                npu.generate(input, timeout(60_000L), request, onObservation = if (LocalExperimentDiagnostics.attached) { observation ->
                                                    LocalExperimentDiagnostics.observe(request, false, observation)
                                                } else null) { channel, text ->
                                                    checkOwner()
                                                    check(channel == 0)
                                                    if (firstDelta.compareAndSet(false, true)) LocalExperimentDiagnostics.emit(request,
                                                        LocalExperimentDebugPhase.ANSWER_FIRST_DELTA, backend = RustInferenceWorkerBackend.QUALCOMM_NPU)
                                                    onDelta(text)
                                                }
                                        } catch (failure: RustInferenceWorkerFailure) {
                                            experimentRecovery.recordAnswerFailure(failure)
                                            throw failure
                                        }
                                        checkCurrent(); check(!result.needsReload && result.thinking.isEmpty())
                                        LocalExperimentDiagnostics.emit(request, LocalExperimentDebugPhase.ANSWER_COMPLETE,
                                            backend = RustInferenceWorkerBackend.QUALCOMM_NPU, promptTokens = result.promptTokens,
                                            outputTokens = result.outputTokens, finish = LocalExperimentDebugFinish.from(result.finishReason))
                                        if (Regex("ripple_[a-z]", RegexOption.IGNORE_CASE).containsMatchIn(result.text))
                                            throw IOException("The experimental answer cannot execute a tool or helper request.")
                                        return result.text
                                    }
                                    override fun cancel() = npu.cancelActive()
                                    override suspend fun closeAndProveDead() {
                                        npu.closeAndProveProcessDeath()
                                        death(npu, LocalExperimentDebugPhase.ANSWER_DEAD, npuDeathReported)
                                    }
                                }, ::checkCurrent, beforeAnswer = {
                                    checkCurrent(); LocalModelManager.recordUse(models.answer)
                                    localModelUsed(LocalModelExecution.builtin(models.answer))
                                }, retired = { })
                            } finally { withContext(kotlinx.coroutines.NonCancellable) { monitor.cancel(); monitor.join() } }
                        }
                    } catch (failure: Throwable) { primary = failure; throw failure }
                    finally {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            val failures = ArrayList<Throwable>()
                            try { cpu.cancelActive() } catch (failure: Throwable) { failures += failure }
                            try { npu.cancelActive() } catch (failure: Throwable) { failures += failure }
                            try { cpu.closeAndProveProcessDeath() } catch (failure: Throwable) { failures += failure }
                            try { npu.closeAndProveProcessDeath() } catch (failure: Throwable) { failures += failure }
                            death(cpu, LocalExperimentDebugPhase.TASKER_DEAD, cpuDeathReported)
                            death(npu, LocalExperimentDebugPhase.ANSWER_DEAD, npuDeathReported)
                            settings.close()
                            if (failures.isEmpty()) {
                                admission.confirmRetired()
                                experimentRecovery.dualRetired()
                                experimentalOwner.compareAndSet(held, null)
                                generationOwner.compareAndSet(owner, null)
                                activeRequest.compareAndSet(request, 0)
                                loadedModel.set(null)
                                LocalExperimentDiagnostics.emit(request, LocalExperimentDebugPhase.RETIRED)
                            } else {
                                val failure = IOException("The experimental local pair has not finished retiring. Restart Ripple before more local work.")
                                failures.forEach(failure::addSuppressed)
                                val original = primary
                                if (original != null) original.addSuppressed(failure) else throw failure
                            }
                        }
                        // Otherwise both exact clients and the exclusive gate remain held/poisoned.
                    }
                    } catch (failure: RustInferenceWorkerFailure) {
                        // Cleanup above has finished. Only the exact answer failure may acquire
                        // normal typed correlation after BOTH deaths and gate retirement.
                        scope.ensureActive(); owner.check(); settings.check()
                        check(accepted.ownerCurrent && turn.current() == accepted && UserMemoryStore.document.value == memoryDocument)
                        throw experimentRecovery.correlate(failure, request)
                    }.also {
                        scope.ensureActive(); owner.check(); settings.check()
                        check(accepted.ownerCurrent && turn.current() == accepted && UserMemoryStore.document.value == memoryDocument)
                    }
                }
            } finally {
                // No mutex entry means no old retirement or experimental endpoint was attempted.
                if (!entered) { admission.confirmRetired(); experimentRecovery.dualRetired() }
            }
        } }

    private fun interruptManualPreparation(clearReady: Boolean = false) {
        derivedPreparationJob.getAndSet(null)?.cancel()
        derivedPreparationUi.value = null
        DirectOrcaModelPreparation.cancel()
        manualPreparation.interrupt(clearReady)
    }

    /** Cancels explicit file preparation/loading; answers and the user's Stop preference are untouched. */
    fun cancelManualPreparation() { interruptManualPreparation() }

    /** Nonblocking: stops native decoding/loading at its next cancellation checkpoint. */
    fun cancel() {
        exclusiveResident.cancel()
        autoExploration.park()
        pendingVulkanCapability?.cancelActive()
        cancelExperimental()
        interruptManualPreparation()
        val owner = generationOwner.get() ?: return
        owner.cancel()
        inferenceClient?.cancelRequest(owner.id)
    }

    /** Cancels work and frees model/context memory after the worker exits safely. */
    fun release() {
        interruptManualPreparation(clearReady = true)
        val leaving = requestIds.get()
        cancel()
        idleRelease?.cancel()
        worker.launch { mutex.withLock { if (requestIds.get() == leaving) retireWorker() } }
    }

    private fun scheduleIdleRelease(request: Long) {
        idleRelease = worker.launch {
            if (!uiHidden) delay(IDLE_RELEASE_MILLIS)
            mutex.withLock {
                if (activeRequest.get() == 0L && loadedModel.get()?.request == request) retireWorker()
            }
        }
    }

    /** Maintenance must not cancel a chat that starts while the job is finishing. */
    fun releaseIfIdle() {
        worker.launch {
            if (mutex.tryLock()) {
                try { if (activeRequest.get() == 0L) retireWorker() }
                finally { mutex.unlock() }
            }
        }
    }

    /** Developer benchmark observability only; never a routing or admission input by itself. */
    internal val benchmarkActiveRequestId: Long get() = activeRequest.get()

    /** Exclusive developer benchmark scope: one explicit foreground owner, no other local work admitted.
     * The block runs ordinary generate calls; every admission, policy and evidence rule still applies. */
    internal suspend fun <T> benchmarkExclusive(context: Context, block: suspend () -> T): T {
        initialize(context)
        check(!paused.value) { "Local AI is stopped. Start it before benchmarking." }
        check(!uiHidden && !DebugDiagnostics.status.value.privateBlocked && activeRequest.get() == 0L && generationOwner.get() == null &&
            preparation.value.phase != LocalModelPreparationPhase.LOADING && experimentalOwner.get() == null &&
            directBenchmarkOwner.get() == null && pendingVulkanCapability == null) { "Finish other Local AI work before benchmarking." }
        return requests.operation(explicitUser = true) {
            val admission = requests.reserveExperiment() ?: error("Other Local AI work must finish first.")
            try { block() } finally {
                // Cancellation must never strand the experiment admission: a benchmark interrupted
                // by a foreground exit still releases the worker and retires the admission, or every
                // later local request in this process is refused as "still active or retiring".
                try { withContext(NonCancellable) { release() } }
                finally { admission.confirmRetired() }
            }
        }
    }

    /** Admission-only: retires a strictly idle joined worker; never waits for, interrupts or cancels other work. */
    internal suspend fun releaseIdleWorkerForAdmission(): Boolean = releaseIdleWorkerForAdmission(null)

    /** Opaque exact worker/generation witness, captured while the old conversation still owns its scope. */
    internal fun captureRetirement(owner: LocalInferenceConversationOwner): RetirementWitness? {
        val loaded = loadedModel.get() ?: return null
        val client = inferenceClient ?: return null
        return if (loaded.conversationOwner === owner) RetirementWitness(RetirementState(client, loaded)) else null
    }

    internal fun retiredWorkerMatches(witness: RetirementWitness, files: LocalModelFiles): Boolean =
        (witness.state as? RetirementState)?.loaded?.let { it.model == files.modelPath && it.projector == files.projectorPath } == true

    internal suspend fun releaseRetiredWorker(witness: RetirementWitness): Boolean {
        val state = witness.state as? RetirementState ?: return false
        return releaseIdleWorkerForAdmission(null, state)
    }

    /** Called only under mutex, before assigning the next request owner or decoding its photos. */
    private suspend fun prepareModelMemory(context: Context, modelPath: String, projectorPath: String) {
        if (!LocalAiRamPreparation.enabled(context)) return
        val prior = loadedModel.get() ?: return
        val client = inferenceClient ?: return
        val sameFiles = prior.model == modelPath && prior.projector == projectorPath
        if (sameFiles || activeRequest.get() != 0L || generationOwner.get() != null ||
            activeBackground.get() != null || experimentalOwner.get() != null) return
        val idle = withContext(Dispatchers.Main.immediate) { client.canStart() }
        LocalAiRamPreparation.reclaim(true, sameFiles, idle,
            readAvailable = { LocalAiRamPreparation.availableBytes(context) }, release = {
                currentCoroutineContext().ensureActive()
                if (inferenceClient !== client || loadedModel.get() !== prior || activeRequest.get() != 0L ||
                    generationOwner.get() != null || activeBackground.get() != null || experimentalOwner.get() != null) false
                else {
                    withContext(kotlinx.coroutines.NonCancellable) { retireWorker(requireJoin = true) }
                    inferenceClient == null
                }
            })
    }

    internal suspend fun releaseIdleWorkerForAdmission(expectedFiles: LocalModelFiles?): Boolean =
        releaseIdleWorkerForAdmission(expectedFiles, null)

    private suspend fun releaseIdleWorkerForAdmission(expectedFiles: LocalModelFiles?, expected: RetirementState?): Boolean {
        currentCoroutineContext().ensureActive()
        if (!mutex.tryLock()) return false
        try {
            val client = inferenceClient ?: return false
            if (expected != null && (client !== expected.client || loadedModel.get() !== expected.loaded)) return false
            if (expectedFiles != null && loadedModel.get()?.let {
                it.model == expectedFiles.modelPath && it.projector == expectedFiles.projectorPath
            } != true) return false
            if (activeRequest.get() != 0L || generationOwner.get() != null || activeBackground.get() != null ||
                experimentalOwner.get() != null || manualPreparation.state.value.phase == LocalModelPreparationPhase.LOADING) return false
            if (!withContext(Dispatchers.Main.immediate) { client.canStart() }) return false
            currentCoroutineContext().ensureActive()
            // Join and matching field cleanup finish together; an unconfirmed close keeps the poisoned owner and throws.
            withContext(kotlinx.coroutines.NonCancellable) { retireWorker(requireJoin = true) }
            currentCoroutineContext().ensureActive()
            return inferenceClient == null
        } finally { mutex.unlock() }
    }

    /** Keep request admission locked until joined model retirement and file deletion
     * complete. A different model's active chat is allowed to finish first. */
    suspend fun <T> withModelReleased(modelPath: String, projectorPath: String, deleteFiles: () -> T): T {
        fun LoadedModel.matches() = model == modelPath && projector == projectorPath
        experimentalOwner.get()?.takeIf { experiment -> experiment.files.any {
            it.modelPath == modelPath && it.projectorPath == projectorPath
        } }?.cancel()
        directBenchmarkOwner.get()?.takeIf { it.files.modelPath == modelPath && it.files.projectorPath == projectorPath }?.cancel()
        val snapshot = loadedModel.get()
        // Native cancellation is request-ID scoped; a newer request cannot be cancelled
        // if it starts between this snapshot and the cancel call.
        if (snapshot != null && snapshot.matches() && activeRequest.get() == snapshot.request) {
            generationOwner.get()?.takeIf { it.id == snapshot.request }?.cancel()
            inferenceClient?.cancelRequest(snapshot.request)
        }
        return mutex.withLock {
            currentCoroutineContext().ensureActive()
            check(experimentalOwner.get() == null && directBenchmarkOwner.get() == null) { "Experimental model retirement is unconfirmed" }
            // The most recent preparation can have failed before replacing older
            // native weights. Retire the idle worker regardless of its last label.
            retireWorker(requireJoin = true)
            currentCoroutineContext().ensureActive()
            deleteFiles()
        }
    }

    internal fun validateRequest(systemPrompt: String, messages: List<LocalVisionMessage>, maxOutputTokens: Int = DEFAULT_OUTPUT_TOKENS) {
        require(maxOutputTokens in 1..MAX_OUTPUT_TOKENS) { "Local AI output must be between 1 and 1024 tokens." }
        require(messages.isNotEmpty() && messages.size <= MAX_MESSAGES) { "Start a new local chat; this conversation has too many messages." }
        require(messages.last().role == "user") { "Local chat must end with a user message." }
        var textBytes = systemPrompt.toByteArray(Charsets.UTF_8).size.toLong()
        var imageCount = 0
        for (message in messages) {
            require(message.role == "user" || message.role == "assistant") { "Unsupported local chat role." }
            require(message.role == "user" || message.images.isEmpty()) { "Images must belong to a user message." }
            textBytes += message.text.toByteArray(Charsets.UTF_8).size
            imageCount += message.images.size
            message.images.forEach {
                require(it.isNotEmpty() && it.size <= MAX_IMAGE_BYTES) { "An image is empty or larger than the local AI limit of 16 MB." }
            }
        }
        require(imageCount <= MAX_IMAGES) { "Local AI supports up to four images per conversation. Start a new chat to add more." }
        require(textBytes <= MAX_TEXT_BYTES) { "This conversation is too long for local AI. Start a new chat or send less text." }
        require(messages.last().text.isNotBlank() || messages.last().images.isNotEmpty()) { "Add a message or image first." }
    }

    private fun requireModelFile(path: String) {
        val file = File(path)
        check(file.isFile && file.canRead() && file.length() > 0L) { "Download the local AI model and vision pack before starting." }
    }

    /** A backend or NPU-provider change always gets a fresh worker; providers never share one process. */
    private suspend fun ensureWorker(context: Context, identity: LocalWorkerIdentity): RustInferenceWorkerClient {
        exclusiveResident.retirePending()
        check(pendingVulkanCapability == null) { "Vulkan capability retirement is unconfirmed" }
        inferenceClient?.let { existing ->
            if (existing.reusable() && !LocalWorkerIdentity.requiresFreshWorker(inferenceIdentity, identity)) return existing
            // A new owner cannot race an uncertain prior native request.
            existing.closeAndJoin()
            inferenceClient = null
            inferenceIdentity = null
        }
        naturalEmptyRevision = 0L
        return RustInferenceWorkerClient(context).also { inferenceClient = it; inferenceIdentity = identity }
    }

    /** Called while holding mutex. Retain an uncertain owner so the next call fails closed. */
    private suspend fun retireWorker(requireJoin: Boolean = false) {
        try { exclusiveResident.retirePending() }
        catch (failure: Exception) {
            if (requireJoin) throw IOException("Local vision has not finished releasing memory. Try again shortly.", failure)
            return
        }
        pendingVulkanCapability?.let { capability ->
            try {
                capability.retireVulkanCapabilityWithin(RustInferenceVulkanCapabilityProtocol.MAX_TOTAL_MS)
                if (pendingVulkanCapability === capability) pendingVulkanCapability = null
            } catch (failure: Exception) {
                if (requireJoin) throw IOException("Vulkan capability retirement is unconfirmed", failure)
                return
            }
        }
        val client = inferenceClient ?: return
        try {
            client.closeAndJoin()
            if (inferenceClient === client) {
                inferenceClient = null
                inferenceIdentity = null
                loadedModel.getAndSet(null)?.let { manualPreparation.retired(it.request) }
                naturalEmptyRevision = ++emptyRevisions
            }
        } catch (failure: Exception) {
            // No join proof: preserve the poisoned owner and retain model files.
            if (requireJoin) throw IOException("Local AI has not finished releasing this model. Its files were kept; try again.", failure)
        }
    }

    /** Optional exploration uses the already accepted request; it creates no prompt or queue ticket. */
    private suspend fun prepareAutomaticVulkan(app: Context, requested: RustInferenceWorkerModel,
        timing: LocalComputeTimingStore.Request, emptyAtEntry: Long?, loading: LoadedModel,
        prior: LoadedModel?, priorClient: RustInferenceWorkerClient?, owner: GenerationOwner,
        task: LocalModelTask, hasImages: Boolean): AutoServingTrial? {
        val key = timing.key(false)
        val qualification = AutomaticVulkanQualification.current(key)?.takeIf { it.matches(key) } ?: return null
        val scope = currentCoroutineContext()
        // The turn's Ghost policy is immutable; callbacks recheck its captured
        // value without making this synchronous ownership guard suspending.
        val ghostTurn = GhostOnlinePolicy.active()
        val budget = scope[LocalInferenceBudget] ?: return null
        val turn = scope[LocalInferenceTurn] ?: return null
        val acceptedOwner = scope[AssistantRecoveryOwner] ?: return null
        val accepted = acceptedOwner.current()
        val conversation = scope[LocalInferenceConversationOwner] ?: return null
        val visibleOwner = scope[AutomaticVulkanVisibleOwner] ?: return null
        if (scope[LocalComputeTimingScope]?.eligible != true || !accepted.ownerCurrent ||
            accepted.requestId != turn.acceptedTurnId || budget.acceptedTurnId != turn.acceptedTurnId ||
            acceptedOwner.turnId != turn.acceptedTurnId || !visibleOwner.current(turn.acceptedTurnId, conversation) ||
            visibleOwner.epoch <= 0 || ghostTurn) return null
        val files = LocalModelFiles(requested.model, requested.projector)
        val profile = LocalModelCatalog.profiles.singleOrNull { LocalModelManager.installedModel(app, it.id) == files } ?: return null
        val cpu = LocalComputeTimingStore.coldCpuBaseline(app, timing)
        if (cpu.size != 3) return null
        val maximumCpu = cpu.maxOf { it.durationMs }
        val cpuReserve = maximumCpu + maxOf(2_000L, maximumCpu / 2L)
        val epoch = visibleOwner.epoch
        val selection = LocalModelManager.selectionRevision.value
        val installation = LocalModelManager.installationRevision.value
        val compute = LocalInferencePreferences.revision.value
        val workspace = WorkspaceStore.state.value.revision
        val memory = UserMemoryStore.document.value
        val vulkan = requested.copy(backend = RustInferenceWorkerBackend.VULKAN)
        var servingClient: RustInferenceWorkerClient? = null
        fun current() {
            scope.ensureActive(); owner.check()
            check(generationOwner.get() === owner && activeRequest.get() == owner.id && loadedModel.get() === loading &&
                experimentalOwner.get() == null && visibleOwner.epoch == epoch &&
                visibleOwner.current(turn.acceptedTurnId, conversation) &&
                acceptedOwner.current() == accepted && accepted.ownerCurrent &&
                WorkspaceStore.state.value.revision == workspace && UserMemoryStore.document.value == memory &&
                !ghostTurn && LocalInferencePreferences.backend(app) == RustInferenceWorkerBackend.AUTOMATIC &&
                LocalInferencePreferences.cache(app) == requested.cache && LocalInferencePreferences.revision.value == compute &&
                LocalModelManager.selectionRevision.value == selection && LocalModelManager.installationRevision.value == installation &&
                (inferenceClient == null || inferenceClient === servingClient)) {
                "The accepted Automatic trial owner, foreground, model or settings changed"
            }
            check(budget.remainingForOptionalMs() > 0) { "Original local reply budget is exhausted" }
        }
        fun resources(gpu: Boolean, exactResident: Boolean = false): Boolean =
            LocalModelManager.installedModel(app, profile.id) == files &&
                AutomaticVulkanResources.accepts(profile, task, hasImages, LocalDeviceResources.read(app),
                    if (gpu) qualification.measuredAdditionalBytes else 0L, exactResident)
        val now = android.os.SystemClock.elapsedRealtime()
        autoExploration.foregroundObserved(now)
        val warm = priorClient?.takeIf { prior != null && prior.conversationOwner === conversation &&
            inferenceClient === it && it.hasResidentModel(vulkan, prior.request) }
        val claim = if (warm != null) {
            servingClient = warm
            autoExploration.claimWarm(key, conversation, epoch, now, visibleOwner.current(turn.acceptedTurnId, conversation), warm,
                resources(true, exactResident = true) && budget.remainingForOptionalMs() > 0)
        } else autoExploration.claimCold(key, conversation, epoch, now, visibleOwner.current(turn.acceptedTurnId, conversation),
            emptyAtEntry != null && naturalEmptyRevision == emptyAtEntry && prior == null && priorClient == null &&
                inferenceClient == null && pendingVulkanCapability == null,
            cpuBaselineReady = true, qualifiedAndSafe = resources(true),
            budgetReady = budget.remainingForOptionalMs() > cpuReserve + AutomaticVulkanExplorationQuota.RETIRE_MS +
                RustInferenceVulkanCapabilityProtocol.CLEANUP_RESERVE_MS + 1L)
        if (claim == null) return null
        val attempt = AutomaticVulkanAttempt(claim.cold, claim.beganMs)
        return try {
            val revocation = AutomaticVulkanRevocation(cancelOwner = { owner.cancel() }, cancelClients = {
                pendingVulkanCapability?.cancelRequest(owner.id)
                servingClient?.cancelRequest(owner.id)
            })
            val settings = LocalExperimentSettings(app, revocation::revoke)
            var transferred = false
            var visibility: AutoCloseable? = null
            try {
                visibility = visibleOwner.onRevoked(revocation::revoke)
                fun checkTrial() {
                    revocation.check()
                    settings.check(); current()
                }
                fun admitTrial(exactResident: Boolean) {
                    checkTrial()
                    check(resources(true, exactResident)) { "Automatic GPU resource admission changed" }
                }
                val port = object : AutomaticVulkanSetup.Port {
                    override val cpuReserveMs = cpuReserve
                    override fun checkCurrent() { checkTrial() }
                    override fun remainingMs() = budget.remainingForOptionalMs()
                    override suspend fun probe(timeoutMs: Long): RustInferenceVulkanCapability {
                        admitTrial(false)
                        check(naturalEmptyRevision == emptyAtEntry && inferenceClient == null && pendingVulkanCapability == null)
                        val capability = RustInferenceWorkerClient.vulkanCapabilities(app)
                        pendingVulkanCapability = capability // Retained before any bind may be dispatched.
                        checkTrial() // A one-shot revoke before publication still bars this future bind.
                        val result = capability.probeVulkanCapability(timeoutMs, owner.id)
                        // The API returns only after exact Binder death and actual PID absence.
                        if (pendingVulkanCapability === capability) pendingVulkanCapability = null
                        admitTrial(false)
                        return result
                    }
                    override suspend fun prepare(timeoutMs: Long) {
                        admitTrial(false)
                        check(pendingVulkanCapability == null && inferenceClient == null)
                        val client = ensureWorker(app, LocalWorkerIdentity.of(vulkan))
                        servingClient = client
                        checkTrial() // The exact GenerationOwner/job latch also covers a not-yet-preparing client.
                        client.prepare(vulkan, timeoutMs, owner.id, admitModel = { same -> admitTrial(same) })
                        checkTrial()
                        check(client.hasResidentModel(vulkan, owner.id)) { "The prepared GPU worker has no authenticated retained model" }
                        admitTrial(true)
                    }
                    override suspend fun retireOwned(timeoutMs: Long) = withContext(kotlinx.coroutines.NonCancellable) {
                        check(!attempt.generateAttempted) { "Generation was already attempted; CPU replay is forbidden" }
                        val began = android.os.SystemClock.elapsedRealtime()
                        pendingVulkanCapability?.let { capability ->
                            capability.retireVulkanCapabilityWithin(minOf(timeoutMs, RustInferenceVulkanCapabilityProtocol.MAX_TOTAL_MS))
                            if (pendingVulkanCapability === capability) pendingVulkanCapability = null
                        }
                        servingClient?.let { client ->
                            check(inferenceClient === client) { "Only the exact attempted load worker may retire" }
                            val left = timeoutMs - (android.os.SystemClock.elapsedRealtime() - began)
                            // Existing answer close has a2s active join, at most10s bind, then2s CLOSED wait.
                            check(left >= 14_000L) { "No original bounded load-retirement reserve remains" }
                            client.closeAndJoin()
                            if (inferenceClient === client) { inferenceClient = null; inferenceIdentity = null }
                            servingClient = null
                        }
                        check(android.os.SystemClock.elapsedRealtime() - began <= timeoutMs) { "Original cleanup reserve was exceeded" }
                        check(pendingVulkanCapability == null && inferenceClient == null)
                    }
                    override fun freshCpuResourcesSafe(): Boolean = pendingVulkanCapability == null && inferenceClient == null && resources(false)
                }
                if (!AutomaticVulkanSetup.prepare(attempt, port)) {
                    autoExploration.failed(claim)
                    null // Failed GPU setup is excluded from the following real CPU timing.
                } else {
                    val client = requireNotNull(servingClient)
                    val residentOwner = if (claim.cold) owner.id else requireNotNull(prior).request
                    check(client.hasResidentModel(vulkan, residentOwner)) { "The serving GPU resident changed" }
                    AutoServingTrial(claim, attempt, client, vulkan, residentOwner,
                        AutomaticVulkanServingGuard(settings, requireNotNull(visibility), ::checkTrial, ::admitTrial)).also { transferred = true }
                }
            } finally {
                // Successful setup transfers the listener to the entire serving request, including retirement.
                if (!transferred) try { settings.close() } finally { visibility?.close() }
            }
        } catch (failure: Throwable) {
            autoExploration.failed(claim)
            throw failure
        }
    }

    private data class LocalRgbImage(val width: Int, val height: Int, val rgb: ByteArray)

    private suspend fun decodeImage(encoded: ByteArray): LocalRgbImage {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        require(bounds.outWidth in 1..20_000 && bounds.outHeight in 1..20_000 && bounds.outWidth.toLong() * bounds.outHeight <= 100_000_000L) {
            "This image is unsupported or too large for local AI. Choose a smaller image."
        }
        require(bounds.outMimeType in setOf("image/jpeg", "image/png", "image/webp")) { "Local AI accepts JPEG, PNG and WebP images." }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE_EDGE * 2) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val decoded = BitmapFactory.decodeByteArray(encoded, 0, encoded.size, options)
            ?: throw IllegalArgumentException("Could not read this image. Attach it again.")
        var scaled: Bitmap? = null
        try {
            val longest = max(decoded.width, decoded.height)
            val bitmap = if (longest > MAX_IMAGE_EDGE) {
                val ratio = MAX_IMAGE_EDGE.toDouble() / longest
                Bitmap.createScaledBitmap(decoded, max(1, (decoded.width * ratio).toInt()), max(1, (decoded.height * ratio).toInt()), true).also { scaled = it }
            } else decoded
            val rgb = RustImageKernels.whiteRgb(bitmap)
            return LocalRgbImage(bitmap.width, bitmap.height, rgb)
        } finally {
            if (scaled !== decoded) scaled?.recycle()
            decoded.recycle()
        }
    }
}

