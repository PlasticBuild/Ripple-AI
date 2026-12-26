package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.widget.Button
import com.plasticbuild.ripple.ui.components.TextNode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.Closeable

data class ProcessingState(
    val preferred: ProcessingMode = ProcessingMode.LOCAL,
    val connected: Boolean = false,
    val preparing: Boolean = false,
    val failure: String? = null,
    val copyEnabled: Boolean = true,
    val translationEnabled: Boolean = true,
    val aiCopyEnabled: Boolean = true,
    val aiTranslationEnabled: Boolean = true,
    val braveCopyEnabled: Boolean = false,
    val braveTranslationEnabled: Boolean = false,
    val onlineProviderId: String = "lumo",
    val localAiProviderId: String = "local",
    val onlineProviderAvailable: Boolean = true,
    val localAiProviderAvailable: Boolean = true,
    val privateAttachments: Boolean = false,
    val localOnly: Boolean = false,
    val copyOnlineAuthorized: Boolean = false,
    val translationOnlineAuthorized: Boolean = false,
    val onlineConsentRevision: Long = 0,
    val selectedTextActive: Boolean = false,
    val mediaAskEveryTime: Boolean = false,
    val mediaUseLocalResults: Boolean = false,
    val mediaStatus: String? = null,
    val mediaConsentToken: Long? = null,
    val mediaConsentDefault: String = "erase_metadata",
    val resultDetail: String? = null,
) {
    val online: Boolean get() = preferred.isOnline && connected && (preferred == ProcessingMode.BRAVE || !privateAttachments || mediaAskEveryTime) && !mediaUseLocalResults && (!localOnly || copyOnlineAuthorized || translationOnlineAuthorized)
    val copyOnline: Boolean get() = online && (if (preferred == ProcessingMode.BRAVE) braveCopyEnabled else copyEnabled && onlineProviderAvailable) && (!localOnly || copyOnlineAuthorized)
    val translationOnline: Boolean get() = online && (if (preferred == ProcessingMode.BRAVE) braveTranslationEnabled else translationEnabled && onlineProviderAvailable) && (!localOnly || translationOnlineAuthorized)
    val assisted: Boolean get() = online || preferred == ProcessingMode.LOCAL_AI
    val copyAvailable: Boolean get() = when (preferred) { ProcessingMode.LOCAL_AI -> aiCopyEnabled; ProcessingMode.BRAVE -> braveCopyEnabled; else -> copyEnabled }
    val translationAvailable: Boolean get() = when (preferred) { ProcessingMode.LOCAL_AI -> aiTranslationEnabled; ProcessingMode.BRAVE -> braveTranslationEnabled; else -> translationEnabled }
    val copyAssisted: Boolean get() = if (preferred == ProcessingMode.LOCAL_AI) aiCopyEnabled && localAiProviderAvailable else copyOnline
    val translationAssisted: Boolean get() = if (preferred == ProcessingMode.LOCAL_AI) aiTranslationEnabled && localAiProviderAvailable else translationOnline
    val copyLabel: String get() = if (copyAssisted) label else "Local"
    val translationLabel: String get() = if (translationAssisted) label else "Local"
    val copyDetail: String? get() = if (copyAvailable) detail else null
    val translationDetail: String? get() = if (translationAvailable) detail else null
    fun providerId(mode: ProcessingMode = preferred): String = when (mode) { ProcessingMode.LOCAL_AI -> localAiProviderId; ProcessingMode.ONLINE -> onlineProviderId; ProcessingMode.BRAVE -> "ask_brave"; else -> "ocr" }
    fun title(mode: ProcessingMode): String = when (mode) { ProcessingMode.LOCAL -> "Local"; ProcessingMode.LOCAL_AI -> if (localAiProviderId == "local") "Local AI" else "Local AI · ${ChatProvider.fromKey(localAiProviderId).title}"; ProcessingMode.ONLINE -> ChatProvider.fromKey(onlineProviderId).title; ProcessingMode.BRAVE -> AskBraveBrowser.NAME }
    val label: String get() = when { preferred == ProcessingMode.LOCAL_AI -> title(ProcessingMode.LOCAL_AI); online -> title(preferred); else -> "Local" }
    val privacy: String get() = if (selectedTextActive && preferred.isOnline)
        "Only selected text is sent to ${title(preferred)}. The screenshot stays on this device."
    else when (preferred) { ProcessingMode.LOCAL -> "Processed on your device"; ProcessingMode.LOCAL_AI -> "On-device AI; no screen upload"; ProcessingMode.ONLINE -> "Enabled screen features send the capture to ${ChatProvider.fromKey(onlineProviderId).title}"; ProcessingMode.BRAVE -> "Brave AI receives local OCR text only; the screenshot stays on this device" }
    val detail: String? get() = when {
        preferred == ProcessingMode.ONLINE && mediaStatus != null -> mediaStatus
        preferred == ProcessingMode.ONLINE && privateAttachments && !mediaAskEveryTime -> "Local description · using local screen results"
        preferred.isOnline && !connected -> "No internet · using local"
        preferred.isOnline && localOnly && !online -> "Ready to send · choose Send to ${title(preferred)} for this ${if (selectedTextActive) "text" else "screen"}"
        assisted && failure != null -> failure + " Using local results."
        assisted && resultDetail != null -> resultDetail
        assisted && preparing -> "Preparing ${if (preferred == ProcessingMode.LOCAL_AI) "on-device AI" else title(preferred)} · local results available when ready"
        else -> null
    }
}

