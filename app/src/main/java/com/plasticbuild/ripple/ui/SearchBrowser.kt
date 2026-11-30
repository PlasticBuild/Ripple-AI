package com.plasticbuild.ripple.ui

import com.plasticbuild.ripple.EngineSupport
import com.plasticbuild.ripple.AskBraveBrowser

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import com.plasticbuild.ripple.BuildConfig
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Message
import android.view.View
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.*
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.ui.input.pointer.pointerInput
import com.plasticbuild.ripple.GoogleQueryNavigation
import com.plasticbuild.ripple.OnlineRequestGuard
import com.plasticbuild.ripple.GoogleAllEntry
import com.plasticbuild.ripple.GoogleBrowserHandoff
import com.plasticbuild.ripple.GoogleImageRoute
import com.plasticbuild.ripple.GoogleImageRecovery
import com.plasticbuild.ripple.BrowserNavigationPermit
import com.plasticbuild.ripple.BrowserFailure
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.GuardClient
import com.plasticbuild.ripple.BrowserPrivacy
import com.plasticbuild.ripple.BrowserAdBlockRecovery
import com.plasticbuild.ripple.BrowserPrivacySettings
import com.plasticbuild.ripple.SearchPageStyle
import com.plasticbuild.ripple.SearchSupport
import com.plasticbuild.ripple.SearchLinkRouting
import com.plasticbuild.ripple.ThemeSupport
import com.plasticbuild.ripple.LocalAppearance
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.DirectImageUpload
import com.plasticbuild.ripple.DirectUploadPolicy
import com.plasticbuild.ripple.DirectUploadDialog
import com.plasticbuild.ripple.GoogleDirectUploadAutomation
import com.plasticbuild.ripple.GoogleDirectUploadProtocol
import com.plasticbuild.ripple.GoogleWebsitePagePolicy
import com.plasticbuild.ripple.GoogleHttpFailureObserver
import com.plasticbuild.ripple.CaptureBrowserInputGate
import com.plasticbuild.ripple.ExternalActivityGuard
import com.plasticbuild.ripple.PhotoUploadPrivacy
import com.plasticbuild.ripple.PreparedPhotoPicker

/** Fixed numeric debug observations only. No document data, IDs or retained View. */
private class BrowserScaleTrace {
    enum class Event { ATTACHED, SIZE_BEFORE, SIZE_AFTER, CONFIG_BEFORE, CONFIG_AFTER, SCALE, DOCUMENT, RETIRED, CORRECTION_INTENT, CORRECTION_RESULT }
    private var count = 0
    private var document = 0
    private var closed = false
    private var callbackScale = 0
    private var previous: List<Int>? = null
    private fun scale(value: Float): Int =
        if (value.isFinite() && value > 0f) (value.coerceAtMost(1000f) * 1_000_000f).toInt() else 0

    fun document(view: WebView) {
        if (closed) return
        document = (document + 1).coerceAtMost(64)
        callbackScale = 0
        record(view, Event.DOCUMENT)
    }
    fun changed(view: WebView, old: Float, current: Float) {
        if (closed) return
        callbackScale = scale(current)
        record(view, Event.SCALE, oldScale = scale(old), newScale = callbackScale)
    }
    fun correction(view: WebView, event: Event, old: Float, current: Float) {
        record(view, event, oldScale = scale(old), newScale = scale(current))
    }
    @Suppress("DEPRECATION") // Getter is deliberately labelled async; it is never correction authority.
    fun record(view: WebView, event: Event, nextWidth: Int = view.width, nextHeight: Int = view.height,
               incomingDensity: Int = 0, incomingWidthDp: Int = 0, oldScale: Int = 0, newScale: Int = 0,
               oldWidth: Int = 0, oldHeight: Int = 0) {
        // Constructors may invoke overridden methods before WebView internals are ready.
        if (!com.plasticbuild.ripple.BuildConfig.DEBUG || closed || count >= 128 || !view.isAttachedToWindow) return
        val config = view.resources.configuration
        val values = listOf(event.ordinal, document, view.width.coerceIn(0, 32768), view.height.coerceIn(0, 32768),
            nextWidth.coerceIn(0, 32768), nextHeight.coerceIn(0, 32768), config.densityDpi.coerceIn(0, 10000),
            config.screenWidthDp.coerceIn(0, 32768), incomingDensity.coerceIn(0, 10000), incomingWidthDp.coerceIn(0, 32768),
            callbackScale, scale(view.scale), view.scrollX.coerceIn(-1_000_000, 1_000_000),
            view.scrollY.coerceIn(-1_000_000, 1_000_000), oldScale, newScale, oldWidth.coerceIn(0, 32768), oldHeight.coerceIn(0, 32768))
        if (values == previous) return
        previous = values
        count++
        android.util.Log.d("RippleBrowserScale", "event=${event.name} n=$count doc=$document " +
            "w=${values[2]} h=${values[3]} nextW=${values[4]} nextH=${values[5]} dpi=${values[6]} widthDp=${values[7]} " +
            "incomingDpi=${values[8]} incomingWidthDp=${values[9]} callbackScaleE6=${values[10]} asyncGetterScaleE6=${values[11]} " +
            "scrollX=${values[12]} scrollY=${values[13]} oldCallbackScaleE6=${values[14]} newCallbackScaleE6=${values[15]} " +
            "oldW=${values[16]} oldH=${values[17]}")
    }
    // Separate closed provenance schema: these are page-world numeric observations,
    // never native callback samples, document data or a security authority.
    enum class RendererEvent { FIRST, SECOND, REFUSED, PREFERENCE_SEEDED, RENDERER_INITIAL_PREFERENCE }
    fun renderer(view: WebView, event: RendererEvent, observation: BrowserScaleContinuity.RendererObservation?) {
        if (!com.plasticbuild.ripple.BuildConfig.DEBUG || closed || count >= 128 || !view.isAttachedToWindow) return
        fun fixed(value: Double?, multiplier: Double, limit: Double): Long =
            if (value != null && value.isFinite() && value > 0.0 && value <= limit)
                (value * multiplier).toLong() else 0L
        count++
        android.util.Log.d("RippleBrowserScale", "renderer=${event.name} n=$count doc=$document " +
            "w=${view.width.coerceIn(0, 32768)} h=${view.height.coerceIn(0, 32768)} " +
            "dpi=${view.resources.configuration.densityDpi.coerceIn(0, 10000)} " +
            "cssWidthE3=${fixed(observation?.cssWidth, 1000.0, 1000000.0)} " +
            "dprE6=${fixed(observation?.devicePixelRatio, 1000000.0, 1000.0)} " +
            "visualScaleE6=${fixed(observation?.visualScale, 1000000.0, 1000.0)} " +
            "rendererScaleE6=${fixed(observation?.pixelsPerCssPixel, 1000000.0, 1000.0)}")
    }
    fun retire(view: WebView) {
        record(view, Event.RETIRED)
        closed = true
        previous = null
    }
}

/**
 * A main-frame request begins an attempt before Chromium delivers UI callbacks.
 * In particular, HTTP errors may precede onPageStarted for that same attempt.
 * This object crosses the WebView IO/main threads; UI state is applied only on main.
 * WebView exposes URLs, not request IDs: overlapping attempts with identical URLs
 * cannot be perfectly distinguished. Explicit actions and observed requests reset state.
 */
internal class BrowserDocumentErrors {
    data class Failure(val message: String, val imageSearchUnavailable: Boolean)
    data class Snapshot(val url: String, val failure: Failure?)

    private var documentOwner: Any = Any()
    @Synchronized fun documentToken(): Any = documentOwner
    @Synchronized fun requestOwner(): Pair<Any, String?> = documentOwner to currentUrl
    @Synchronized fun ownsDocument(token: Any, url: String?): Boolean = documentOwner === token && currentUrl == url
    private var currentUrl: String? = null
    private var expectedRequest = false
    private var currentFailure: Failure? = null
    private var completed = false
    private var documentStarted = false
    private val superseded = LinkedHashSet<String>()

    private fun replace(url: String?) {
        documentOwner = Any(); documentStarted = false
        currentUrl?.takeIf { it != url }?.let {
            superseded.add(it)
            if (superseded.size > 8) superseded.remove(superseded.first())
        }
        currentUrl = url
        currentFailure = null
        completed = false
    }

    /** A source change, explicit reload or the one allowed alternate starts fresh. */
    @Synchronized fun expect(url: String?) {
        replace(url?.takeIf { it.isNotBlank() })
        currentUrl?.let(superseded::remove)
        expectedRequest = currentUrl != null
    }

    /** Includes browser-initiated navigation and a successful reload of the same URL. */
    @Synchronized fun requested(url: String) {
        if (expectedRequest && currentUrl != url) return
        replace(url)
        superseded.remove(url)
        expectedRequest = false
    }

    @Synchronized fun failed(url: String, message: String, image: Boolean = false,
                             visibleUrl: String? = null, redirect: Boolean = false): Snapshot? {
        if (currentUrl != url) {
            // Interception does not cover subsequent redirect URLs. Accept the current
            // final document, including a redirect failure before its pageStarted.
            if (expectedRequest || (url in superseded && !(completed && visibleUrl == url))) return null
            if (visibleUrl != url && !(redirect && visibleUrl == currentUrl && currentFailure == null)) return null
            replace(url)
        }
        currentFailure = Failure(message, image)
        return Snapshot(url, currentFailure)
    }

    /** Posted recovery belongs to this exact failure, even across same-URL reloads. */
    @Synchronized fun ownsFailure(snapshot: Snapshot): Boolean =
        currentUrl == snapshot.url && snapshot.failure != null && currentFailure === snapshot.failure

    /** Null means an older document's callback must not reset the current one. */
    @Synchronized fun started(url: String?, visibleUrl: String?): Snapshot? {
        if (url.isNullOrBlank()) return null
        if (currentUrl != url) {
            // Cached/history navigation can start without an interception callback.
            // A pending explicit target and the actual WebView URL reject late starts.
            if (expectedRequest || visibleUrl != url || (url in superseded && !completed)) return null
            replace(url)
            superseded.remove(url)
        }
        // Cached/website-initiated same-URL reloads may have no observed request callback.
        if (documentStarted) documentOwner = Any()
        documentStarted = true
        expectedRequest = false
        return Snapshot(url, currentFailure)
    }

    /** pushState/replaceState keep the document token; full requests/reloads replace it. */
    @Synchronized fun sameDocumentHistory(url: String?) {
        if (!url.isNullOrBlank() && !expectedRequest) currentUrl = url
    }

    @Synchronized fun finished(url: String?) {
        if (url == currentUrl) completed = true
    }
}

/** A delayed download belongs to its still-visible browser, not merely its Activity.
 * Predicates read the existing live browser state at callback delivery; no new lifetime is created.
 */
internal fun ownedBrowserDownloadListener(
    owner: WebView,
    currentOwner: () -> WebView?,
    active: () -> Boolean,
    released: (WebView) -> Boolean,
    open: (String) -> Unit,
    chatSessionId: String? = null,
    blocked: (String) -> Unit = {},
): DownloadListener = DownloadListener { url, _, _, _, _ ->
    if (!released(owner) && active() && currentOwner() === owner &&
        Uri.parse(url).scheme in setOf("http", "https")) {
        if (chatSessionId == null) open(url)
        else if (BrowserPrivacy.isSessionActive(chatSessionId)) blocked(
            if (BrowserPrivacy.isGhostSession(chatSessionId)) BrowserPrivacy.EXTERNAL_MESSAGE
            else BrowserPrivacy.DOWNLOAD_EXTERNAL_MESSAGE)
    }
}

private class BrowserPage {
    val documentErrors = BrowserDocumentErrors()
    var url by mutableStateOf("")
    var progress by mutableIntStateOf(0)
    var back by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var imageSearchUnavailable by mutableStateOf(false)
    fun expectDocument(url: String?) {
        documentErrors.expect(url)
        error = null; imageSearchUnavailable = false; progress = 0
    }
    fun applyDocument(snapshot: BrowserDocumentErrors.Snapshot) {
        error = snapshot.failure?.message
        imageSearchUnavailable = snapshot.failure?.imageSearchUnavailable == true
        progress = if (snapshot.failure == null) 0 else 100
    }
    fun update(view: WebView) {
        url = view.url.orEmpty(); back = view.canGoBack()
    }
}

/** Native glass navigation with the real, interactive provider document underneath. */
@Composable
internal fun SearchBrowser(
    startUrl: String,
    engineName: String,
    visible: Boolean,
    modifier: Modifier = Modifier,
    onCreated: (WebView) -> Unit,
    onDisposed: (WebView) -> Unit,
    onReturn: (() -> Unit)? = null,
    directUpload: DirectImageUpload? = null,
    canSubmitDirectUpload: ((DirectImageUpload) -> Boolean)? = null,
    onImageSearchUnavailable: (() -> Unit)? = null,
    onRetryImageSearch: ((String) -> Unit)? = null,
    chatSessionId: String? = null,
    browserSessionId: String? = chatSessionId,
    onGoogleQuery: ((String) -> Unit)? = null,
    clearChrome: Boolean = false,
    allowFileUploads: Boolean = true,
    webInteractionEnabled: Boolean = true,
    automaticFileChoice: ((WebView, WebChromeClient.FileChooserParams) -> Uri?)? = null,
    onAutomationReady: ((WebView, (Float, Float) -> Boolean) -> Unit)? = null,
    /** Build 60: off everywhere by default. Only the Ask Brave host passes this, for an approved text read that
     * may continue under a background-reply lease; it keeps that page's JavaScript running while paused. */
    keepRunningWhilePaused: (() -> Boolean)? = null,
    allowAutomaticPageRetry: Boolean = true,
    preferGoogleAi: Boolean = false,
    googleAiWebsiteSession: Boolean = false,
    onPageUnavailable: (() -> Unit)? = null,
    directUploadEnabled: () -> Boolean = { true },
    onDirectUploadProgress: ((DirectImageUpload, GoogleDirectUploadProtocol.Snapshot) -> Unit)? = null,
    beforeGoogleNavigation: (() -> Boolean)? = null,
    googleNavigationWaitMillis: (() -> Long)? = null,
    onGoogleHttpFailure: ((Int, String?, Any) -> Unit)? = null,
) = key(chatSessionId, browserSessionId) {
    SearchBrowserContent(startUrl, EngineSupport.displayName(engineName), visible, modifier, onCreated, onDisposed,
        onReturn, directUpload, canSubmitDirectUpload, onImageSearchUnavailable, onRetryImageSearch, chatSessionId, browserSessionId, onGoogleQuery, clearChrome, allowFileUploads, webInteractionEnabled, automaticFileChoice, onAutomationReady,
        keepRunningWhilePaused, allowAutomaticPageRetry, preferGoogleAi, googleAiWebsiteSession, onPageUnavailable,
        directUploadEnabled, onDirectUploadProgress, beforeGoogleNavigation, googleNavigationWaitMillis, onGoogleHttpFailure)
}

@Composable
private fun SearchBrowserContent(
    startUrl: String, engineName: String, visible: Boolean, modifier: Modifier,
    onCreated: (WebView) -> Unit, onDisposed: (WebView) -> Unit, onReturn: (() -> Unit)?,
    directUpload: DirectImageUpload?, canSubmitDirectUpload: ((DirectImageUpload) -> Boolean)?, onImageSearchUnavailable: (() -> Unit)?,
    onRetryImageSearch: ((String) -> Unit)?, chatSessionId: String?, browserSessionId: String?, onGoogleQuery: ((String) -> Unit)?, clearChrome: Boolean, allowFileUploads: Boolean, webInteractionEnabled: Boolean,
    automaticFileChoice: ((WebView, WebChromeClient.FileChooserParams) -> Uri?)?,
    onAutomationReady: ((WebView, (Float, Float) -> Boolean) -> Unit)?,
    keepRunningWhilePaused: (() -> Boolean)? = null,
    allowAutomaticPageRetry: Boolean,
    preferGoogleAi: Boolean,
    googleAiWebsiteSession: Boolean,
    onPageUnavailable: (() -> Unit)?,
    directUploadEnabled: () -> Boolean,
    onDirectUploadProgress: ((DirectImageUpload, GoogleDirectUploadProtocol.Snapshot) -> Unit)?,
    beforeGoogleNavigation: (() -> Boolean)?,
    googleNavigationWaitMillis: (() -> Long)?,
    onGoogleHttpFailure: ((Int, String?, Any) -> Unit)?,
) {
    val context = LocalContext.current
    val ghostBrowser = remember(chatSessionId) { BrowserPrivacy.isGhostSession(chatSessionId) }
    var privacyError by remember { mutableStateOf(BrowserPrivacy.unavailableReason(browserSessionId)) }
    if (privacyError != null) {
        LaunchedEffect(privacyError) { onPageUnavailable?.invoke() }
        Column(modifier.padding(16.dp)) {
            Text(privacyError!!, color = Color(ThemeSupport.text(context)))
            TextButton(onClick = { onReturn?.invoke() }) { Text("Close page") }
        }
        return
    }
    val returnToSource by rememberUpdatedState(onReturn)
    val configuration = LocalConfiguration.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val isVisible by rememberUpdatedState(visible)
    val currentAllowAutomaticPageRetry by rememberUpdatedState(allowAutomaticPageRetry)
    val currentAllowFileUploads by rememberUpdatedState(allowFileUploads)
    val pendingUpload by rememberUpdatedState(directUpload)
    val currentDirectUploadEnabled by rememberUpdatedState(directUploadEnabled)
    val currentUploadProgress by rememberUpdatedState(onDirectUploadProgress)
    val currentGoogleNavigation by rememberUpdatedState(beforeGoogleNavigation)
    val currentGoogleNavigationWait by rememberUpdatedState(googleNavigationWaitMillis)
    val pendingGoogleNavigation = remember { java.util.IdentityHashMap<WebView, Any>() }
    val currentGoogleHttpFailure by rememberUpdatedState(onGoogleHttpFailure)
    // Weak response keys dedupe a repeated callback without retaining response bodies or headers.
    val googleHttpObserver = remember { GoogleHttpFailureObserver() }
    var googleProviderHold by remember { mutableStateOf(false) }
    val currentAutomaticFileChoice by rememberUpdatedState(automaticFileChoice)
    val submissionAllowed by rememberUpdatedState(canSubmitDirectUpload)
    val googleAutomations = remember { java.util.IdentityHashMap<WebView, GoogleDirectUploadAutomation>() }
    val googleReady = remember { java.util.Collections.newSetFromMap(java.util.IdentityHashMap<WebView, Boolean>()) }
    val inputGates = remember { java.util.IdentityHashMap<WebView, CaptureBrowserInputGate>() }
    val scaleTraces = remember { java.util.IdentityHashMap<WebView, BrowserScaleTrace>() }
    val scaleOwners = remember { java.util.IdentityHashMap<WebView, BrowserScaleOwner>() }
    val generatedTouches = remember { java.util.IdentityHashMap<WebView, (Float, Float) -> Boolean>() }
    var googleUploadState by remember { mutableStateOf<GoogleDirectUploadAutomation.State?>(null) }
    val currentStartUrl by rememberUpdatedState(startUrl)
    val uploadAfterFailure by rememberUpdatedState(onImageSearchUnavailable)
    val refreshFailedImage by rememberUpdatedState(onRetryImageSearch)
    val submitGoogleQuery by rememberUpdatedState(onGoogleQuery)
    val imageRecovery = remember { GoogleImageRecovery() }
    val defaultUserAgent = remember(context) { WebSettings.getDefaultUserAgent(context) }
    val text = Color(ThemeSupport.text(context))
    val accent = Color(ThemeSupport.accent(context))
    val page = remember { BrowserPage() }
    val unavailableObserver by rememberUpdatedState(onPageUnavailable)
    LaunchedEffect(page.error, googleProviderHold) { if (page.error != null && !googleProviderHold) unavailableObserver?.invoke() }
    var main by remember { mutableStateOf<WebView?>(null) }
    var rendererFailed by remember { mutableStateOf(false) }
    var recoveryUrl by remember { mutableStateOf<String?>(null) }
    var adBlockNotice by remember { mutableStateOf<String?>(null) }
    val released = remember { java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(java.util.WeakHashMap<WebView, Boolean>())) }
    var popup by remember { mutableStateOf<WebView?>(null) }
    var popupPage by remember { mutableStateOf<BrowserPage?>(null) }
    var expandedView by remember { mutableStateOf<View?>(null) }
    var expandedOwner by remember { mutableStateOf<WebView?>(null) }
    var expandedCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    var preferAll by remember { mutableStateOf(!preferGoogleAi) }
    var fileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var fileOwner by remember { mutableStateOf<WebView?>(null) }
    var fileCustomConfiguration by remember { mutableStateOf<String?>(null) }
    var cropChoice by remember { mutableStateOf<DirectImageUpload?>(null) }
    var fileParams by remember { mutableStateOf<WebChromeClient.FileChooserParams?>(null) }
    var completedUploadId by remember { mutableStateOf<String?>(null) }
    var pickerGuardToken by rememberSaveable { mutableStateOf<String?>(null) }
    var fileRequestId by remember { mutableLongStateOf(0L) }
    var pickerRequestId by remember { mutableStateOf<Long?>(null) }
    val pickerScope = rememberCoroutineScope()
    val photoPreparation = remember(context, pickerScope) {
        BrowserPhotoPickerPreparation<PreparedPhotoPicker>(pickerScope,
            prepare = { PhotoUploadPrivacy.preparePicker(context, it) }, discard = { it.close() })
    }
    fun customWebsiteMediaAllowed() = com.plasticbuild.ripple.CustomBrowserMediaPolicy.permitsImage(
        engineName, com.plasticbuild.ripple.OnlineMediaSettings.mode(context))
    fun customFileRequestCurrent() = com.plasticbuild.ripple.CustomBrowserMediaPolicy.ownsRequest(
        engineName, fileCustomConfiguration, com.plasticbuild.ripple.OnlineMediaSettings.mode(context))
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        ExternalActivityGuard.finish(context, pickerGuardToken); pickerGuardToken = null
        val requestId = pickerRequestId; pickerRequestId = null
        val callback = fileCallback; val owner = fileOwner
        if (requestId == null || requestId != fileRequestId || callback == null || owner == null)
            return@rememberLauncherForActivityResult
        if (!currentAllowFileUploads || !BrowserPrivacy.isSessionActive(browserSessionId) || !customFileRequestCurrent()) {
            fileCallback = null; fileOwner = null; cropChoice = null; fileParams = null
            callback.onReceiveValue(null)
            return@rememberLauncherForActivityResult
        }
        val chosen = DirectUploadPolicy.safePickerUris(context, WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
        photoPreparation.start(owner, chosen,
            owns = { requestId == fileRequestId && fileCallback === callback && fileOwner === owner &&
                currentAllowFileUploads && isVisible && customFileRequestCurrent() && BrowserPrivacy.isSessionActive(browserSessionId) && !released.contains(owner) && (owner === main || owner === popup) },
            deliver = { prepared ->
                val sanitized = prepared?.uris
                fileCallback = null; fileOwner = null
                val upload = pendingUpload
                if (sanitized != null && owner === main && upload != null && DirectUploadPolicy.allowedOrigin(engineName, owner.url))
                    completedUploadId = upload.identity
                callback.onReceiveValue(sanitized)
                if (chosen != null && sanitized == null)
                    Toast.makeText(context, "The photo couldn't be prepared privately. Choose another file.", Toast.LENGTH_SHORT).show()
            })
    }
    fun cancelFileChoice() {
        fileRequestId++; photoPreparation.cancelPending()
        val callback = fileCallback; fileCallback = null; fileOwner = null; cropChoice = null; fileParams = null
        callback?.onReceiveValue(null)
    }
    fun chooseFile(params: WebChromeClient.FileChooserParams) {
        if (!currentAllowFileUploads || !BrowserPrivacy.isSessionActive(browserSessionId) || !customFileRequestCurrent()) { cancelFileChoice(); return }
        cropChoice = null; fileParams = null
        try {
            pickerRequestId = fileRequestId
            pickerGuardToken = ExternalActivityGuard.begin(context); picker.launch(params.createIntent())
        }
        catch (_: Exception) {
            pickerRequestId = null
            ExternalActivityGuard.finish(context, pickerGuardToken); pickerGuardToken = null
            cancelFileChoice(); Toast.makeText(context, "No file picker is available.", Toast.LENGTH_SHORT).show()
        }
    }
    fun closePopup() { popup = null; popupPage = null }
    fun closeExpanded() {
        expandedView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        expandedView = null
        expandedOwner = null
        val callback = expandedCallback; expandedCallback = null; callback?.onCustomViewHidden()
    }
    fun release(view: WebView) {
        if (!released.add(view)) return
        pendingGoogleNavigation.remove(view)
        if (view === main) googleHttpObserver.clear()
        if (expandedOwner === view) closeExpanded()
        if (fileOwner === view) cancelFileChoice()
        photoPreparation.release(view)
        scaleOwners.remove(view)?.close()
        scaleTraces.remove(view)?.retire(view)
        googleAutomations.remove(view)?.close(); googleReady.remove(view)
        inputGates.remove(view); generatedTouches.remove(view)
        onDisposed(view)
        (view.parent as? ViewGroup)?.removeView(view)
        BrowserPrivacy.release(view)
        com.plasticbuild.ripple.BrowserPageTimers.release(view)
        view.stopLoading(); view.destroy()
    }
    fun suppressUnrequestedKeyboard(view: WebView) {
        if (clearChrome && inputGates[view]?.permitted != true) {
            view.clearFocus()
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }
    fun startGoogleAutomation(view: WebView) {
        val upload = pendingUpload
        if (googleAutomations.containsKey(view) || !currentDirectUploadEnabled() || !isVisible || popup != null || expandedView != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            engineName != "Google" || upload == null || upload.identity == completedUploadId || submissionAllowed?.invoke(upload) != true) return
        val automation = GoogleDirectUploadAutomation(view, upload,
            current = { currentDirectUploadEnabled() && view === main && !released.contains(view) && isVisible && popup == null && expandedView == null &&
                BrowserPrivacy.isSessionActive(browserSessionId) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                pendingUpload === upload && submissionAllowed?.invoke(upload) == true },
            touch = { x, y -> generatedTouches[view]?.invoke(x, y) ?: false },
            state = { if (view === main && pendingUpload === upload) {
                if (it in setOf(GoogleDirectUploadAutomation.State.PREPARING, GoogleDirectUploadAutomation.State.UPLOADING))
                    scaleOwners[view]?.cancel()
                googleUploadState = it
                if (it == GoogleDirectUploadAutomation.State.FINISHED || it == GoogleDirectUploadAutomation.State.ATTENTION)
                    scaleOwners[view]?.documentReady(view)
            } }, progress = { receipt ->
                if (view === main && !released.contains(view) && pendingUpload === upload && BrowserPrivacy.isSessionActive(browserSessionId))
                    currentUploadProgress?.invoke(upload, receipt)
            })
        googleAutomations[view] = automation
        if (view in googleReady) automation.documentCommitted()
    }
    // Only an already requested navigation may wait for the app pacing slot. This never queues Send.
    // A new load replaces its old opaque token; a closed view/session cannot execute delayed work.
    fun pacedNavigation(view: WebView, action: () -> Unit) {
        if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return
        if (engineName != "Google") { action(); return }
        val token = Any(); pendingGoogleNavigation[view] = token
        val documentOwner = (if (view === popup) popupPage else page)?.documentErrors ?: return
        val documentAtRequest = documentOwner.documentToken()
        fun proceed() {
            if (pendingGoogleNavigation[view] !== token) return
            if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId) ||
                documentOwner.documentToken() !== documentAtRequest) {
                pendingGoogleNavigation.remove(view); return
            }
            if (!isVisible || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                view.postDelayed({ proceed() }, 1_000L); return
            }
            if (engineName == "Google" && currentGoogleNavigation?.invoke() == false) {
                val wait = currentGoogleNavigationWait?.invoke() ?: 0L
                if (wait > 0) view.postDelayed({ proceed() }, wait.coerceIn(1L, 1_000L))
                else pendingGoogleNavigation.remove(view)
                return
            }
            pendingGoogleNavigation.remove(view); action()
        }
        proceed()
    }
    fun loadSource(view: WebView, url: String) {
        pacedNavigation(view) {
        googleProviderHold = false
        if (BrowserPrivacy.blockTelemetry(view.context, url)) { page.error = OnlineRequestGuard.BLOCKED_MESSAGE; return@pacedNavigation }
        // Set the upload session's UA before navigation, never while a file POST or
        // verification page is loading: changing it mid-load makes WebView reload.
        val directSession = pendingUpload?.engineName == engineName
        val userAgent = GoogleWebsitePagePolicy.userAgent(engineName, directSession, googleAiWebsiteSession, defaultUserAgent)
        imageRecovery.reset()
        page.expectDocument(url)
        scaleOwners[view]?.documentStarted()
        view.stopLoading()
        if (view.settings.userAgentString != userAgent) view.settings.userAgentString = userAgent
        view.setInitialScale(0)
        adBlockNotice = null
        BrowserPrivacy.beginDocument(view, url)
        googleAutomations.remove(view)?.close(); googleReady.remove(view); googleUploadState = null
        inputGates[view]?.documentStarted(); suppressUnrequestedKeyboard(view)
        startGoogleAutomation(view)
        view.loadUrl(url)
        }
    }
    fun reload() {
        if (!BrowserPrivacy.isSessionActive(browserSessionId)) return
        googleProviderHold = false
        if (rendererFailed) { rendererFailed = false; page.error = null }
        else if (popup == null && page.imageSearchUnavailable) {
            val refresh = refreshFailedImage
            if (refresh != null) refresh(currentStartUrl)
            else main?.let { loadSource(it, currentStartUrl) }
        }
        else (popup ?: main)?.let { view -> pacedNavigation(view) {
            (popupPage ?: page).expectDocument(view.url)
            adBlockNotice = null
            BrowserPrivacy.beginDocument(view, view.url)
            scaleOwners[view]?.documentStarted()
            view.reload()
        } }
    }
    fun style(view: WebView) {
        if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return
        val url = view.url
        BrowserPrivacy.cookies(view).setAcceptThirdPartyCookies(view, false)
        // Preserve the real upload controls. Result styling resumes after the crop is handed off.
        if (pendingUpload?.let { it.identity != completedUploadId && it.isUploadForm(url) } == true) { view.setBackgroundColor(android.graphics.Color.WHITE); return }
        val custom = SearchPageStyle.canStyle(url)
        view.setBackgroundColor(if (custom) android.graphics.Color.TRANSPARENT else if (ThemeSupport.isDark(context)) 0xff121212.toInt() else android.graphics.Color.WHITE)
        // CSS styles only known surfaces. Never recolor a CAPTCHA frame or image pixels.
        if (Build.VERSION.SDK_INT >= 33) view.settings.isAlgorithmicDarkeningAllowed = false
        else @Suppress("DEPRECATION") view.settings.forceDark = WebSettings.FORCE_DARK_OFF
        view.evaluateJavascript(SearchPageStyle.script(context, url, true), null)
    }
    fun createView(ctx: Context, state: BrowserPage, child: Boolean): WebView {
      val navigation=BrowserNavigationPermit()
      val inputGate=CaptureBrowserInputGate()
      var generatedTouch=false
      fun realGesture(gesture:Boolean)=gesture&&!inputGate.suppressNavigationGesture()
      val childHandedOff=java.util.concurrent.atomic.AtomicBoolean(false)
      fun browserActive()=isVisible&&BrowserPrivacy.isSessionActive(browserSessionId)&&lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
      fun pendingLensAppHandoff(target: String): Boolean = engineName == "Google" &&
          pendingUpload?.let { it.identity != completedUploadId && it.isUploadForm(it.landingUrl) } == true &&
          DirectUploadPolicy.googleLensAppHandoff(target)
      fun explainWebUpload() {
          main?.let { googleAutomations[it]?.needsAttention(GoogleDirectUploadProtocol.Reason.PAGE_UNAVAILABLE) }
          page.error = "Google needs attention. Use its upload control to continue in this window."
          page.progress = 100
          if (child) closePopup()
      }
      fun openResult(target:String){
        if(!browserActive()||popup!=null)return
        main?.let{source->source.clearFocus();(ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.hideSoftInputFromWindow(source.windowToken,0)}
        val panelHeight=main?.height?:0
        if (chatSessionId != null) main?.let { scaleOwners[it]?.documentStarted(); it.loadUrl(target) }
        else SearchSupport.resultBrowser(ctx,target,panelHeight)
      }
      // Allocate before WebView construction; overridden constructor callbacks must not read subclass fields.
      val scaleTrace = if (BuildConfig.DEBUG && clearChrome && engineName == "Google" && !child) BrowserScaleTrace() else null
      val nativeScale = if (clearChrome && engineName == "Google" && !child) BrowserScaleOwner(
          eligibility = { web -> BrowserScaleContinuity.Eligibility(
              visible = isVisible && web.isAttachedToWindow && web.isShown,
              resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
              privacyActive = BrowserPrivacy.isSessionActive(browserSessionId) && !released.contains(web),
              mainDocument = web === main && web in googleReady,
              popupFree = popup == null && expandedView == null,
              preparationIdle = googleUploadState !in setOf(GoogleDirectUploadAutomation.State.PREPARING, GoogleDirectUploadAutomation.State.UPLOADING),
              chooserIdle = fileCallback == null && fileOwner == null && pickerRequestId == null && cropChoice == null,
          ) },
          trace = { web, event, old, current -> scaleTrace?.correction(web, event, old, current) },
          rendererTrace = { web, event, observation -> scaleTrace?.renderer(web, event, observation) },
      ) else null
      return object : WebView(ctx) {
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            nativeScale?.sizeStarting(this, width, height)
            scaleTrace?.record(this, BrowserScaleTrace.Event.ATTACHED)
        }
        override fun onDetachedFromWindow() {
            nativeScale?.cancel()
            super.onDetachedFromWindow()
        }
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            nativeScale?.sizeStarting(this, w, h)
            scaleTrace?.record(this, BrowserScaleTrace.Event.SIZE_BEFORE, w, h, oldWidth = oldw, oldHeight = oldh)
            super.onSizeChanged(w, h, oldw, oldh)
            scaleTrace?.record(this, BrowserScaleTrace.Event.SIZE_AFTER, w, h, oldWidth = oldw, oldHeight = oldh)
            nativeScale?.sizeFinished(this)
        }
        override fun onConfigurationChanged(newConfig: Configuration) {
            nativeScale?.configurationStarting(this)
            scaleTrace?.record(this, BrowserScaleTrace.Event.CONFIG_BEFORE,
                incomingDensity = newConfig.densityDpi, incomingWidthDp = newConfig.screenWidthDp)
            super.onConfigurationChanged(newConfig)
            scaleTrace?.record(this, BrowserScaleTrace.Event.CONFIG_AFTER,
                incomingDensity = newConfig.densityDpi, incomingWidthDp = newConfig.screenWidthDp)
        }
        private var downX=0f;private var downY=0f;private var tap=false
        private val slop get()=android.view.ViewConfiguration.get(context).scaledTouchSlop
        private var nativeProvider: android.view.accessibility.AccessibilityNodeProvider? = null
        private var gatedProvider: android.view.accessibility.AccessibilityNodeProvider? = null
        override fun onCreateInputConnection(info: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection? =
            if (clearChrome && !inputGate.permitted) null else super.onCreateInputConnection(info)
        override fun onCheckIsTextEditor(): Boolean = (!clearChrome || inputGate.permitted) && super.onCheckIsTextEditor()
        override fun getAccessibilityNodeProvider(): android.view.accessibility.AccessibilityNodeProvider? {
            val provider = super.getAccessibilityNodeProvider() ?: return null
            val owner = this
            if (!clearChrome) return provider
            if (nativeProvider !== provider) {
                nativeProvider = provider
                gatedProvider = object : android.view.accessibility.AccessibilityNodeProvider() {
                    override fun createAccessibilityNodeInfo(id: Int) = provider.createAccessibilityNodeInfo(id)
                    override fun findAccessibilityNodeInfosByText(text: String, id: Int) = provider.findAccessibilityNodeInfosByText(text, id)
                    override fun findFocus(focus: Int) = provider.findFocus(focus)
                    override fun addExtraDataToAccessibilityNodeInfo(id: Int, info: android.view.accessibility.AccessibilityNodeInfo, key: String, args: android.os.Bundle?) =
                        provider.addExtraDataToAccessibilityNodeInfo(id, info, key, args)
                    override fun performAction(id: Int, action: Int, args: android.os.Bundle?): Boolean {
                        if (browserActive() && action in setOf(16, 1, 2097152)) { googleAutomations[owner]?.suspend(); nativeScale?.cancel(); inputGate.userInput() } // CLICK, FOCUS, SET_TEXT; passive reading is excluded.
                        return provider.performAction(id, action, args)
                    }
                }
            }
            return gatedProvider
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when(event.actionMasked){
                MotionEvent.ACTION_DOWN->{downX=event.x;downY=event.y;tap=!generatedTouch;navigation.clear();if(!generatedTouch&&browserActive()){googleAutomations[this]?.suspend();nativeScale?.userDown();inputGate.userInput();if(!child)preferAll=false}}
                MotionEvent.ACTION_POINTER_DOWN->{if(!generatedTouch&&browserActive()&&event.pointerCount>=2)nativeScale?.userPinch()}
                MotionEvent.ACTION_MOVE->{if(kotlin.math.abs(event.x-downX)>slop||kotlin.math.abs(event.y-downY)>slop)tap=false}
                MotionEvent.ACTION_UP->{if(!generatedTouch)nativeScale?.userFinished(false);if(tap&&event.eventTime-event.downTime<android.view.ViewConfiguration.getLongPressTimeout()&&browserActive())navigation.arm();tap=false}
                MotionEvent.ACTION_CANCEL->{if(!generatedTouch)nativeScale?.userFinished(true);tap=false}
            }
            when(event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
            }
            val accepted = super.onTouchEvent(event)
            if (generatedTouch) com.plasticbuild.ripple.BraveCaptureTouchTrace.handled(this, event, accepted)
            return accepted
        }
        override fun onKeyUp(keyCode:Int,event:android.view.KeyEvent):Boolean{
            if(browserActive()&&!generatedTouch&&(event.isPrintingKey||keyCode in setOf(66,23,61,19,20,21,22))){googleAutomations[this]?.suspend();nativeScale?.cancel();inputGate.userInput()}
            if(keyCode in setOf(android.view.KeyEvent.KEYCODE_ENTER,android.view.KeyEvent.KEYCODE_DPAD_CENTER)&&browserActive()){navigation.arm();if(!child)preferAll=false}
            return super.onKeyUp(keyCode,event)
        }
        override fun performAccessibilityAction(action:Int,arguments:android.os.Bundle?):Boolean{
            if(action in setOf(16,1,2097152)&&browserActive()&&!generatedTouch){googleAutomations[this]?.suspend();nativeScale?.cancel();inputGate.userInput()}
            if(action==android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK&&browserActive()){navigation.arm();if(!child)preferAll=false}
            return super.performAccessibilityAction(action,arguments)
        }
    }.apply {
        // Chromium forces a zero CSS layout height for WRAP_CONTENT even when Compose measures
        // this fillMaxSize view at a nonzero size. Preserve the bounded native viewport explicitly.
        layoutParams = android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        inputGates[this] = inputGate
        if (nativeScale != null) { scaleOwners[this] = nativeScale; nativeScale.bind(this) }
        if (scaleTrace != null) scaleTraces[this] = scaleTrace
        generatedTouches[this] = { x, y ->
            inputGate.automatedInput(); navigation.clear()
            generatedTouch = true
            val down = android.os.SystemClock.uptimeMillis()
            val properties = arrayOf(MotionEvent.PointerProperties().apply { id=0;toolType=MotionEvent.TOOL_TYPE_FINGER })
            val coordinates = arrayOf(MotionEvent.PointerCoords().apply { this.x=x;this.y=y;pressure=1f;size=1f })
            var accepted = true
            try {
                for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, 1, properties, coordinates,
                        0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try {
                        val delivered = dispatchTouchEvent(event)
                        com.plasticbuild.ripple.BraveCaptureTouchTrace.dispatched(this, event, delivered)
                        accepted = delivered && accepted
                    } finally { event.recycle() }
                }
            } finally { generatedTouch=false }
            accepted
        }
        if (!BrowserPrivacy.attach(this, browserSessionId) {
            privacyError = BrowserPrivacy.retirementMessage(browserSessionId)
            release(this@apply)
        }) {
            privacyError = BrowserPrivacy.unavailableReason(browserSessionId) ?: BrowserPrivacy.BLOCKED_MESSAGE
            return@apply
        }
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.builtInZoomControls = true; settings.displayZoomControls = false
        // Desktop UA is needed for Google's web file control, but its 980px overview makes small panels unreadable.
        // Keep one UA for the complete upload/result lifetime; resize only relayouts, never reloads or reposts.
        settings.useWideViewPort = !(clearChrome && engineName == "Google")
        settings.loadWithOverviewMode = !(clearChrome && engineName == "Google")
        // Destinations keep new-window links in this panel's ordinary history.
        settings.setSupportMultipleWindows(!child&&engineName!="Linked page")
        settings.javaScriptCanOpenWindowsAutomatically = false
        GuardClient.configure(this)
        webViewClient = object : GuardClient() {
            override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) {
                super.onScaleChanged(view, oldScale, newScale)
                if (!released.contains(view) && BrowserPrivacy.isSessionActive(browserSessionId))
                    scaleTrace?.changed(view, oldScale, newScale)
                nativeScale?.changed(view, oldScale, newScale)
            }
            override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest):WebResourceResponse? {
                if (!BrowserPrivacy.allowRequest(view) || BrowserPrivacy.blockTelemetry(view.context, request.url.toString())) return BrowserPrivacy.blockedResponse()
                if(!request.isForMainFrame) {
                    if (engineName == "Google" && !child && view === main && !released.contains(view) &&
                        BrowserPrivacy.isSessionActive(browserSessionId)) {
                        val owner = state.documentErrors.requestOwner()
                        googleHttpObserver.requestStarted(owner.first, owner.second, request.url.toString(), request.method)
                    }
                    return super.shouldInterceptRequest(view,request)
                }
                nativeScale?.navigationRequested()
                if (chatSessionId != null) {
                    state.documentErrors.requested(request.url.toString())
                    return super.shouldInterceptRequest(view, request)
                }
                // Some scripted navigations bypass shouldOverrideUrlLoading. Retain
                // the provider document and post the child creation to the UI thread.
                val destination=SearchLinkRouting.browserDestination(request.url.toString())
                if (pendingLensAppHandoff(destination)) {
                    view.post { if (!released.contains(view) && browserActive()) explainWebUpload() }
                    return WebResourceResponse("text/plain","UTF-8",204,"No Content",emptyMap(),java.io.ByteArrayInputStream(byteArrayOf()))
                }
                if(child&&SearchLinkRouting.opensResult(engineName,destination)){
                    view.post{
                        if(!released.contains(view)&&browserActive()&&childHandedOff.compareAndSet(false,true)){
                            SearchSupport.resultBrowser(ctx,destination,main?.height?:0)
                            if(popup===view)closePopup()
                        }
                    }
                    return WebResourceResponse("text/plain","UTF-8",204,"No Content",emptyMap(),java.io.ByteArrayInputStream(byteArrayOf()))
                }
                if(!child&&SearchLinkRouting.opensResult(engineName,destination)){
                    view.post {
                        if(!released.contains(view)){
                            val target=destination
                            val action=SearchLinkRouting.action(engineName,target,true,browserActive(),realGesture(request.hasGesture()),navigation.available(),request.method)
                            if(action==SearchLinkRouting.Action.OPEN_RESULT&&navigation.claim(target,realGesture(request.hasGesture()))){
                                view.stopLoading();openResult(target)
                            }else if(action==SearchLinkRouting.Action.BLOCK){state.progress=100;state.error="Tap the link again to open it, or use Open in default browser for forms."}
                        }
                    }
                    // A no-content navigation leaves the current search document in place.
                    return WebResourceResponse("text/plain","UTF-8",204,"No Content",emptyMap(),java.io.ByteArrayInputStream(byteArrayOf()))
                }
                // Record the new attempt before Chromium can report its HTTP status.
                // This is thread-safe and does not mutate Compose state on the IO thread.
                state.documentErrors.requested(request.url.toString())
                return super.shouldInterceptRequest(view,request)
            }
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return
                if (fileOwner === view) cancelFileChoice()
                val document = state.documentErrors.started(url, view.url) ?: return
                state.applyDocument(document); state.update(view)
                nativeScale?.documentStarted()
                scaleTrace?.document(view)
                inputGate.documentStarted(); googleReady.remove(view); googleAutomations[view]?.documentChanged(); suppressUnrequestedKeyboard(view)
                BrowserPrivacy.cookies(view).setAcceptThirdPartyCookies(view, false)
                style(view)
            }
            override fun onPageCommitVisible(view: WebView, url: String?) { if (!released.contains(view) && BrowserPrivacy.isSessionActive(browserSessionId)) { state.update(view); style(view); if (url == view.url) { googleReady.add(view); googleAutomations[view]?.documentCommitted(); nativeScale?.documentReady(view) } } }
            override fun onPageFinished(view: WebView, url: String?) { if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return; state.documentErrors.finished(url); state.update(view); style(view); suppressUnrequestedKeyboard(view); if (url == view.url) { googleReady.add(view); googleAutomations[view]?.documentCommitted(); nativeScale?.documentReady(view) };if(!child&&engineName=="Google"&&preferAll&&GoogleAllEntry.isGoogleResult(url))view.evaluateJavascript(GoogleAllEntry.script,null) }
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return
                if (!isReload && url == view.url) state.documentErrors.sameDocumentHistory(url)
                state.update(view)
                if (pendingUpload?.identity == completedUploadId && completedUploadId != null) style(view)
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return true
                if (view === main) {
                    closePopup()
                    recoveryUrl = state.url.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    rendererFailed = true; main = null; state.progress = 100
                    state.error = "The page stopped responding. Tap Retry to reopen it."
                }
                if (view === popup) closePopup()
                release(view)
                return true
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && !released.contains(view) && BrowserPrivacy.isSessionActive(browserSessionId)) {
                    val failed = state.documentErrors.failed(request.url.toString(), BrowserFailure.message(error.errorCode),
                        visibleUrl = view.url, redirect = request.isRedirect)
                    failed?.let { state.applyDocument(it); googleAutomations[view]?.needsAttention(GoogleDirectUploadProtocol.Reason.NETWORK_ERROR) }
                    val policy = BrowserPrivacy.recoveryFor(view)
                    val retry = policy?.failed(request.url.toString(), error.errorCode,
                        currentAllowAutomaticPageRetry && BrowserPrivacySettings.automaticAdBlockRetry(context))
                    if (failed != null && retry != null) view.post {
                        if (!released.contains(view) && browserActive() && view.url == retry.url &&
                            state.documentErrors.ownsFailure(failed) && currentAllowAutomaticPageRetry && BrowserPrivacySettings.automaticAdBlockRetry(context) && policy.claim(retry)) {
                            adBlockNotice = BrowserAdBlockRecovery.NOTICE
                            state.expectDocument(retry.url)
                            nativeScale?.documentStarted()
                            pacedNavigation(view) { view.reload() }
                        }
                    }
                }
            }
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return
                val failedUrl = request.url.toString()
                if (!request.isForMainFrame) {
                    // WebView reports real fetch/XHR errors here; no request interception or JS wrapping.
                    val pageUrl = view.url
                    val owner = state.documentErrors.documentToken()
                    if (engineName == "Google" && !child && view === main && currentGoogleHttpFailure != null &&
                        GoogleWebsitePagePolicy.httpFailureApplies(pageUrl, failedUrl, false, response.statusCode)) {
                        val status = response.statusCode
                        val retryAfter = response.responseHeaders.orEmpty().entries.firstOrNull { it.key.equals("Retry-After", true) }?.value
                        val event = googleHttpObserver.observe(response, pageUrl, failedUrl, false, status, retryAfter, owner, request.method)?.event ?: return
                        view.post {
                            if (!released.contains(view) && view === main && BrowserPrivacy.isSessionActive(browserSessionId) &&
                                view.url == pageUrl && state.documentErrors.ownsDocument(owner, pageUrl)) {
                                googleProviderHold = true
                                googleAutomations[view]?.needsAttention(GoogleDirectUploadProtocol.Reason.HTTP_ERROR)
                                currentGoogleHttpFailure?.invoke(status, retryAfter, event)
                            }
                        }
                    }
                    return
                }
                // Let verification and sign-in pages handle their own status/controls.
                if (SearchPageStyle.isChallenge(failedUrl) || response.statusCode in setOf(401, 403)) {
                    googleAutomations[view]?.needsAttention(if (SearchPageStyle.isChallenge(failedUrl))
                        GoogleDirectUploadProtocol.Reason.VERIFICATION else GoogleDirectUploadProtocol.Reason.HTTP_ERROR)
                    return
                }
                val source = currentStartUrl
                val imageFailure = !child && engineName == "Google" &&
                    GoogleImageRoute.isImageFailure(source, failedUrl, request.method, response.statusCode)
                val message = if (imageFailure) "Google couldn't reopen this image search. Retry or upload the selected area directly."
                    else BrowserFailure.httpMessage(response.statusCode)
                val document = state.documentErrors.failed(failedUrl, message, imageFailure, view.url, request.isRedirect) ?: return
                if (engineName == "Google" && !child && view === main && response.statusCode in setOf(429, 503) &&
                    currentGoogleHttpFailure != null && GoogleWebsitePagePolicy.retryAfterApplies(failedUrl)) {
                    googleProviderHold = true
                    val status = response.statusCode
                    val retryAfter = response.responseHeaders.orEmpty().entries.firstOrNull { it.key.equals("Retry-After", true) }?.value
                    val event = googleHttpObserver.observe(response, view.url, failedUrl, true, status, retryAfter)?.event ?: return
                    googleAutomations[view]?.needsAttention(GoogleDirectUploadProtocol.Reason.HTTP_ERROR)
                    // The same main-document failure must still own this view when the closed callback runs.
                    view.post {
                        if (!released.contains(view) && view === main && BrowserPrivacy.isSessionActive(browserSessionId) &&
                            state.documentErrors.ownsFailure(document)) currentGoogleHttpFailure?.invoke(status, retryAfter, event)
                    }
                    return
                }
                state.applyDocument(document); googleAutomations[view]?.needsAttention(GoogleDirectUploadProtocol.Reason.HTTP_ERROR)
                val alternate = if (imageFailure) imageRecovery.fallback(source, failedUrl, request.method, response.statusCode) else null
                if (alternate != null) view.post {
                    // A queued response must not replace a newer crop or a navigation chosen by the user.
                    if (!released.contains(view) && view === main && currentStartUrl == source &&
                        view.url == failedUrl && state.documentErrors.ownsFailure(document)) {
                        state.expectDocument(alternate)
                        nativeScale?.documentStarted()
                        view.stopLoading()
                        pacedNavigation(view) { view.loadUrl(alternate) }
                    }
                }
            }
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // Certificate rejection is unconditional, including stale/subresource callbacks.
                handler.cancel()
                if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return
                error.url?.takeIf { it.isNotBlank() }?.let { failedUrl ->
                    state.documentErrors.failed(failedUrl,
                        "This page's secure connection could not be verified.", visibleUrl = view.url)
                        ?.let(state::applyDocument)
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame) nativeScale?.cancel()
                val uri = request.url
                if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return true
                if (BrowserPrivacy.blockTelemetry(view.context, uri.toString())) return true
                if (engineName == "Google" && submitGoogleQuery != null) {
                    val next = GoogleQueryNavigation.newTextQuery(view.url, uri.toString(), request.isForMainFrame,
                        request.method, realGesture(request.hasGesture()), request.isRedirect)
                    if (next != null) { if (currentGoogleNavigation?.invoke() != false) submitGoogleQuery?.invoke(next); return true }
                }
                if (request.isForMainFrame && realGesture(request.hasGesture())) {
                    adBlockNotice = null
                    BrowserPrivacy.beginDocument(view, uri.toString())
                }
                val target=SearchLinkRouting.browserDestination(uri.toString())
                if (chatSessionId != null) {
                    if (!browserActive()) return true
                    if (uri.scheme in setOf("https", "http")) return false
                    if (uri.toString() in setOf("about:blank", "about:srcdoc")) return false
                    if (ghostBrowser) { state.error = BrowserPrivacy.EXTERNAL_MESSAGE; return true }
                }
                if (request.isForMainFrame && pendingLensAppHandoff(target)) {
                    explainWebUpload()
                    return true
                }
                // target=_blank links arrive through a transport WebView. Forward the
                // actual destination to the configured browser and retain the results.
                if(child&&request.isForMainFrame&&SearchLinkRouting.opensResult(engineName,target)){
                    if(browserActive()&&childHandedOff.compareAndSet(false,true))SearchSupport.resultBrowser(ctx,target,main?.height?:0)
                    view.post{if(popup===view)closePopup()}
                    return true
                }
                if(!child&&request.isForMainFrame&&(realGesture(request.hasGesture())||navigation.available())&&GoogleAllEntry.isGoogleResult(target))preferAll=false
                when(SearchLinkRouting.action(engineName,target,request.isForMainFrame,browserActive(),realGesture(request.hasGesture()),navigation.available(),request.method,child)){
                    SearchLinkRouting.Action.OPEN_RESULT -> {
                        if(navigation.claim(target,realGesture(request.hasGesture())))openResult(target)
                        return true
                    }
                    SearchLinkRouting.Action.BLOCK -> {
                        if(isVisible&&realGesture(request.hasGesture())&&!request.method.equals("GET",true))state.error="Use Open in default browser to open this form."
                        return true
                    }
                    SearchLinkRouting.Action.EMBED -> Unit
                }
                if(target!=uri.toString()&&request.isForMainFrame&&(target.startsWith("https://")||target.startsWith("http://"))){view.loadUrl(target);return true}
                if (uri.scheme == "https" || uri.scheme == "http") return false
                if (uri.toString() in setOf("about:blank", "about:srcdoc")) return false
                if (request.isForMainFrame && realGesture(request.hasGesture()) && uri.scheme in setOf("mailto", "tel", "geo", "market")) {
                    try { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
                    catch (_: android.content.ActivityNotFoundException) { Toast.makeText(ctx, "No app can open this link.", Toast.LENGTH_SHORT).show() }
                }
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (!browserActive()) { callback.onCustomViewHidden(); return }
                if (expandedView != null) { callback.onCustomViewHidden(); return }
                nativeScale?.cancel()
                expandedView = view; expandedOwner = this@apply; expandedCallback = callback
            }
            override fun onHideCustomView() { closeExpanded() }
            override fun onProgressChanged(view: WebView, progress: Int) { if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return; state.progress = progress; if(progress==100)state.update(view) }
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                // The approved Ask Brave bridge uses a disposable private browser profile
                // even for an ordinary chat. Its exact one-use media capability is not a
                // Ghost-chat upload. Ordinary private browsing has no such callback.
                currentAutomaticFileChoice?.let { choose ->
                    val selected = if (!child && view === main && browserActive() && fileCallback == null && pickerRequestId == null) choose(view, params) else null
                    callback.onReceiveValue(selected?.let { arrayOf(it) })
                    return true
                }
                if (ghostBrowser) {
                    callback.onReceiveValue(null)
                    Toast.makeText(context, "Ghost keeps photos on this device. Attach a photo in Ripple chat to send a local AI description instead.", Toast.LENGTH_LONG).show()
                    return true
                }
                if (!currentAllowFileUploads) { callback.onReceiveValue(null); return true }
                if (!customWebsiteMediaAllowed()) {
                    callback.onReceiveValue(null)
                    state.error = "Photos stay on this device with Send Local AI description. Use this website for text, or choose an AI agent to describe the selection."
                    return true
                }
                if (!browserActive() || fileCallback != null || pickerRequestId != null) { callback.onReceiveValue(null); return true }
                nativeScale?.cancel()
                val upload = pendingUpload
                val automation = googleAutomations[view]
                if (engineName == "Google" && upload != null && !currentDirectUploadEnabled() && !webInteractionEnabled) {
                    callback.onReceiveValue(null)
                    return true
                }
                if (engineName == "Google" && automation?.active == true) {
                    val selected = if (!child && !params.isCaptureEnabled && view === main && upload != null &&
                        upload.identity != completedUploadId && pendingUpload === upload && submissionAllowed?.invoke(upload) == true &&
                        params.mode in setOf(FileChooserParams.MODE_OPEN, FileChooserParams.MODE_OPEN_MULTIPLE) &&
                        DirectUploadPolicy.acceptsJpeg(params.acceptTypes) && upload.canOffer(view.url, engineName) && automation.claimChooser())
                        upload.consume(view.url, engineName, upload.revision) else null
                    if (selected != null) { completedUploadId = upload!!.identity; automation.supplied() }
                    else automation.needsAttention(GoogleDirectUploadProtocol.Reason.CHOOSER_REFUSED)
                    callback.onReceiveValue(selected?.let { arrayOf(it) })
                    return true
                }
                // Native Google never opens a hidden manual picker for a late/refused automation callback.
                if (engineName == "Google" && upload != null && !webInteractionEnabled) {
                    callback.onReceiveValue(null)
                    return true
                }
                fileRequestId++
                fileCustomConfiguration = com.plasticbuild.ripple.CustomBrowserEngines.configuration(engineName)
                fileCallback = callback; fileOwner = view
                if (!child && upload?.identity != completedUploadId && upload?.canOffer(view.url, engineName) == true &&
                    (!com.plasticbuild.ripple.CustomBrowserEngines.isId(engineName) || submissionAllowed?.invoke(upload) == true) &&
                    !params.isCaptureEnabled && params.mode in setOf(FileChooserParams.MODE_OPEN, FileChooserParams.MODE_OPEN_MULTIPLE) && DirectUploadPolicy.acceptsJpeg(params.acceptTypes)) {
                    cropChoice = upload; fileParams = params
                } else chooseFile(params)
                return true
            }
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!browserActive() || !(realGesture(isUserGesture)||navigation.available()) || child || popup != null) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                navigation.clear()
                val childState = BrowserPage()
                val childView = createView(ctx, childState, true)
                com.plasticbuild.ripple.BrowserPageTimers.setRunning(childView,
                    isVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                nativeScale?.cancel()
                popupPage = childState; popup = childView
                main?.onPause()
                transport.webView = childView; resultMsg.sendToTarget()
                return true
            }
            override fun onCloseWindow(window: WebView) { if (window === popup) closePopup() }
        }
        setDownloadListener(ownedBrowserDownloadListener(this@apply,
            currentOwner = { popup ?: main }, active = ::browserActive,
            released = { released.contains(it) }, open = { SearchSupport.browser(ctx, it) },
            chatSessionId = chatSessionId, blocked = { state.error = it }))
    }
    }
    DisposableEffect(Unit) {
        onDispose {
            closeExpanded(); cancelFileChoice(); main?.let(::release); main = null
            photoPreparation.close()
            ExternalActivityGuard.finish(context, pickerGuardToken); pickerGuardToken = null
        }
    }
    DisposableEffect(popup) {
        val window = popup
        onDispose {
            if (window != null && fileOwner === window) cancelFileChoice()
            window?.let(::release)
        }
    }
    LaunchedEffect(startUrl) { preferAll=!preferGoogleAi;recoveryUrl = null; if (rendererFailed) { rendererFailed = false; page.error = null } }
    LaunchedEffect(directUpload?.identity) { if (cropChoice !== pendingUpload) cancelFileChoice() }
    LaunchedEffect(directUploadEnabled(), directUpload?.identity) {
        if (!currentDirectUploadEnabled()) {
            googleAutomations.values.toList().forEach { it.suspend() }
            cancelFileChoice()
        }
    }
    LaunchedEffect(allowFileUploads) { if (!currentAllowFileUploads) cancelFileChoice() }
    LaunchedEffect(completedUploadId) {
        // A provider may replace its upload form through client-side navigation.
        if (completedUploadId != null && completedUploadId == pendingUpload?.identity)
            main?.takeUnless { released.contains(it) }?.let(::style)
    }
    val keepRunning by rememberUpdatedState(keepRunningWhilePaused)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            val views = listOfNotNull(main, popup)
            if (event == Lifecycle.Event.ON_PAUSE) {
                // Native interaction, uploads and Google automation always stop with the foreground.
                scaleOwners.values.forEach { it.cancel() }; googleAutomations.values.forEach { it.suspend() }
                views.forEach { view -> com.plasticbuild.ripple.BrowserPageTimers.setRunning(view,
                    view === main && popup == null && keepRunning?.invoke() == true) }
            }
            if (event == Lifecycle.Event.ON_RESUME) views.forEach { view ->
                com.plasticbuild.ripple.BrowserPageTimers.setRunning(view, isVisible && view === (popup ?: main))
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // A retained provider page already has its stylesheet and mutation observer.
    // Changing the visible child must not strip and rebuild its theme on return.
    LaunchedEffect(configuration.uiMode, accent, LocalAppearance.current, LocalInterfaceTheme.current) {
        listOfNotNull(main, popup).forEach(::style)
    }
    LaunchedEffect(visible, main, popup, expandedView) {
        if (!visible) { scaleOwners.values.forEach { it.cancel() }; cancelFileChoice(); googleAutomations.values.forEach { it.suspend() } }
        if (popup != null || expandedView != null) main?.let { scaleOwners[it]?.cancel(); googleAutomations[it]?.suspend() }
        if (visible && popup == null && expandedView == null) main?.let(::startGoogleAutomation)
        listOfNotNull(main, popup).forEach { view ->
            com.plasticbuild.ripple.BrowserPageTimers.setRunning(view, visible && view === (popup ?: main) &&
                (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || popup == null && keepRunning?.invoke() == true))
        }
    }
    fun previousDocument(view: WebView, state: BrowserPage) {
        if (released.contains(view) || !BrowserPrivacy.isSessionActive(browserSessionId)) return
        val history = view.copyBackForwardList()
        val url = history.getItemAtIndex(history.currentIndex - 1)?.url
        state.expectDocument(url)
        adBlockNotice = null
        BrowserPrivacy.beginDocument(view, url)
        scaleOwners[view]?.documentStarted()
        view.goBack()
    }
    BackHandler(enabled=visible&&returnToSource!=null&&popup==null&&expandedView==null){
        if(main?.canGoBack()==true)main?.let { previousDocument(it, page) } else returnToSource?.invoke()
    }
    BackHandler(enabled = visible && popup != null) {
        popup?.let { if (it.canGoBack()) previousDocument(it, popupPage ?: page) else closePopup() }
    }
    BackHandler(enabled = visible && expandedView != null) { closeExpanded() }
    val active = popup ?: main
    val activePage = popupPage ?: page
    val canGoBack = activePage.back || popup != null || returnToSource != null
    fun goBack() { if (!BrowserPrivacy.isSessionActive(browserSessionId)) return; if (active?.canGoBack()==true) previousDocument(active, activePage) else if (popup!=null) closePopup() else returnToSource?.invoke() }
    fun currentPageUrl(): String = active?.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        ?:activePage.url.takeIf { it.startsWith("https://") || it.startsWith("http://") }?:startUrl
    fun portablePageUrl(): String = if(engineName=="Google"&&popup==null)GoogleBrowserHandoff.portableUrl(startUrl,currentPageUrl()) else currentPageUrl()
    fun externalAction(action: () -> Unit) {
        if (!isVisible || !BrowserPrivacy.isSessionActive(browserSessionId) || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (ghostBrowser) Toast.makeText(context, BrowserPrivacy.EXTERNAL_MESSAGE, Toast.LENGTH_SHORT).show()
        else action()
    }
    cropChoice?.let { choice -> DirectUploadDialog(engineName,
        onUseSelection = {
            val view = fileOwner
            val callback = fileCallback
            val selected = if (currentAllowFileUploads && choice === pendingUpload && isVisible && customFileRequestCurrent() && BrowserPrivacy.isSessionActive(browserSessionId) &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && view === main && view != null && !released.contains(view))
                choice.takeIf { (submissionAllowed == null && !com.plasticbuild.ripple.CustomBrowserEngines.isId(engineName)) || submissionAllowed?.invoke(it) == true }?.consume(view?.url, engineName) else null
            fileCallback = null; fileOwner = null; fileParams = null; cropChoice = null
            if (selected != null) completedUploadId = choice.identity
            callback?.onReceiveValue(selected?.let { arrayOf(it) })
            if (selected == null) Toast.makeText(context, "That selection expired or the page changed. Select the area again.", Toast.LENGTH_SHORT).show()
        }, onChooseFile = { fileParams?.let(::chooseFile) ?: cancelFileChoice() }, onCancel = ::cancelFileChoice
    ) }
    Column(modifier.background(Color(ThemeSupport.copyGlass(context)).copy(alpha=if(visible&&!clearChrome).24f else 0f)).imePadding()) {
        if (visible) {
            if (expandedView != null) TextButton(onClick = ::closeExpanded) { Text("Close expanded view", color = text) }
            if (popup == null && expandedView == null && pendingUpload?.let {
                it.identity != completedUploadId && it.isUploadForm(activePage.url.ifBlank { startUrl })
            } == true && googleUploadState !in setOf(GoogleDirectUploadAutomation.State.PREPARING, GoogleDirectUploadAutomation.State.UPLOADING)) Text(if (engineName == AskBraveBrowser.NAME) "Tap Add image in Brave AI, then choose Use selected area. Add your question and send it in Brave." else if (com.plasticbuild.ripple.CustomBrowserEngines.isId(engineName)) "Use ${com.plasticbuild.ripple.EngineSupport.label(engineName)}’s image upload control, then choose Use selected area. Websites without an image upload control support text search only." else "Use Google’s upload control to continue with the selected area.",
                color = text, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp))
            if (popup == null && expandedView == null && googleUploadState == GoogleDirectUploadAutomation.State.ATTENTION &&
                completedUploadId != null && completedUploadId == pendingUpload?.identity) Text("Continue in Google’s page to view or finish this search.",
                color = text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp))
            adBlockNotice?.let { Text(it, color = text, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) }
            if (activePage.progress in 1..99) LinearProgressIndicator(progress = { activePage.progress / 100f }, Modifier.fillMaxWidth().height(2.dp), color = accent, trackColor = Color.Transparent)
            activePage.error?.let { error ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    Text(error, color = text, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = ::reload) { Text("Retry", color = accent) }
                        if (popup == null && page.imageSearchUnavailable && uploadAfterFailure != null)
                            TextButton(onClick = { uploadAfterFailure?.invoke() }) { Text("Upload image directly", color = accent) }
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (!rendererFailed) AndroidView(factory = { ctx ->
                createView(ctx, page, false).also { view ->
                    main = view; onCreated(view); generatedTouches[view]?.let { onAutomationReady?.invoke(view, it) }; view.tag = startUrl to directUpload?.identity
                    if (privacyError == null) loadSource(view, recoveryUrl ?: startUrl)
                    com.plasticbuild.ripple.BrowserPageTimers.setRunning(view, privacyError == null && visible &&
                        (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || keepRunning?.invoke() == true))
                }
            }, modifier = Modifier.fillMaxSize(), update = { view ->
                if (!visible || popup != null || expandedView != null) scaleOwners[view]?.cancel()
                view.visibility = if (visible && popup == null) View.VISIBLE else View.INVISIBLE
                view.isFocusable = webInteractionEnabled; view.isFocusableInTouchMode = webInteractionEnabled
                if (!webInteractionEnabled) view.clearFocus()
                view.importantForAccessibility = if (!webInteractionEnabled || googleUploadState in setOf(GoogleDirectUploadAutomation.State.PREPARING, GoogleDirectUploadAutomation.State.UPLOADING)) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                val key = startUrl to directUpload?.identity
                if (privacyError == null && BrowserPrivacy.isSessionActive(browserSessionId) && view.tag != key) { cancelFileChoice(); closeExpanded(); closePopup(); view.tag = key; loadSource(view, startUrl) }
            })
            val automaticSearch = googleUploadState in setOf(GoogleDirectUploadAutomation.State.PREPARING, GoogleDirectUploadAutomation.State.UPLOADING)
            if (automaticSearch && visible && popup == null && expandedView == null) Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
                .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                CircularProgressIndicator(color=accent)
                Text(if (googleUploadState == GoogleDirectUploadAutomation.State.UPLOADING) "Searching selected area…" else "Preparing Google image search…",
                    Modifier.padding(16.dp), color=text)
            }
            popup?.let { child -> key(child) {
                AndroidView(factory = { child }, modifier = Modifier.fillMaxSize(), update = { it.visibility = if (visible) View.VISIBLE else View.INVISIBLE; it.isFocusable = webInteractionEnabled; it.isFocusableInTouchMode = webInteractionEnabled; it.importantForAccessibility = if (webInteractionEnabled) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS; if (!webInteractionEnabled) it.clearFocus() })
            } }
            expandedView?.let { expanded -> key(expanded) {
                AndroidView(factory = { expanded }, modifier = Modifier.fillMaxSize(), update = { it.visibility = if (visible) View.VISIBLE else View.INVISIBLE; it.isFocusable = webInteractionEnabled; it.isFocusableInTouchMode = webInteractionEnabled; it.importantForAccessibility = if (webInteractionEnabled) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS; if (!webInteractionEnabled) it.clearFocus() })
            } }
        }
        // Reserve real layout space: Google's fixed AI composer must end above these controls.
        if (visible && expandedView == null) Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal=16.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            IconButton(
                onClick = ::goBack, enabled=canGoBack,
                modifier = Modifier.size(40.dp).glass(20.dp,clearAssistantSurface=clearChrome)
            ) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"Back to previous page",tint=if(canGoBack)text else text.copy(alpha=.35f)) }
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = { externalAction { SearchSupport.share(context,portablePageUrl(),active?.title) } },
                modifier = Modifier.size(40.dp).glass(20.dp,clearAssistantSurface=clearChrome)
            ) { Icon(Icons.Default.Share,"Share page",tint=text) }
            IconButton(
                onClick = { externalAction { SearchSupport.browser(context,portablePageUrl()) } },
                modifier = Modifier.size(40.dp).glass(20.dp,clearAssistantSurface=clearChrome)
            ) { Icon(Icons.AutoMirrored.Filled.OpenInNew,if (chatSessionId != null) "Open in external browser" else "Open in default browser",tint=text) }
            IconButton(onClick = ::reload, modifier = Modifier.size(40.dp).glass(20.dp,clearAssistantSurface=clearChrome)) {
                Icon(Icons.Default.Refresh, "Reload page", tint = text)
            }

        }
    }
}