/** One frozen capture and one connectivity watcher; everything is released with the CTS capture. */
class ScreenProcessing internal constructor(
    private val context: Context,
    private val bitmap: Bitmap?,
    private val local: suspend () -> List<TextNode>,
    private val internetReady: () -> Boolean = { ProcessingSettings.internetReady(context) },
    private val request: (suspend (List<TextNode>, Bitmap, String, String) -> OnlineScreenResult)? = null,
    private val warm: (Context, Bitmap) -> Unit = { ctx, image -> ScreenTranslator.prepare(ctx, image) },
    private val localAiRequest: (suspend (List<TextNode>, Bitmap, String, String) -> OnlineScreenResult)? = null,
    private val localAiSelection: suspend (String) -> String = { LocalScreenProcessor.translateSelection(context, it) },
    private val allowOnline: Boolean = true,
    private val providerRequest: (suspend (String, List<TextNode>, Bitmap, String, String, Boolean, Boolean, Boolean) -> OnlineScreenResult)? = null,
    private val providerSelection: suspend (String, String, Boolean) -> String = { id, text, localOnly -> ProviderScreenProcessor.selection(context, id, text, localOnly, sessionOptIn = true) },
    private val allowPassivePreparation: Boolean = true,
) : Closeable {
    companion object {
        private var active: ScreenProcessing? = null
        @JvmStatic fun current(): ScreenProcessing? = active
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(ProcessingState(if (allowOnline && allowPassivePreparation) ProcessingSettings.preferred(context) else ProcessingMode.LOCAL, allowOnline && internetReady(),
        copyEnabled = ProcessingSettings.copyEnabled(context), translationEnabled = ProcessingSettings.translationEnabled(context),
        aiCopyEnabled = ProcessingSettings.aiCopyEnabled(context), aiTranslationEnabled = ProcessingSettings.aiTranslationEnabled(context),
        braveCopyEnabled = ProcessingSettings.braveCopyEnabled(context), braveTranslationEnabled = ProcessingSettings.braveTranslationEnabled(context),
        onlineProviderId = ProcessingSettings.onlineProvider(context).key, localAiProviderId = ProcessingSettings.localAiProvider(context).key,
        privateAttachments = PrivacyProcessingSettings.enabled(context), localOnly = ChatRoutingSettings.localOnly(context),
        mediaAskEveryTime = OnlineMediaSettings.askEveryTime(context)))
    val state: StateFlow<ProcessingState> = mutableState.asStateFlow()
    private val results = linkedMapOf<Triple<String, String, String>, OnlineScreenResult>()
    private val selectedText = linkedMapOf<Pair<String, String>, String>()
    // Explicit choices in a tool apply only to this capture and this feature/provider.
    private val sessionFeatures = mutableSetOf<Pair<String, Boolean>>()
    private val featureAccess = CaptureFeatureAccess(
        listOf(mutableState.value.onlineProviderId, mutableState.value.localAiProviderId, "ask_brave")
            .flatMap { id -> listOf(false, true).map { translation ->
                (id to translation) to if (translation) ProviderPolicy.translateEnabled(context, id) else ProviderPolicy.copyTextEnabled(context, id)
            } }.toMap())
    private fun featureAllowed(id: String, translation: Boolean): Boolean = featureAccess.allows(id, translation,
        if (translation) ProviderPolicy.translateEnabled(context, id) else ProviderPolicy.copyTextEnabled(context, id), sessionFeatures)
    private var onlineConsent: ScreenOnlineConsent? = null
    private var mediaSequence = 0L
    private var mediaDecision: CompletableDeferred<OnlineMediaMode?>? = null
    private var mediaPopup: android.widget.PopupWindow? = null
    private var mediaPopupToken: Long? = null
    private var mediaPopupAnchor: android.view.View? = null
    private var selectionTarget: String? = null
    private var selectionOwner = 0L
    private var selectionJob: Job? = null
    private data class PanelReturn(val translation: Boolean, val state: ProcessingState,
        val existingGrants: Set<Pair<String, Boolean>>, val paused: Boolean)
    private var panelReturn: PanelReturn? = null
    fun privateCapture(): Boolean = !allowOnline
    fun privateClipboard(): Boolean = privateCapture() ||
        (bitmap != null && !com.plasticbuild.ripple.data.BitmapRepository.captureIsPublic(bitmap))
    private var translationFeature = false
    private val featureModes = mutableMapOf(false to mutableState.value.preferred,
        true to (if (allowOnline && allowPassivePreparation) ProcessingSettings.translationPreferred(context) else ProcessingMode.LOCAL))
    private var knownProviders = ProviderRegistry.records.value.associateBy { it.id }
    private val prefs = context.applicationContext.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    private val preferenceWatch = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in OnlineMediaSettings.keys || key == ChatRoutingSettings.LOCAL_ONLY_KEY) scope.launch {
            val current = state.value
            // Relaxing a saved sharing gate applies to a new capture. The
            // already captured screen needs a fresh choice in its own tool.
            val localOnlyReleased = current.localOnly && !ChatRoutingSettings.localOnly(context)
            val photoGateReleased = current.privateAttachments && !current.mediaAskEveryTime &&
                (!PrivacyProcessingSettings.enabled(context) || OnlineMediaSettings.askEveryTime(context))
            if (localOnlyReleased || photoGateReleased) featureAccess.revokeProvider(current.onlineProviderId, sessionFeatures)
            if (localOnlyReleased) featureAccess.revokeProvider("ask_brave", sessionFeatures)
            stopOnline()
            mutableState.value = state.value.copy(mediaUseLocalResults = false, mediaStatus = null)
            refreshNetwork()
        }
        // Defaults and selected providers belong to the next capture. A live
        // capture keeps its own choices; settings can still revoke permissions.
        else if (key in setOf(ProcessingSettings.COPY_KEY, ProcessingSettings.TRANSLATE_KEY, ProcessingSettings.AI_COPY_KEY, ProcessingSettings.AI_TRANSLATE_KEY) || key?.startsWith("provider_copy_") == true || key?.startsWith("provider_translate_") == true) scope.launch { refreshNetwork() }
    }
    private var onlineJob: Job? = null
    private var warmJob: Job? = null
    private var warmed = false
    private val visible = MutableStateFlow(true)
    private var generation = 0L
    private var source = "auto"
    private var target = "en"
    private var started = false
    private var closed = false
    /** Set only when the page's host paused mid-request; blocks automatic restarts until that host resumes. */
    internal var hostPaused = false; private set
    private var listening = false
    internal val braveWebsite = BraveWebsiteBroker(context, ghost = !allowOnline, directScreenRequests = true) { started && !closed && visible.value && state.value.preferred == ProcessingMode.BRAVE }
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { refreshSoon() }
        override fun onLost(network: Network) { refreshSoon() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { refreshSoon() }
        private fun refreshSoon() { scope.launch { refreshNetwork() } }
    }
    fun start() {
        if (closed || started) return
        started = true
        active = this
        prefs.registerOnSharedPreferenceChangeListener(preferenceWatch)
        scope.launch {
            ProviderRegistry.records.collect { records ->
                val next = records.associateBy { it.id }
                val changed = setOf(state.value.onlineProviderId, state.value.localAiProviderId)
                    .filter { knownProviders[it] != next[it] }.toSet()
                knownProviders = next
                if (changed.isEmpty()) return@collect
                changed.forEach { featureAccess.revokeProvider(it, sessionFeatures) }
                results.keys.removeAll { it.first in changed }
                selectedText.keys.removeAll { it.first in changed }
                val currentChanged = state.value.providerId() in changed
                if (currentChanged) {
                    revokeConsent(); stopOnline()
                    mutableState.value = state.value.copy(mediaUseLocalResults = false, mediaStatus = null)
                }
                val onlineAvailable = if (state.value.onlineProviderId in changed) next[state.value.onlineProviderId]?.let { it.enabled && it.vision && it.kind != ProviderKind.LOCAL } == true else state.value.onlineProviderAvailable
                val localAvailable = if (state.value.localAiProviderId in changed) next[state.value.localAiProviderId]?.let { it.enabled && it.vision && it.kind == ProviderKind.LOCAL } == true else state.value.localAiProviderAvailable
                val unavailable = when (state.value.preferred) { ProcessingMode.ONLINE -> !onlineAvailable; ProcessingMode.LOCAL_AI -> !localAvailable; else -> false }
                mutableState.value = state.value.copy(onlineProviderAvailable = onlineAvailable, localAiProviderAvailable = localAvailable,
                    copyEnabled = featureAllowed(state.value.onlineProviderId, false),
                    translationEnabled = featureAllowed(state.value.onlineProviderId, true),
                    aiCopyEnabled = featureAllowed(state.value.localAiProviderId, false),
                    aiTranslationEnabled = featureAllowed(state.value.localAiProviderId, true),
                    failure = if (currentChanged) if (unavailable) "This screen assistant was removed. Choose a replacement in Settings." else null else state.value.failure)
                if (currentChanged) ensureOnline()
            }
        }
        if (allowOnline) try { manager?.registerDefaultNetworkCallback(callback); listening = manager != null } catch (_: RuntimeException) { }
        refreshNetwork()
        ensureOnline()
        startWarmup()
    }
    private fun startWarmup() {
        if (!allowPassivePreparation || closed || !started || !visible.value || warmed || warmJob?.isActive == true) return
        // Keep the original local translation path. Serialize its pixel-heavy scan behind local Copy OCR.
        warmJob = scope.launch {
            try {
                local(); ensureActive()
                bitmap?.takeUnless { it.isRecycled }?.let { warm(context, it) }
                warmed = true
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { }
            catch (_: OutOfMemoryError) { }
        }
    }
    /** Pause unfinished work without discarding provider answers or capture state. */
    internal fun pause() {
        if (closed || !visible.value) return
        visible.value = false
        revokeConsent()
        stopOnline()
        warmJob?.cancel(); warmJob = null
    }
    /** A resumed visible host may restart only the Ask Brave work that its own pause cancelled
     * ([BraveWebsiteHostPaused]). A timeout, declined review, Stop or error never restarts here.
     * Posted, so a cancellation still unwinding cannot make ensureOnline see a stale active job. */
    fun hostResumed() {
        if (closed || !hostPaused) return
        hostPaused = false
        scope.launch(Dispatchers.Main) { ensureOnline() }
    }
    internal fun resume() {
        if (closed || visible.value) return
        visible.value = true
        hostPaused = false
        refreshNetwork()
        startWarmup()
    }
    fun select(mode: ProcessingMode) {
        if (closed) return
        val accepted = if (!allowOnline && mode.isOnline) ProcessingMode.LOCAL else mode
        if (panelReturn == null) featureModes[translationFeature] = accepted
        hostPaused = false
        if (accepted != state.value.preferred) { revokeConsent(); stopOnline() }
        mutableState.value = state.value.copy(preferred = accepted, connected = allowOnline && internetReady(), failure = null,
            mediaUseLocalResults = if (accepted != state.value.preferred) false else state.value.mediaUseLocalResults,
            mediaStatus = if (accepted != state.value.preferred) null else state.value.mediaStatus)
        if (!state.value.assisted) stopOnline() else ensureOnline()
    }
    internal fun activateFeature(translation: Boolean) {
        if (panelReturn != null) return // Reattaching either control must not switch the active text panel.
        if (translationFeature != translation) {
            revokeConsent(); stopOnline()
            mutableState.value = state.value.copy(mediaUseLocalResults = false, mediaStatus = null)
        }
        translationFeature = translation
        select(featureModes.getValue(translation))
    }
    internal fun selectForFeature(mode: ProcessingMode, translation: Boolean) {
        if (closed || (!allowOnline && mode.isOnline)) return
        translationFeature = translation
        if (panelReturn == null) featureModes[translation] = mode
        hostPaused = false
        revokeConsent(); stopOnline()
        if (state.value.preferred != mode) stopOnline()
        if (mode != ProcessingMode.LOCAL) {
            val id = state.value.providerId(mode)
            if (sessionFeatures.add(id to translation) && panelReturn == null) {
                results.keys.removeAll { it.first == id }
                stopOnline()
            }
        }
        // Refresh flags before starting the newly selected provider; do not write preferences.
        mutableState.value = state.value.copy(preferred = mode, failure = null, resultDetail = null, mediaUseLocalResults = false, mediaStatus = null)
        if (mode.isOnline && ChatRoutingSettings.localOnly(context) && visible.value && internetReady()) {
            onlineConsent = ScreenOnlineConsent(state.value.providerId(mode), translation, source, target,
                if (translation) selectionTarget else null)
            if (panelReturn == null) results.keys.removeAll { it.first == state.value.providerId(mode) }
            if (translation) selectionTarget?.let { selectedText.remove(state.value.providerId(mode) to it) }
            stopOnline()
        }
        refreshNetwork()
    }
    @Suppress("UNUSED_PARAMETER")
    @JvmOverloads fun refreshNetwork(refreshPreference: Boolean = false) {
        if (closed) return
        val onlineId = state.value.onlineProviderId
        val localId = state.value.localAiProviderId
        var next = state.value.copy(connected = allowOnline && internetReady(), privateAttachments = PrivacyProcessingSettings.enabled(context), localOnly = ChatRoutingSettings.localOnly(context), mediaAskEveryTime = OnlineMediaSettings.askEveryTime(context), preferred = state.value.preferred,
            copyEnabled = featureAllowed(onlineId, false),
            translationEnabled = featureAllowed(onlineId, true),
            aiCopyEnabled = featureAllowed(localId, false),
            aiTranslationEnabled = featureAllowed(localId, true),
            braveCopyEnabled = featureAllowed("ask_brave", false),
            braveTranslationEnabled = featureAllowed("ask_brave", true),
            onlineProviderId = onlineId, localAiProviderId = localId,
            onlineProviderAvailable = if (onlineId != state.value.onlineProviderId) true else state.value.onlineProviderAvailable,
            localAiProviderAvailable = if (localId != state.value.localAiProviderId) true else state.value.localAiProviderAvailable)
        if (next.localOnly != state.value.localOnly || !next.connected || next.privateAttachments != state.value.privateAttachments || next.onlineProviderId != state.value.onlineProviderId || next.localAiProviderId != state.value.localAiProviderId) revokeConsent()
        if (next.localOnly != state.value.localOnly || next.privateAttachments != state.value.privateAttachments || next.preferred != state.value.preferred || next.copyEnabled != state.value.copyEnabled || next.translationEnabled != state.value.translationEnabled || next.aiCopyEnabled != state.value.aiCopyEnabled || next.aiTranslationEnabled != state.value.aiTranslationEnabled || next.braveCopyEnabled != state.value.braveCopyEnabled || next.braveTranslationEnabled != state.value.braveTranslationEnabled || next.onlineProviderId != state.value.onlineProviderId || next.localAiProviderId != state.value.localAiProviderId) {
            results.clear(); selectedText.clear(); stopOnline()
            next = next.copy(preparing = false, failure = null, resultDetail = null, mediaUseLocalResults = false, mediaStatus = null,
                mediaConsentToken = null)
        }
        val consent = onlineConsent?.takeIf { it.matches(next.providerId(), source, target, selectionTarget) }
        next = next.copy(copyOnlineAuthorized = consent?.translation == false,
            translationOnlineAuthorized = consent?.translation == true,
            onlineConsentRevision = state.value.onlineConsentRevision, selectedTextActive = selectionTarget != null)
        next = next.copy(resultDetail = if (next.assisted) results[Triple(next.providerId(), source, target)]?.partialDetail else null)
        if (next != state.value) mutableState.value = next
        if (!next.assisted) stopOnline() else ensureOnline()
    }
    fun toggle() {
        val modes = ProcessingMode.entries.filter { allowOnline || !it.isOnline }
        select(modes[(modes.indexOf(state.value.preferred) + 1) % modes.size])
    }
    fun languages(input: String, output: String) {
        if (source == input && target == output) return
        source = input; target = output; hostPaused = false; revokeConsent(); stopOnline()
        mutableState.value = state.value.copy(failure = null, resultDetail = null, mediaUseLocalResults = false, mediaStatus = null)
        ensureOnline()
    }
    internal fun result(input: String = "auto", output: String = "en") = results[Triple(state.value.providerId(), input, output)]
    internal fun copyNodes(fallback: List<TextNode>): List<TextNode> =
        if (state.value.copyAssisted) (result(source, target) ?: result())?.nodes ?: fallback else fallback
    @JvmName("currentResult") internal fun currentResult() = result(source, target)
    fun retry() {
        hostPaused = false
        if (result(source, target)?.incompleteRegions?.let { it > 0 } == true)
            results.remove(Triple(state.value.providerId(), source, target))
        if (state.value.preferred.isOnline && state.value.localOnly) selectForFeature(state.value.preferred, translationFeature)
        else { mutableState.value = state.value.copy(failure = null, resultDetail = null, mediaUseLocalResults = false, mediaStatus = null); ensureOnline() }
    }
    fun observe(action: Runnable): Closeable {
        val job = scope.launch { state.collect { action.run() } }
        return Closeable { job.cancel() }
    }
    /** The selected-text panel still computes its local answer alongside this cancellable online answer. */
    fun observeSelection(text: String, answer: java.util.function.BiConsumer<String?, String?>): Closeable =
        watchSelection(text, answer, panel = false)

    /** Install the text-only guard before attaching the translation picker. */
    fun observePanelSelection(text: String, answer: java.util.function.BiConsumer<String?, String?>): Closeable =
        watchSelection(text, answer, panel = true)

    private class SelectionWatch(val job: Job, val dispose: () -> Unit) : Closeable {
        override fun close() = dispose()
    }

    /** Old buttons can outlive the panel that owns the current selected text. */
    fun ownsSelection(watch: Closeable): Boolean =
        !closed && visible.value && watch is SelectionWatch && watch.job === selectionJob && watch.job.isActive

    private fun watchSelection(text: String, answer: java.util.function.BiConsumer<String?, String?>,
        panel: Boolean): Closeable {
        if (closed) return Closeable {}
        val owner = ++selectionOwner
        selectionJob?.cancel()
        revokeConsent()
        selectionTarget = text
        if (panel && panelReturn == null) {
            panelReturn = PanelReturn(translationFeature, state.value, sessionFeatures.toSet(), hostPaused)
            stopOnline()
            translationFeature = true
            mutableState.value = state.value.copy(selectedTextActive = true, preferred = featureModes.getValue(true),
                failure = null, resultDetail = null, mediaUseLocalResults = false, mediaStatus = null)
        } else mutableState.value = state.value.copy(selectedTextActive = true)
        val job = scope.launch {
            state.combine(visible) { current, shown -> SelectionRequest(current.preferred,
                current.translationAssisted && shown, current.providerId(), current.onlineConsentRevision) }
                .distinctUntilChanged().collectLatest { request ->
                val (mode, assisted, providerId) = request
                fun current() = !closed && owner == selectionOwner && request == state.value.let {
                    SelectionRequest(it.preferred, it.translationAssisted && visible.value, it.providerId(), it.onlineConsentRevision)
                }
                if (!current()) return@collectLatest
                if (panel || !assisted) answer.accept(null, null)
                if (!assisted) return@collectLatest
                try {
                    val key = providerId to text
                    val cached = selectedText[key]
                    val result = cached ?: result()?.let { screen ->
                        val index = screen.nodes.indexOfFirst { it.fullText == text }
                        screen.translations.firstOrNull { index >= 0 && it.original == screen.nodes[index].fullText }?.translated
                    } ?: run {
                        if (mode == ProcessingMode.LOCAL_AI) LocalVisionRuntime.userRequest(context) {
                            withTimeoutOrNull(60_000) { if (providerId == "local") localAiSelection(text) else providerSelection(providerId, text, true) }
                        }
                            ?: throw java.io.IOException("Local AI took too long. Local translation is still available.")
                        else {
                            if (!allowOnline || text.length > 16000 || !internetReady()) throw java.io.IOException("Select a shorter passage or switch to Local.")
                            val explicit = state.value.localOnly
                            if (explicit && (onlineConsent?.takeIf { it.translation && it.matches(providerId, source, target, text) }?.claim() != true))
                                return@collectLatest
                            ScreenOnlinePolicy.run(context, providerId, copy = false, translate = true, selection = text, explicit = explicit) {
                                PrivacyProcessing.guard(context) {
                                    if (PrivacyProcessingSettings.enabled(context)) throw java.io.IOException("Local description keeps selected text processing on this device.")
                                    ScreenOnlinePolicy.requireAllowed(context, providerId, translate = true, selection = text)
                                    if (providerId == "lumo") {
                                        val wire = LumoProtocol.encryptPayload(OnlineScreenProtocol.textPayload(text,
                                            AssistantPromptSettings.screen(context, ChatProvider.LUMO, copy = false, translate = true)).put("model", LumoModelSettings.get(context).id))
                                        OnlineScreenProtocol.textAnswer(LumoTransport.request(wire.payload, wire.crypto))
                                    }
                                    else if (providerId == "ask_brave") withContext(braveWebsite.requests) { BraveWebsiteTextSend.run { providerSelection(providerId, text, false) } }
                                    else providerSelection(providerId, text, false)
                                }
                            }
                        }
                    }
                    ensureActive()
                    if (!current()) return@collectLatest
                    while (selectedText.size >= 32) selectedText.remove(selectedText.keys.first())
                    selectedText[key] = result
                    answer.accept(result, null)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    ensureActive()
                    if (current()) answer.accept(null, failure.message ?: "AI translation couldn't finish.")
                }
            }
        }
        selectionJob = job
        return SelectionWatch(job) {
            job.cancel()
            if (!closed && selectionOwner == owner && selectionJob === job) {
                selectionJob = null
                revokeConsent()
                panelReturn?.let { previous ->
                    // A text-only choice cannot authorize a later whole-screen request.
                    sessionFeatures.retainAll(previous.existingGrants)
                    translationFeature = previous.translation
                    hostPaused = previous.paused
                    val old = previous.state
                    mutableState.value = state.value.copy(preferred = old.preferred)
                    refreshNetwork() // Recheck revoked permissions while the text-only guard is still set.
                    // Closing a text panel must never reset a previous screenshot refusal.
                    mutableState.value = state.value.copy(failure = old.failure,
                        mediaUseLocalResults = old.mediaUseLocalResults, mediaStatus = old.mediaStatus)
                    panelReturn = null
                }
                selectionTarget = null
                mutableState.value = state.value.copy(selectedTextActive = false)
            }
        }
    }
    private data class SelectionRequest(val mode: ProcessingMode, val assisted: Boolean, val providerId: String, val revision: Long)
    /** A callback is valid only for the still-visible frozen capture that asked. */
    fun chooseOnlineMedia(mode: String?, token: Long? = state.value.mediaConsentToken) {
        if (token == null || token != state.value.mediaConsentToken) return
        mediaDecision?.complete(if (closed || !visible.value) null else OnlineMediaMode.entries.firstOrNull { it.key == mode })
    }
    private suspend fun requestOnlineMedia(): OnlineMediaMode? = withContext(Dispatchers.Main.immediate) {
        if (closed || !visible.value || mediaDecision != null) return@withContext null
        val token = ++mediaSequence
        val decision = CompletableDeferred<OnlineMediaMode?>()
        mediaDecision = decision
        mutableState.value = state.value.copy(mediaConsentToken = token,
            mediaConsentDefault = OnlineMediaSettings.mode(context).key)
        try { withTimeoutOrNull(60_000) { decision.await() } }
        finally {
            if (mediaDecision === decision) {
                mediaDecision = null
                mutableState.value = state.value.copy(mediaConsentToken = null)
            }
        }
    }
    // Platform glass controls share the effective appearance without replacing capture state.
    @android.annotation.SuppressLint("AppCompatCustomView")
    @JvmOverloads fun control(context: Context, translation: Boolean = false): Button = object : Button(context) {
        override fun onConfigurationChanged(config: android.content.res.Configuration) {
            super.onConfigurationChanged(config)
            setTextColor(ThemeSupport.text(context)); background = ThemeSupport.glassDrawable(context)
        }
    }.apply {
        isAllCaps = false; textSize = 13f; minWidth = 0; minimumWidth = 0
        setTextColor(ThemeSupport.text(context)); background = ThemeSupport.glassDrawable(context)
        AppearanceObserver.observe(this) {
            setTextColor(ThemeSupport.text(context)); background = ThemeSupport.glassDrawable(context)
        }
        var menu: android.widget.PopupWindow? = null
        setOnClickListener {
            menu?.dismiss()
            menu = ScreenProcessingChooser.show(this, state.value, translation, allowOnline) { selectForFeature(it, translation) }
        }
        var watcher: Closeable? = null
        fun update() {
            val current = state.value
            if (translationFeature == translation && current.mediaConsentToken != mediaPopupToken && isAttachedToWindow) {
                mediaPopup?.dismiss(); mediaPopup = null
                mediaPopupToken = current.mediaConsentToken
                current.mediaConsentToken?.let { token ->
                    mediaPopupAnchor = this
                    mediaPopup = ScreenMediaConsent.show(this, current.mediaConsentDefault) { choice -> chooseOnlineMedia(choice?.key, token) }
                }
            }
            val title = if (translation) current.translationLabel else current.copyLabel
            text = "$title  ▾"
            isEnabled = !closed
            val detail = if (translation) current.translationDetail else current.copyDetail
            contentDescription = "$title processing. Choose Local, Local AI, ${current.title(ProcessingMode.ONLINE)} or Brave for this capture." + (detail?.let { " $it" } ?: "")
        }
        addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) { activateFeature(translation); watcher = observe(Runnable { update() }) }
            override fun onViewDetachedFromWindow(v: android.view.View) {
                watcher?.close(); watcher = null; menu?.dismiss(); menu = null
                if (mediaPopupAnchor === v) {
                    mediaPopup?.dismiss(); mediaPopup = null; mediaPopupToken = null; mediaPopupAnchor = null
                }
            }
        })
        update()
    }
    private fun stopOnline() {
        generation++; onlineJob?.cancel(); onlineJob = null
        braveWebsite.cancel()
        val pending = mediaDecision
        mediaDecision = null
        mutableState.value = state.value.copy(mediaConsentToken = null)
        pending?.complete(null)
        mediaPopup?.dismiss(); mediaPopup = null; mediaPopupToken = null; mediaPopupAnchor = null
        if (state.value.preparing) mutableState.value = state.value.copy(preparing = false)
    }
    private fun revokeConsent() {
        if (onlineConsent == null) return
        onlineConsent = null
        stopOnline()
        mutableState.value = state.value.copy(copyOnlineAuthorized = false, translationOnlineAuthorized = false,
            onlineConsentRevision = state.value.onlineConsentRevision + 1)
    }
    private fun ensureOnline() {
        // Selected text has its own request. Never start an image or whole-screen OCR request alongside it.
        if (selectionTarget != null) return
        if (state.value.preferred == ProcessingMode.ONLINE && PrivacyProcessingSettings.enabled(context) && !state.value.mediaAskEveryTime) {
            stopOnline(); mutableState.value = state.value.copy(privateAttachments = true)
            return
        }
        if (started && !closed && when (state.value.preferred) { ProcessingMode.ONLINE -> !state.value.onlineProviderAvailable; ProcessingMode.LOCAL_AI -> !state.value.localAiProviderAvailable; else -> false }) {
            mutableState.value = state.value.copy(preparing = false, failure = "This screen assistant was removed. Choose a replacement in Settings.")
            return
        }
        if (!started || closed || hostPaused || !visible.value || !state.value.assisted || (!state.value.copyAssisted && !state.value.translationAssisted) || state.value.failure != null || onlineJob?.isActive == true || result(source, target) != null) return
        if (!allowOnline && state.value.preferred.isOnline) return
        val image = bitmap?.takeUnless { it.isRecycled } ?: return
        val input = source; val output = target; val mode = state.value.preferred; val providerId = state.value.providerId(); val turn = ++generation
        val copyAllowed = state.value.copyAssisted && featureModes[false] == mode
        val translateAllowed = state.value.translationAssisted && featureModes[true] == mode
        if (!copyAllowed && !translateAllowed) return
        val explicit = mode.isOnline && state.value.localOnly
        if (explicit && onlineConsent?.takeIf { it.matches(providerId, input, output, null) }?.claim() != true) return
        mutableState.value = state.value.copy(preparing = true, failure = null, resultDetail = null)
        onlineJob = scope.launch {
            val perform: suspend () -> Unit = perform@{
            try {
                val mediaRequest = if (mode == ProcessingMode.ONLINE) OnlineMediaRequest(context, authorize = { requestOnlineMedia() }) else null
                if (mediaRequest != null) {
                    val choice = try { mediaRequest.resolvePhotos() } catch (failure: java.io.IOException) {
                        if (generation == turn && !closed) mutableState.value = state.value.copy(mediaUseLocalResults = true,
                            mediaStatus = "Screen sharing cancelled · using local results", preparing = false)
                        throw failure
                    }
                    if (choice == OnlineMediaMode.LOCAL_DESCRIPTION) {
                        if (generation == turn && !closed) mutableState.value = state.value.copy(mediaUseLocalResults = true,
                            mediaStatus = "Local screen results · photo kept on this device", preparing = false)
                        return@perform
                    }
                    ensureActive()
                    if (generation != turn || closed || !visible.value) return@perform
                }
                val process: suspend () -> OnlineScreenResult = {
                val nodes = local()
                currentCoroutineContext().ensureActive()
                if (mode.isOnline && !internetReady()) { refreshNetwork(); throw CancellationException("Connection changed") }
                if (nodes.isEmpty()) OnlineScreenResult(emptyList(), emptyList(), emptyList(), input, output)
                    else if (mode == ProcessingMode.LOCAL_AI) withTimeoutOrNull(120_000) {
                        if (providerId == "local") localAiRequest?.invoke(nodes, image, input, output)
                            ?: LocalScreenProcessor.process(context, nodes, image, input, output, copyAllowed, translateAllowed)
                        else processProvider(providerId, nodes, image, input, output, copyAllowed, translateAllowed, true, null)
                    }
                        ?: throw java.io.IOException("Local AI took too long for this screen. Local results are still available.")
                    else if (providerId == "ask_brave") withContext(braveWebsite.requests) { BraveWebsiteTextSend.run {
                        processProvider(providerId, nodes, image, input, output, copyAllowed, translateAllowed, false, null)
                    } }
                    else if (providerId == "lumo") request?.invoke(nodes, image, input, output)
                        ?: requestLumo(nodes, image, input, output, copyAllowed, translateAllowed, requireNotNull(mediaRequest))
                    else processProvider(providerId, nodes, image, input, output, copyAllowed, translateAllowed, false, mediaRequest)
                }
                val result = if (mode == ProcessingMode.LOCAL_AI) LocalVisionRuntime.userRequest(context, process)
                    else ScreenOnlinePolicy.run(context, providerId, copyAllowed, translateAllowed, explicit = explicit) {
                        PrivacyProcessing.guard(context) {
                            process()
                        }
                    }
                ensureActive()
                if (generation != turn || closed || (mode.isOnline && !internetReady())) return@perform
                while (results.size >= 3) results.remove(results.keys.first())
                results[Triple(providerId, input, output)] = result
                mutableState.value = state.value.copy(resultDetail = result.partialDetail)
            } catch (cancelled: CancellationException) {
                if (mode == ProcessingMode.LOCAL_AI && generation == turn && !closed)
                    mutableState.value = state.value.copy(failure = "Local AI stopped. Select it again to resume.")
                // Build 60: only a paused/departed page host may be restarted later, by that host's resume.
                // A declined review or other website cancellation is shown and never repeated automatically.
                if (mode == ProcessingMode.BRAVE && generation == turn && !closed) {
                    if (cancelled is BraveWebsiteHostPaused) hostPaused = true
                    else mutableState.value = state.value.copy(failure = "Brave AI request was cancelled. Nothing more was sent.")
                }
                throw cancelled
            }
            catch (failure: Exception) {
                if (generation == turn && !closed) mutableState.value = state.value.copy(failure = failure.message?.take(160) ?: "Lumo couldn't finish.")
            } catch (_: OutOfMemoryError) {
                if (generation == turn && !closed) mutableState.value = state.value.copy(failure = "Not enough memory for AI processing.")
            } finally {
                if (generation == turn && !closed) mutableState.value = state.value.copy(preparing = false)
            }
            }
            try { if (mode == ProcessingMode.ONLINE) PrivacyProcessing.guard(context, perform) else perform() }
            finally { if (generation == turn && !closed) mutableState.value = state.value.copy(preparing = false) }
        }
    }
    override fun close() {
        if (closed) return
        closed = true; stopOnline()
        onlineConsent = null; selectionTarget = null; panelReturn = null; selectionJob = null
        if (listening) try { manager?.unregisterNetworkCallback(callback) } catch (_: RuntimeException) { }
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceWatch)
        scope.cancel(); results.clear(); selectedText.clear(); sessionFeatures.clear()
        if (active === this) { active = null; ScreenTranslator.releasePrepared() }
    }
    private suspend fun requestLumo(nodes: List<TextNode>, image: Bitmap, source: String, target: String,
        copy: Boolean, translate: Boolean, mediaRequest: OnlineMediaRequest): OnlineScreenResult {
        ScreenOnlinePolicy.requireAllowed(context, "lumo", copy, translate)
        if (mediaRequest.resolvePhotos() != OnlineMediaMode.ERASE_METADATA) throw java.io.IOException("Local screen results keep the photo on this device.")
        val attachment = withContext(Dispatchers.Default) { LumoAttachments.fromBitmap(image) }
        try {
            val payload = OnlineScreenProtocol.payload(nodes, attachment.images.single().jpeg, source, target, copy, translate,
                AssistantPromptSettings.screen(context, ChatProvider.LUMO, copy, translate)).put("model", LumoModelSettings.get(context).id)
            val wire = withContext(Dispatchers.Default) { LumoProtocol.encryptVisionPayload(payload) }
            currentCoroutineContext().ensureActive()
            ScreenOnlinePolicy.requireAllowed(context, "lumo", copy, translate)
            val answer = LumoTransport.request(wire.payload, wire.crypto)
            return withContext(Dispatchers.Default) { OnlineScreenProtocol.parse(answer, nodes, image, source, target, copy, translate) }
        } finally { attachment.discard() }
    }
    private suspend fun processProvider(id: String, nodes: List<TextNode>, image: Bitmap, input: String, output: String,
        copy: Boolean, translate: Boolean, localOnly: Boolean, mediaRequest: OnlineMediaRequest?): OnlineScreenResult =
        providerRequest?.invoke(id, nodes, image, input, output, copy, translate, localOnly)
            ?: ProviderScreenProcessor.process(context, id, nodes, image, input, output, copy, translate, localOnly,
                sessionOptIn = true, mediaRequest = mediaRequest)
}