/**
 * Pure one-shot scale decision policy; native ownership remains with its adapter.
 * No View, clock, callback registration, zoom, navigation, network, or content authority.
 * The caller supplies real current-owner geometry and actual onScaleChanged values;
 * an asynchronous WebView.scale getter must never be passed as a callback.
 */
internal class BrowserScaleContinuity {
    data class Owner(val viewGeneration: Long, val documentGeneration: Long)
    data class Viewport(val width: Int, val height: Int, val dpi: Int) {
        fun valid() = width in 1..32768 && height in 1..32768 && dpi in 1..10000
    }
    data class Eligibility(
        val visible: Boolean = false,
        val resumed: Boolean = false,
        val privacyActive: Boolean = false,
        val mainDocument: Boolean = false,
        val popupFree: Boolean = false,
        val preparationIdle: Boolean = false,
        val chooserIdle: Boolean = false,
    ) {
        fun allowed() = visible && resumed && privacyActive && mainDocument &&
            popupFree && preparationIdle && chooserIdle
    }
    data class Settlement(val owner: Owner, val revision: Long, val inputEpoch: Long)
    data class Pinch(val owner: Owner, val inputEpoch: Long, val afterCallback: Long)
    data class Adjustment(val factor: Float, val targetScale: Double, val usedSameDensityOldCallbackSeed: Boolean)

    /** Independent renderer presentation numbers. They are NOT an onScaleChanged callback. */
    data class RendererObservation(val cssWidth: Double, val devicePixelRatio: Double, val visualScale: Double) {
        val pixelsPerCssPixel: Double get() = devicePixelRatio * visualScale
        fun coherentWith(native: Viewport): Boolean = native.valid() &&
            cssWidth.isFinite() && cssWidth > 0.0 && cssWidth <= 1_000_000.0 &&
            devicePixelRatio.isFinite() && devicePixelRatio > 0.0 && devicePixelRatio <= 1000.0 &&
            visualScale.isFinite() && visualScale > 0.0 && visualScale <= 1000.0 &&
            pixelsPerCssPixel.isFinite() && pixelsPerCssPixel > 0.0 && pixelsPerCssPixel <= 1000.0 &&
            kotlin.math.abs(cssWidth * pixelsPerCssPixel - native.width) <= 2.0
        fun agreesWith(other: RendererObservation): Boolean =
            close(devicePixelRatio, other.devicePixelRatio) && close(visualScale, other.visualScale) &&
                kotlin.math.abs(cssWidth - other.cssWidth) * maxOf(pixelsPerCssPixel, other.pixelsPerCssPixel) <= 1.0
        private fun close(a: Double, b: Double) = kotlin.math.abs(a - b) <= maxOf(a, b) * .000001
    }
    data class RendererContext(val nativeGeneration: Long, val navigationEpoch: Long, val deadlineUptime: Long)
    enum class RendererPurpose { WIDTH, INITIAL_PREFERENCE, GENUINE_PINCH, RENDERER_INITIAL }
    enum class PreferenceSource { ACTUAL_CALLBACK_INITIAL, ACTUAL_CALLBACK_OLD_WIDTH, ACTUAL_GENUINE_PINCH, RENDERER_INITIAL }
    class RendererAttempt internal constructor(
        internal val owner: Owner, internal val revision: Long, internal val inputEpoch: Long,
        internal val callbackSequence: Long, internal val viewport: Viewport,
        internal val context: RendererContext, internal val purpose: RendererPurpose,
        internal val settlement: Settlement?, internal val targetNormalized: Double?,
        internal val actualPreferenceScale: Double?, internal val usedOldSeed: Boolean,
    )
    data class RendererDecision(val adjustment: Adjustment?, val preferenceAccepted: Boolean,
        val preferenceSource: PreferenceSource? = null)

    private data class Sample(val scale: Double, val viewport: Viewport, val revision: Long, val sequence: Long)
    // The observation remains tagged with its ORIGINAL geometry/revision/sequence.
    // Only this exact still-owned width transaction may retarget its native height fence.
    private data class HeightCarry(val observed: Sample, val acceptedRevision: Long)
    private data class Pending(
        val ticket: Settlement,
        val before: Viewport,
        val after: Viewport,
        val normalizedTarget: Double?,
        val sameDensityOldCallbackSeed: Double? = null,
        val sameDensityCallback: Sample? = null,
        val heightCarry: HeightCarry? = null,
        val rendererAttempted: Boolean = false,
    )

    private var owner: Owner? = null
    private var viewport: Viewport? = null
    private var preferredNormalizedZoom: Double? = null
    private var sample: Sample? = null
    private var pending: Pending? = null
    private var pinch: Pinch? = null
    private var revision = 0L
    private var inputEpoch = 0L
    private var callbackSequence = 0L
    private var densityTransitionSeen = false
    private var rendererAttempt: RendererAttempt? = null
    private var initialRendererAttempted = false
    private var pinchRendererAttempted = false
    // Corroboration only: layout page zoom is assumed unchanged. A changed ratio
    // refuses work rather than guessing a new renderer/native density relationship.
    private var acceptedDprPerDpi: Double? = null
    private var preferredSource: PreferenceSource? = null
    private var initialWindow: RendererInitialWindow? = null
    private var initialWindowCreated = false

    fun beginDocument(currentOwner: Owner, currentViewport: Viewport): Boolean {
        release()
        if (currentOwner.viewGeneration <= 0 || currentOwner.documentGeneration <= 0 || !currentViewport.valid()) return false
        owner = currentOwner
        viewport = currentViewport
        return true
    }

    fun release() {
        owner = null
        viewport = null
        preferredNormalizedZoom = null
        sample = null
        pending = null
        pinch = null
        revision = 0L
        inputEpoch = 0L
        callbackSequence = 0L
        densityTransitionSeen = false
        rendererAttempt = null
        initialRendererAttempted = false
        pinchRendererAttempted = false
        acceptedDprPerDpi = null
        preferredSource = null
        initialWindow = null
        initialWindowCreated = false
    }

    /** Called from a genuine native user event, never from the generated upload touch. */
    fun genuineInput(currentOwner: Owner) {
        if (owner != currentOwner) return
        if (inputEpoch == Long.MAX_VALUE) { release(); return }
        inputEpoch++
        pending = null
        pinch = null
        sample = null // A pre-input callback cannot seed a later initial preference.
        rendererAttempt = null
        initialWindow = null
    }

    fun genuinePinchStarted(currentOwner: Owner): Pinch? {
        genuineInput(currentOwner)
        if (owner != currentOwner) return null
        pinchRendererAttempted = false
        return Pinch(currentOwner, inputEpoch, callbackSequence).also { pinch = it }
    }

    /**
     * Caller invokes once after this genuine pinch settles. Requires a NEW actual
     * callback for this gesture and unchanged viewport. Missing/stale data skips.
     */
    fun acceptSettledGenuinePinch(ticket: Pinch, eligibility: Eligibility): Boolean {
        if (pinch != ticket || owner != ticket.owner || inputEpoch != ticket.inputEpoch) return false
        pinch = null
        val observed = sample ?: return false
        if (!eligibility.allowed() || observed.sequence <= ticket.afterCallback || observed.revision != revision || observed.viewport != viewport) return false
        preferredNormalizedZoom = observed.scale / observed.viewport.dpi
        return true
    }

    /**
     * A real native callback tagged with its DELIVERY geometry/dpi. Chromium may
     * have queued the Float at an earlier renderer/DPI frame. The legacy consume
     * API below is retained as a reference; shipping uses the stricter renderer API.
     */
    fun observeScaleCallback(currentOwner: Owner, oldScale: Double, newScale: Double, currentViewport: Viewport): Boolean {
        if (owner != currentOwner || viewport != currentViewport || !currentViewport.valid()) return false
        if (!validScale(newScale)) { sample = null; pending = null; return false }
        if (callbackSequence == Long.MAX_VALUE) { release(); return false }
        callbackSequence++
        sample = Sample(newScale, currentViewport, revision, callbackSequence)
        val waiting = pending
        if (waiting != null && waiting.ticket.inputEpoch == inputEpoch && waiting.ticket.revision == revision &&
            waiting.normalizedTarget == null && waiting.sameDensityOldCallbackSeed == null &&
            waiting.before.dpi == currentViewport.dpi && waiting.after == currentViewport && validScale(oldScale)) {
            pending = waiting.copy(sameDensityOldCallbackSeed = oldScale / waiting.before.dpi)
        }
        return true
    }

    /** Optional initial seed after a real callback and native visual settlement.
     * Page commit by itself and getScale are not trusted seeds. Never overwrites
     * an existing preference with programmatic/clamped callback output. */
    fun seedFromSettledObservedCallback(currentOwner: Owner, eligibility: Eligibility): Boolean {
        if (owner != currentOwner || !eligibility.allowed() || preferredNormalizedZoom != null || pending != null || pinch != null) return false
        val observed = sample ?: return false
        if (observed.revision != revision || observed.viewport != viewport) return false
        preferredNormalizedZoom = observed.scale / observed.viewport.dpi
        return true
    }

    /**
     * Returns the sole current settlement ticket. A height-only event cannot
     * originate a correction. A newer geometry supersedes an older ticket;
     * callers schedule bounded visual settlement, not recurring timers.
     */
    fun viewportChanged(currentOwner: Owner, next: Viewport): Settlement? {
        if (owner != currentOwner) return null
        if (!next.valid()) { pending = null; pinch = null; sample = null; rendererAttempt = null; densityTransitionSeen = true; return null }
        val previous = viewport ?: return null
        if (previous == next) return pending?.ticket
        if (previous.dpi != next.dpi) densityTransitionSeen = true
        if (previous.width != next.width || previous.dpi != next.dpi) initialWindow = null
        rendererAttempt = null
        if (revision == Long.MAX_VALUE) { release(); return null }
        // A known target may reuse the last REAL callback only across this exact
        // same-density width event. It cannot establish an initial preference.
        val sameDensityCallback = sample?.takeIf {
            previous.width != next.width && previous.dpi == next.dpi &&
                preferredNormalizedZoom != null && pinch == null &&
                it.viewport == previous && it.revision == revision
        }
        revision++
        viewport = next
        pinch = null
        val oldPending = pending
        val widthOrDensityChanged = previous.width != next.width || previous.dpi != next.dpi
        val ticket = Settlement(currentOwner, revision, inputEpoch)
        pending = when {
            widthOrDensityChanged -> Pending(ticket, previous, next, preferredNormalizedZoom,
                sameDensityCallback = sameDensityCallback)
            oldPending != null -> oldPending.copy(ticket = ticket, after = next)
            else -> null
        }
        return pending?.ticket
    }

    /**
     * Retarget ONLY an existing width transaction after a same-dpi, same-width
     * height relayout. The native caller supplies the ORIGINAL deadline/eligibility
     * facts. This does not originate work, invent a callback or reseed preference.
     */
    fun continueHeightChange(currentOwner: Owner, ticket: Settlement, next: Viewport,
        eligibility: Eligibility, withinOriginalDeadline: Boolean): Settlement? {
        val waiting = pending ?: return null
        if (owner != currentOwner || ticket.owner != currentOwner || waiting.ticket != ticket ||
            inputEpoch != ticket.inputEpoch || revision != ticket.revision) return null
        val previous = viewport ?: return null
        if (!withinOriginalDeadline || !eligibility.allowed() || pinch != null || !next.valid() ||
            waiting.after != previous || waiting.before.width == previous.width ||
            previous.width != next.width || previous.dpi != next.dpi || previous.height == next.height) {
            pending = null; sample = null
            return null
        }
        if (revision == Long.MAX_VALUE) { release(); return null }
        rendererAttempt = null
        // A newer actual callback wins. Otherwise keep the exact validated carry;
        // its observation metadata is never relabelled as a new-height callback.
        val observed = sample?.takeIf { it.revision == revision && it.viewport == previous }
            ?: heightCallback(waiting, previous) ?: sameDensityCallback(waiting, previous)
        revision++
        viewport = next
        val continued = Settlement(currentOwner, revision, inputEpoch)
        pending = waiting.copy(ticket = continued, after = next,
            heightCarry = observed?.let { HeightCarry(it, revision) })
        return continued
    }

    /** Native post-super fence may use an exact carried ACTUAL observation. */
    fun canSettleHeightContinuation(ticket: Settlement, currentViewport: Viewport): Boolean {
        val waiting = pending ?: return false
        return waiting.ticket == ticket && owner == ticket.owner && inputEpoch == ticket.inputEpoch &&
            revision == ticket.revision && viewport == currentViewport && waiting.after == currentViewport &&
            heightCallback(waiting, currentViewport) != null
    }

    private fun heightCallback(waiting: Pending, currentViewport: Viewport): Sample? =
        waiting.heightCarry?.takeIf {
            it.acceptedRevision == waiting.ticket.revision && waiting.before.width != currentViewport.width &&
                waiting.after == currentViewport && it.observed.viewport.dpi == currentViewport.dpi &&
                it.observed.revision < waiting.ticket.revision && it.observed.sequence == callbackSequence
        }?.observed

    /** Whether an owned width can schedule settlement without inventing a callback. */
    fun canSettleFromSameDensityCallback(ticket: Settlement, currentViewport: Viewport): Boolean {
        val waiting = pending ?: return false
        return waiting.ticket == ticket && owner == ticket.owner && inputEpoch == ticket.inputEpoch &&
            revision == ticket.revision && viewport == currentViewport && waiting.after == currentViewport &&
            sameDensityCallback(waiting, currentViewport) != null
    }

    private fun sameDensityCallback(waiting: Pending, currentViewport: Viewport): Sample? =
        waiting.sameDensityCallback?.takeIf {
            waiting.normalizedTarget != null && waiting.before.width != currentViewport.width &&
                waiting.before.dpi == currentViewport.dpi && it.viewport == waiting.before &&
                it.revision + 1 == waiting.ticket.revision && it.sequence == callbackSequence
        }

    /**
     * Caller rechecks native owner/navigation/input/visibility/privacy/chooser
     * facts immediately before this method and the single subsequent zoomBy.
     * This DATA decision is not an Android authority/capability. A consumed,
     * unknown, deadband, clamped, failed or invalid decision is never retried.
     */
    fun consumeAfterVisualSettlement(ticket: Settlement, currentViewport: Viewport, eligibility: Eligibility): Adjustment? {
        val waiting = pending ?: return null
        if (waiting.ticket != ticket || owner != ticket.owner || inputEpoch != ticket.inputEpoch || revision != ticket.revision) return null
        pending = null // Consume before checking or returning any adjustment.
        if (!eligibility.allowed() || pinch != null || viewport != currentViewport || waiting.after != currentViewport) return null
        // A newer current-geometry callback always supersedes the carried one.
        val observed = sample?.takeIf { it.revision == revision && it.viewport == currentViewport }
            ?: heightCallback(waiting, currentViewport) ?: sameDensityCallback(waiting, currentViewport) ?: return null
        val normalized = waiting.normalizedTarget ?: waiting.sameDensityOldCallbackSeed ?: return null
        val target = normalized * currentViewport.dpi
        val factor = target / observed.scale
        if (!validScale(target)) return null
        if (preferredNormalizedZoom == null) preferredNormalizedZoom = normalized
        if (!factor.isFinite() || factor < .01 || factor > 100.0) return null
        if (kotlin.math.abs(factor - 1.0) <= .01) return null
        val nativeFactor = factor.toFloat()
        // WebView compares this Float against Double limits; .01f rounds below .01.
        if (!nativeFactor.isFinite() || nativeFactor.toDouble() < .01 || nativeFactor.toDouble() > 100.0) return null
        return Adjustment(nativeFactor, target, waiting.normalizedTarget == null)
    }

    /** One initial presentation opportunity per document, before any dpi change.
     * Native may defer its first evaluation until height layout is briefly quiet,
     * but readiness/height events never move this original deadline. */
    class RendererInitialWindow internal constructor(internal val owner: Owner,
        internal val inputEpoch: Long, internal val width: Int, internal val dpi: Int,
        val deadlineUptime: Long)

    fun openRendererInitialWindow(currentOwner: Owner, current: Viewport, now: Long,
        eligibility: Eligibility): RendererInitialWindow? {
        initialWindow?.let { return it.takeIf { rendererInitialWindowCurrent(it, current, now, eligibility) } }
        if (initialWindowCreated || initialRendererAttempted || preferredNormalizedZoom != null ||
            owner != currentOwner || viewport != current || !current.valid() || densityTransitionSeen ||
            pending != null || pinch != null || rendererAttempt != null || !eligibility.allowed() ||
            now < 0L || now > Long.MAX_VALUE - 2_000L) return null
        initialWindowCreated = true
        return RendererInitialWindow(currentOwner, inputEpoch, current.width, current.dpi, now + 2_000L)
            .also { initialWindow = it }
    }

    fun rendererInitialWindowCurrent(window: RendererInitialWindow, current: Viewport,
        now: Long, eligibility: Eligibility): Boolean = initialWindow === window && owner == window.owner &&
        inputEpoch == window.inputEpoch && viewport == current && current.valid() &&
        current.width == window.width && current.dpi == window.dpi && now >= 0L &&
        now < window.deadlineUptime && !densityTransitionSeen && preferredNormalizedZoom == null &&
        pending == null && pinch == null && rendererAttempt == null && !initialRendererAttempted && eligibility.allowed()

    fun abortRendererInitialWindow(window: RendererInitialWindow) {
        if (initialWindow === window) initialWindow = null // Created remains true: no retry.
    }

    /** Distinct renderer-initial provenance, not a synthetic native callback. */
    fun beginRendererInitialPreference(window: RendererInitialWindow, current: Viewport,
        context: RendererContext, now: Long, eligibility: Eligibility): RendererAttempt? {
        if (!rendererInitialWindowCurrent(window, current, now, eligibility) ||
            context.deadlineUptime != window.deadlineUptime || !rendererStartAllowed(context, now, eligibility)) return null
        initialRendererAttempted = true
        initialWindow = null
        return newRendererAttempt(window.owner, current, context, RendererPurpose.RENDERER_INITIAL,
            null, null, null, false)
    }

    /** Shipping eligibility for a width transaction, including the no-callback case.
     * A known real preference needs no invented new native callback. Unknown
     * preference requires a current actual sample and has never crossed dpi. */
    fun canBeginRendererWidth(ticket: Settlement, currentViewport: Viewport): Boolean {
        val waiting = pending ?: return false
        if (waiting.ticket != ticket || owner != ticket.owner || inputEpoch != ticket.inputEpoch ||
            revision != ticket.revision || viewport != currentViewport || waiting.after != currentViewport ||
            waiting.rendererAttempted || pinch != null || rendererAttempt != null) return false
        if (waiting.normalizedTarget != null) return !densityTransitionSeen || acceptedDprPerDpi != null
        return !densityTransitionSeen && waiting.sameDensityOldCallbackSeed != null &&
            currentActualSample(currentViewport) != null
    }

    fun canBeginRendererInitial(currentOwner: Owner, currentViewport: Viewport): Boolean =
        owner == currentOwner && viewport == currentViewport && pending == null && pinch == null &&
            preferredNormalizedZoom == null && !densityTransitionSeen && !initialRendererAttempted &&
            rendererAttempt == null && currentActualSample(currentViewport) != null

    fun canBeginRendererPinch(ticket: Pinch, currentViewport: Viewport): Boolean =
        owner == ticket.owner && inputEpoch == ticket.inputEpoch && pinch == ticket &&
            !pinchRendererAttempted && rendererAttempt == null && viewport == currentViewport &&
            currentActualSample(currentViewport)?.let { it.sequence > ticket.afterCallback } == true &&
            (!densityTransitionSeen || acceptedDprPerDpi != null)

    private fun currentActualSample(current: Viewport): Sample? = sample?.takeIf {
        it.viewport == current && it.revision == revision && it.sequence == callbackSequence
    } ?: pending?.let { heightCallback(it, current) }

    fun beginRendererWidth(ticket: Settlement, current: Viewport, context: RendererContext,
        nowUptime: Long, eligibility: Eligibility): RendererAttempt? {
        if (!canBeginRendererWidth(ticket, current) || !rendererStartAllowed(context, nowUptime, eligibility)) return null
        val waiting = requireNotNull(pending)
        val known = waiting.normalizedTarget
        val actual = if (known == null) currentActualSample(current)?.scale else null
        pending = waiting.copy(rendererAttempted = true)
        return newRendererAttempt(ticket.owner, current, context, RendererPurpose.WIDTH, ticket,
            known ?: waiting.sameDensityOldCallbackSeed, actual, known == null)
    }

    /** Seed-only: a stable actual callback, before any document dpi transition.
     * A commit, renderer value or async getScale can never establish preference. */
    fun beginRendererInitial(currentOwner: Owner, current: Viewport, context: RendererContext,
        nowUptime: Long, eligibility: Eligibility): RendererAttempt? {
        if (!canBeginRendererInitial(currentOwner, current) || !rendererStartAllowed(context, nowUptime, eligibility)) return null
        initialRendererAttempted = true
        val actual = requireNotNull(currentActualSample(current)).scale
        return newRendererAttempt(currentOwner, current, context, RendererPurpose.INITIAL_PREFERENCE,
            null, actual / current.dpi, actual, false)
    }

    /** The real gesture's fresh callback is accepted only after coherent renderer
     * settlement. Renderer numbers corroborate it; they never become the target. */
    fun beginRendererPinch(ticket: Pinch, current: Viewport, context: RendererContext,
        nowUptime: Long, eligibility: Eligibility): RendererAttempt? {
        if (!canBeginRendererPinch(ticket, current) || !rendererStartAllowed(context, nowUptime, eligibility)) return null
        pinchRendererAttempted = true
        val actual = requireNotNull(currentActualSample(current)).scale
        return newRendererAttempt(ticket.owner, current, context, RendererPurpose.GENUINE_PINCH,
            null, actual / current.dpi, actual, false)
    }

    private fun rendererStartAllowed(context: RendererContext, now: Long, eligibility: Eligibility) =
        eligibility.allowed() && context.nativeGeneration >= 0L && context.navigationEpoch >= 0L &&
            now >= 0L && context.deadlineUptime > now && context.deadlineUptime - now <= 2_000L

    private fun newRendererAttempt(currentOwner: Owner, current: Viewport, context: RendererContext,
        purpose: RendererPurpose, settlement: Settlement?, normalized: Double?, actual: Double?,
        oldSeed: Boolean): RendererAttempt = RendererAttempt(currentOwner, revision, inputEpoch,
            callbackSequence, current, context, purpose, settlement, normalized, actual, oldSeed)
        .also { rendererAttempt = it }

    /** Rechecked before each evaluation, each result and the single final apply.
     * Identity comparison prevents a stale callback consuming a successor attempt. */
    fun rendererAttemptCurrent(attempt: RendererAttempt, context: RendererContext, now: Long,
        current: Viewport, eligibility: Eligibility): Boolean = rendererAttempt === attempt &&
        owner == attempt.owner && revision == attempt.revision && inputEpoch == attempt.inputEpoch &&
        callbackSequence == attempt.callbackSequence && viewport == attempt.viewport && current == attempt.viewport &&
        context == attempt.context && now >= 0L && now < attempt.context.deadlineUptime && eligibility.allowed() &&
        (attempt.settlement == null || pending?.ticket == attempt.settlement)

    fun abortRendererAttempt(attempt: RendererAttempt) {
        if (rendererAttempt !== attempt) return
        rendererAttempt = null
        if (attempt.settlement != null && pending?.ticket == attempt.settlement) pending = null
        if (attempt.purpose == RendererPurpose.GENUINE_PINCH) pinch = null
    }

    /** Exactly one pair, consumed on acceptance OR refusal. Legacy callback-only
     * consume/seed/pinch APIs remain reference cases and are not used by Android. */
    fun consumeRendererPair(attempt: RendererAttempt, context: RendererContext, now: Long,
        current: Viewport, eligibility: Eligibility, first: RendererObservation?, second: RendererObservation?): RendererDecision? {
        if (rendererAttempt !== attempt) return null
        val owned = rendererAttemptCurrent(attempt, context, now, current, eligibility)
        abortRendererAttempt(attempt)
        if (!owned || first == null || second == null || !first.coherentWith(current) ||
            !second.coherentWith(current) || !first.agreesWith(second)) return null
        val ratio = second.devicePixelRatio / current.dpi
        val priorRatio = acceptedDprPerDpi
        // A self-consistent OLD renderer dpi frame is insufficient. Corroborate
        // against the ratio acquired with the real preference; never assume dpi/160.
        if (priorRatio != null && kotlin.math.abs(ratio / priorRatio - 1.0) > .0001) return null
        if (densityTransitionSeen && priorRatio == null) return null
        val actual = attempt.actualPreferenceScale
        if (actual != null && kotlin.math.abs(actual / second.pixelsPerCssPixel - 1.0) > .0001) return null
        val normalized = if (attempt.purpose == RendererPurpose.RENDERER_INITIAL) {
            if (preferredNormalizedZoom != null || densityTransitionSeen) return null
            second.pixelsPerCssPixel / current.dpi
        } else attempt.targetNormalized ?: return null
        val target = normalized * current.dpi
        if (!validScale(target)) return null
        if (attempt.purpose != RendererPurpose.WIDTH) {
            // Renderer-initial is explicit presentation provenance. Other seed
            // modes continue to require their fresh/coherent actual callback.
            if (attempt.purpose != RendererPurpose.RENDERER_INITIAL && actual == null) return null
            if (attempt.purpose == RendererPurpose.INITIAL_PREFERENCE &&
                    (preferredNormalizedZoom != null || densityTransitionSeen)) return null
            preferredNormalizedZoom = normalized
            acceptedDprPerDpi = ratio
            preferredSource = when (attempt.purpose) {
                RendererPurpose.RENDERER_INITIAL -> PreferenceSource.RENDERER_INITIAL
                RendererPurpose.GENUINE_PINCH -> PreferenceSource.ACTUAL_GENUINE_PINCH
                else -> PreferenceSource.ACTUAL_CALLBACK_INITIAL
            }
            return RendererDecision(null, true, preferredSource)
        }
        val factor = target / second.pixelsPerCssPixel
        if (!factor.isFinite() || factor < .01 || factor > 100.0) return null
        val nativeFactor = factor.toFloat()
        if (!nativeFactor.isFinite() || nativeFactor.toDouble() < .01 || nativeFactor.toDouble() > 100.0) return null
        val seeded = preferredNormalizedZoom == null
        if (seeded) {
            preferredNormalizedZoom = normalized
            preferredSource = PreferenceSource.ACTUAL_CALLBACK_OLD_WIDTH
        }
        if (acceptedDprPerDpi == null) acceptedDprPerDpi = ratio
        return RendererDecision(if (kotlin.math.abs(factor - 1.0) <= .01) null else
            Adjustment(nativeFactor, target, attempt.usedOldSeed), seeded, preferredSource)
    }

    private fun validScale(value: Double) = value.isFinite() && value > 0 && value <= 1000.0
}

/** UI-thread adapter; posted/evaluation callbacks retain only a weak owner. */
private class BrowserScaleOwner(
    private val eligibility: (WebView) -> BrowserScaleContinuity.Eligibility,
    private val trace: (WebView, BrowserScaleTrace.Event, Float, Float) -> Unit,
    private val rendererTrace: (WebView, BrowserScaleTrace.RendererEvent, BrowserScaleContinuity.RendererObservation?) -> Unit,
) {
    private val policy = BrowserScaleContinuity()
    @Volatile private var view = java.lang.ref.WeakReference<WebView>(null)
    private val navigationEpoch = java.util.concurrent.atomic.AtomicLong(0)
    private var acknowledgedNavigation = 0L
    private var document = 0L
    private var generation = 0L
    private var owner: BrowserScaleContinuity.Owner? = null
    private var viewport: BrowserScaleContinuity.Viewport? = null
    private var waiting: BrowserScaleContinuity.Settlement? = null
    private var waitingDeadline = 0L
    private var timeout: Runnable? = null
    private var settlementPost: Runnable? = null
    private var measurement: Measurement? = null
    private var initialWindow: BrowserScaleContinuity.RendererInitialWindow? = null
    private var initialQuiet: Runnable? = null
    private var closed = false
    private var touching = false
    private var deliberateZoom = false
    private var deliberateUntil = 0L
    private var pinch: BrowserScaleContinuity.Pinch? = null
    private var correctionResult = false

    private class Measurement(
        val purpose: BrowserScaleContinuity.RendererPurpose,
        val widthTicket: BrowserScaleContinuity.Settlement?,
        val pinchTicket: BrowserScaleContinuity.Pinch?,
        val initialTicket: BrowserScaleContinuity.RendererInitialWindow?,
        val viewport: BrowserScaleContinuity.Viewport,
        val context: BrowserScaleContinuity.RendererContext,
        var attempt: BrowserScaleContinuity.RendererAttempt? = null,
        var first: BrowserScaleContinuity.RendererObservation? = null,
        var phase: Int = 0,
    )

    private fun geometry(web: WebView, w: Int = web.width, h: Int = web.height) =
        BrowserScaleContinuity.Viewport(w, h, web.resources.configuration.densityDpi)
    private fun now() = android.os.SystemClock.uptimeMillis()

    fun bind(web: WebView) { view = java.lang.ref.WeakReference(web); documentStarted() }

    fun documentStarted() {
        if (closed) return
        acknowledgedNavigation = navigationEpoch.incrementAndGet()
        cancel()
        if (document == Long.MAX_VALUE) { close(); return }
        document++
        owner = BrowserScaleContinuity.Owner(1, document)
        val web = view.get() ?: return
        val current = geometry(web)
        viewport = current.takeIf { it.valid() }
        if (current.valid()) policy.beginDocument(requireNotNull(owner), current) else policy.release()
    }

    /** IO invalidation precedes the queued UI acknowledgement. */
    fun navigationRequested() {
        val observed = navigationEpoch.incrementAndGet()
        val weak = java.lang.ref.WeakReference(this)
        view.get()?.post {
            weak.get()?.takeIf { it.navigationEpoch.get() == observed }?.let {
                it.cancel()
                it.acknowledgedNavigation = observed
            }
        }
    }

    fun sizeStarting(web: WebView, width: Int, height: Int) {
        if (closed || view.get() !== web) return
        val next = geometry(web, width, height)
        if (!next.valid()) { cancel(); return }
        val currentOwner = owner ?: return
        val previous = viewport
        if (previous == null) {
            viewport = next
            policy.beginDocument(currentOwner, next)
            return
        }
        if (next == previous) return
        val held = touching
        val initial = initialWindow
        if (!held && initial != null && measurement?.attempt == null &&
            next.width == previous.width && next.dpi == previous.dpi) {
            // Native height animation may move the PRE-evaluation quiet fence,
            // never its one original deadline and never a begun pair.
            retirePostedWork(preserveInitial = true)
            policy.viewportChanged(currentOwner, next)
            viewport = next
            scheduleInitialQuiet(web, initial)
            return
        }
        // Once a pair has begun, a geometry change REFUSES that attempt. It does
        // not restart queries under a reticket and cannot exceed two evaluations.
        if (measurement?.attempt != null) cancel()
        val existing = waiting
        val originalDeadline = waitingDeadline
        if (!held && existing != null && next.width == previous.width && next.dpi == previous.dpi) {
            val continued = policy.continueHeightChange(currentOwner, existing, next, eligibility(web),
                navigationEpoch.get() == acknowledgedNavigation && now() < originalDeadline)
            if (continued != null) {
                retirePostedWork()
                viewport = next
                waiting = continued
                waitingDeadline = originalDeadline
                armWatchdog(web, continued, originalDeadline)
                return
            }
        }
        if (!held && next.width != previous.width && next.dpi == previous.dpi) retirePostedWork()
        else cancel()
        touching = held
        // A delivery callback can contain a Float queued at an earlier dpi.
        // Record the native transition, never relabel that Float as current.
        if (next.width != previous.width && next.dpi != previous.dpi)
            policy.viewportChanged(currentOwner, previous.copy(dpi = next.dpi))
        val ticket = policy.viewportChanged(currentOwner, next)
        viewport = next
        waiting = ticket.takeIf { !held && next.width != previous.width }
        val armed = waiting ?: return
        waitingDeadline = now() + 2_000L
        armWatchdog(web, armed, waitingDeadline)
    }

    private fun armWatchdog(web: WebView, armed: BrowserScaleContinuity.Settlement, deadline: Long) {
        val remaining = deadline - now()
        if (remaining <= 0L) { cancel(); return }
        val capturedGeneration = generation
        val weak = java.lang.ref.WeakReference(this)
        val watchdog = Runnable {
            weak.get()?.takeIf { it.generation == capturedGeneration && it.waiting == armed &&
                it.waitingDeadline == deadline }?.cancel()
        }
        timeout = watchdog
        if (!web.postDelayed(watchdog, remaining)) cancel()
    }

    /** Post-super, including a known-preference width with NO new scale callback. */
    fun sizeFinished(web: WebView) {
        if (closed || view.get() !== web) return
        val ticket = waiting ?: return
        val capturedGeneration = generation
        val capturedNavigation = navigationEpoch.get()
        val deadline = waitingDeadline
        val weak = java.lang.ref.WeakReference(this)
        val posted = Runnable {
            val native = weak.get() ?: return@Runnable
            if (native.closed || native.generation != capturedGeneration || native.waiting != ticket ||
                native.waitingDeadline != deadline || native.navigationEpoch.get() != capturedNavigation) return@Runnable
            native.settlementPost = null
            val current = native.view.get() ?: return@Runnable
            if (native.policy.canBeginRendererWidth(ticket, native.geometry(current))) native.scheduleSettlement(current)
        }
        settlementPost?.let(web::removeCallbacks)
        settlementPost = posted
        if (!web.post(posted)) cancel()
    }

    fun configurationStarting(web: WebView) {
        if (closed || view.get() !== web) return
        val next = geometry(web)
        if (!next.valid()) { cancel(); return }
        val previous = viewport ?: return
        if (next.dpi != previous.dpi) {
            val held = touching
            cancel()
            touching = held
            owner?.let { policy.viewportChanged(it, next) }
            viewport = next
        }
    }

    /** Called by committed/finished page and an existing idle preparation event. */
    fun documentReady(web: WebView) {
        if (closed || view.get() !== web || touching || waiting != null || measurement != null || initialWindow != null) return
        if (navigationEpoch.get() != acknowledgedNavigation || geometry(web) != viewport || !eligibility(web).allowed()) return
        val currentOwner = owner ?: return
        val window = policy.openRendererInitialWindow(currentOwner, geometry(web), now(), eligibility(web)) ?: return
        initialWindow = window
        scheduleInitialQuiet(web, window)
    }

    private fun scheduleInitialQuiet(web: WebView, window: BrowserScaleContinuity.RendererInitialWindow) {
        val remaining = window.deadlineUptime - now()
        if (remaining <= 100L || !policy.rendererInitialWindowCurrent(window, geometry(web), now(), eligibility(web)) ||
            navigationEpoch.get() != acknowledgedNavigation) { cancel(); return }
        val capturedGeneration = generation
        val capturedNavigation = navigationEpoch.get()
        val weak = java.lang.ref.WeakReference(this)
        val watchdog = Runnable {
            weak.get()?.takeIf { it.generation == capturedGeneration && it.initialWindow === window }?.cancel()
        }
        timeout = watchdog
        if (!web.postDelayed(watchdog, remaining)) { cancel(); return }
        val quiet = Runnable {
            val native = weak.get() ?: return@Runnable
            val current = native.view.get() ?: return@Runnable
            if (native.generation != capturedGeneration || native.navigationEpoch.get() != capturedNavigation ||
                native.initialWindow !== window) return@Runnable
            native.initialQuiet = null
            if (!native.policy.rendererInitialWindowCurrent(window, native.geometry(current), native.now(), native.eligibility(current))) {
                native.cancel(); return@Runnable
            }
            native.scheduleSettlement(current)
        }
        initialQuiet = quiet
        if (!web.postDelayed(quiet, 100L)) cancel()
    }

    fun userDown() { cancel(); touching = true; deliberateZoom = false }
    fun userPinch() {
        cancel(); touching = true; deliberateZoom = true
        pinch = owner?.let(policy::genuinePinchStarted)
    }
    fun userFinished(cancelled: Boolean) {
        touching = false
        if (cancelled) { cancel(); deliberateZoom = false }
        else if (deliberateZoom) {
            deliberateUntil = now() + 500L
            view.get()?.let(::scheduleSettlement)
        }
    }

    fun changed(web: WebView, oldScale: Float, newScale: Float) {
        if (closed || view.get() !== web) return
        if (navigationEpoch.get() != acknowledgedNavigation) { cancel(); return }
        val currentOwner = owner ?: return
        val current = geometry(web)
        if (viewport == null && current.valid()) {
            viewport = current
            policy.beginDocument(currentOwner, current)
        }
        if (current != viewport || !eligibility(web).allowed()) { cancel(); return }
        if (!policy.observeScaleCallback(currentOwner, oldScale.toDouble(), newScale.toDouble(), current)) { cancel(); return }
        if (deliberateZoom && (touching || now() <= deliberateUntil)) {
            // Keep the actual gesture's fresh callback; preference acceptance is
            // deferred until fingers finish AND the fixed renderer pair agrees.
            if (!touching) scheduleSettlement(web)
            return
        }
        deliberateZoom = false
        if (correctionResult) {
            correctionResult = false
            trace(web, BrowserScaleTrace.Event.CORRECTION_RESULT, oldScale, newScale)
        }
        scheduleSettlement(web)
        documentReady(web)
    }

    private fun scheduleSettlement(web: WebView) {
        if (closed || view.get() !== web || touching || measurement != null) return
        if (navigationEpoch.get() != acknowledgedNavigation || geometry(web) != viewport ||
            !eligibility(web).allowed()) { cancel(); return }
        val currentOwner = owner ?: return
        val current = geometry(web)
        val ticket = waiting
        val gesture = pinch
        val initial = initialWindow
        val purpose = when {
            ticket != null && policy.canBeginRendererWidth(ticket, current) -> BrowserScaleContinuity.RendererPurpose.WIDTH
            gesture != null && deliberateZoom && now() <= deliberateUntil &&
                policy.canBeginRendererPinch(gesture, current) -> BrowserScaleContinuity.RendererPurpose.GENUINE_PINCH
            ticket == null && initial != null && initialQuiet == null &&
                policy.rendererInitialWindowCurrent(initial, current, now(), eligibility(web)) -> BrowserScaleContinuity.RendererPurpose.RENDERER_INITIAL
            else -> return
        }
        val deadline = when (purpose) {
            BrowserScaleContinuity.RendererPurpose.WIDTH -> waitingDeadline
            BrowserScaleContinuity.RendererPurpose.RENDERER_INITIAL -> requireNotNull(initial).deadlineUptime
            else -> now() + 2_000L
        }
        if (now() >= deadline) { cancel(); return }
        val work = Measurement(purpose, ticket, gesture, initial, current,
            BrowserScaleContinuity.RendererContext(generation, navigationEpoch.get(), deadline))
        measurement = work
        if (ticket == null && purpose != BrowserScaleContinuity.RendererPurpose.RENDERER_INITIAL) {
            val weak = java.lang.ref.WeakReference(this)
            val watchdog = Runnable { weak.get()?.takeIf { it.measurement === work }?.cancel() }
            timeout = watchdog
            if (!web.postDelayed(watchdog, deadline - now())) { cancel(); return }
        }
        visualFence(web, work, first = true)
    }

    private fun nativeCurrent(web: WebView, work: Measurement): Boolean =
        !closed && view.get() === web && measurement === work && generation == work.context.nativeGeneration &&
            navigationEpoch.get() == work.context.navigationEpoch && navigationEpoch.get() == acknowledgedNavigation &&
            !touching && web.isAttachedToWindow && web.isShown && geometry(web) == work.viewport && viewport == work.viewport &&
            now() < work.context.deadlineUptime && eligibility(web).allowed() &&
            (work.widthTicket == null || (waiting == work.widthTicket && waitingDeadline == work.context.deadlineUptime)) &&
            web.paddingLeft == 0 && web.paddingRight == 0 && web.paddingTop == 0 && web.paddingBottom == 0 &&
            (web.scrollBarStyle == android.view.View.SCROLLBARS_INSIDE_OVERLAY ||
                web.scrollBarStyle == android.view.View.SCROLLBARS_OUTSIDE_OVERLAY) &&
            (work.attempt?.let { policy.rendererAttemptCurrent(it, work.context, now(), work.viewport, eligibility(web)) } ?: true)

    private fun visualFence(web: WebView, work: Measurement, first: Boolean) {
        if (!nativeCurrent(web, work)) { refuse(web, work); return }
        val weak = java.lang.ref.WeakReference(this)
        try {
            web.postVisualStateCallback(work.context.nativeGeneration, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    val native = weak.get() ?: return
                    val current = native.view.get() ?: return
                    if (!native.nativeCurrent(current, work)) { native.refuse(current, work); return }
                    if (work.phase != if (first) 0 else 3) { native.refuse(current, work); return }
                    work.phase = if (first) 1 else 4
                    if (first) {
                        val currentOwner = native.owner ?: return
                        work.attempt = when (work.purpose) {
                            BrowserScaleContinuity.RendererPurpose.WIDTH -> work.widthTicket?.let {
                                native.policy.beginRendererWidth(it, work.viewport, work.context, native.now(), native.eligibility(current)) }
                            BrowserScaleContinuity.RendererPurpose.INITIAL_PREFERENCE -> null // Legacy reference only.
                            BrowserScaleContinuity.RendererPurpose.RENDERER_INITIAL -> work.initialTicket?.let {
                                native.policy.beginRendererInitialPreference(it, work.viewport, work.context, native.now(), native.eligibility(current)) }
                            BrowserScaleContinuity.RendererPurpose.GENUINE_PINCH -> work.pinchTicket?.let {
                                native.policy.beginRendererPinch(it, work.viewport, work.context, native.now(), native.eligibility(current)) }
                        }
                        if (work.attempt == null) { native.refuse(current, work); return }
                    }
                    native.readRenderer(current, work, first)
                }
            })
        } catch (_: RuntimeException) { refuse(web, work) }
    }

    private fun readRenderer(web: WebView, work: Measurement, first: Boolean) {
        if (!nativeCurrent(web, work)) { refuse(web, work); return }
        if (work.phase != if (first) 1 else 4) { refuse(web, work); return }
        work.phase = if (first) 2 else 5
        val weak = java.lang.ref.WeakReference(this)
        try {
            // One fixed expression, no DOM text, URL, page IDs, mutation or bridge.
            // vv.width forces a layout read. Only bounded primitive numbers are
            // concatenated into a primitive string, not arbitrary page objects.
            web.evaluateJavascript("(()=>{const v=window.visualViewport;if(!v)return null;const w=v.width,d=window.devicePixelRatio,s=v.scale;if(typeof w!=='number'||typeof d!=='number'||typeof s!=='number'||!(w>0&&w<=1000000&&d>0&&d<=1000&&s>0&&s<=1000&&d*s>0&&d*s<=1000))return null;return ''+w+','+d+','+s})()") { raw ->
                val native = weak.get() ?: return@evaluateJavascript
                val current = native.view.get() ?: return@evaluateJavascript
                if (!native.nativeCurrent(current, work)) { native.refuse(current, work); return@evaluateJavascript }
                if (work.phase != if (first) 2 else 5) { native.refuse(current, work); return@evaluateJavascript }
                work.phase = if (first) 3 else 6
                val observed = native.parseRenderer(raw)
                native.rendererTrace(current, if (first) BrowserScaleTrace.RendererEvent.FIRST else BrowserScaleTrace.RendererEvent.SECOND, observed)
                if (observed == null || !observed.coherentWith(work.viewport)) { native.refuse(current, work); return@evaluateJavascript }
                if (first) {
                    work.first = observed
                    native.visualFence(current, work, first = false)
                } else native.finish(current, work, observed)
            }
        } catch (_: RuntimeException) { refuse(web, work) }
    }

    private fun parseRenderer(raw: String?): BrowserScaleContinuity.RendererObservation? {
        if (raw == null || raw.length > 256) return null
        return try {
            val envelope = org.json.JSONArray("[$raw]")
            if (envelope.length() != 1) return null
            val text = envelope.get(0) as? String ?: return null
            if (text.length > 128) return null
            val values = text.split(',')
            if (values.size != 3 || values.any { !it.matches(Regex("[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")) }) return null
            BrowserScaleContinuity.RendererObservation(values[0].toDoubleOrNull() ?: return null,
                values[1].toDoubleOrNull() ?: return null, values[2].toDoubleOrNull() ?: return null)
        } catch (_: org.json.JSONException) { null }
    }

    private fun finish(web: WebView, work: Measurement, second: BrowserScaleContinuity.RendererObservation) {
        if (!nativeCurrent(web, work)) { refuse(web, work); return }
        val attempt = work.attempt ?: run { refuse(web, work); return }
        val decision = policy.consumeRendererPair(attempt, work.context, now(), work.viewport, eligibility(web), work.first, second)
        finishPostedWork(web, work)
        if (decision == null) { rendererTrace(web, BrowserScaleTrace.RendererEvent.REFUSED, null); return }
        if (decision.preferenceAccepted) rendererTrace(web,
            if (decision.preferenceSource == BrowserScaleContinuity.PreferenceSource.RENDERER_INITIAL)
                BrowserScaleTrace.RendererEvent.RENDERER_INITIAL_PREFERENCE else BrowserScaleTrace.RendererEvent.PREFERENCE_SEEDED, second)
        val adjustment = decision.adjustment ?: return
        // Same UI callback: no asynchronous gap between final guards and zoomBy.
        trace(web, BrowserScaleTrace.Event.CORRECTION_INTENT, 0f, adjustment.targetScale.toFloat())
        correctionResult = true
        try { web.zoomBy(adjustment.factor) }
        catch (_: RuntimeException) { correctionResult = false } // Consumed, no retry.
    }

    private fun refuse(web: WebView, work: Measurement) {
        if (measurement !== work) return
        work.attempt?.let(policy::abortRendererAttempt)
        rendererTrace(web, BrowserScaleTrace.RendererEvent.REFUSED, null)
        cancel()
    }

    private fun finishPostedWork(web: WebView, work: Measurement) {
        if (measurement !== work) return
        measurement = null
        if (work.purpose == BrowserScaleContinuity.RendererPurpose.RENDERER_INITIAL) initialWindow = null
        if (waiting == work.widthTicket) { waiting = null; waitingDeadline = 0L }
        timeout?.let(web::removeCallbacks); timeout = null
        if (work.purpose == BrowserScaleContinuity.RendererPurpose.GENUINE_PINCH) {
            pinch = null; deliberateZoom = false; deliberateUntil = 0L
        }
    }

    private fun retirePostedWork(preserveInitial: Boolean = false) {
        generation++
        measurement?.attempt?.let(policy::abortRendererAttempt)
        if (!preserveInitial) initialWindow?.let(policy::abortRendererInitialWindow)
        view.get()?.let { web ->
            timeout?.let(web::removeCallbacks)
            settlementPost?.let(web::removeCallbacks)
            initialQuiet?.let(web::removeCallbacks)
        }
        timeout = null; settlementPost = null; initialQuiet = null; measurement = null; waiting = null; waitingDeadline = 0L
        if (!preserveInitial) initialWindow = null
        correctionResult = false; deliberateZoom = false; deliberateUntil = 0L; touching = false; pinch = null
    }

    fun cancel() {
        retirePostedWork()
        owner?.let(policy::genuineInput)
    }

    fun close() {
        if (closed) return
        cancel(); closed = true; policy.release(); owner = null; viewport = null; view.clear()
    }
}
