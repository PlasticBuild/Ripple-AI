package com.plasticbuild.ripple

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import org.json.JSONObject
import java.util.UUID

/** Platform binding only. Tests can model profile attachment while the real broker still owns
 * its actual private session. This adapter grants no request, upload or retention capability. */
internal interface BraveReferencePhotoPlatform {
    fun attach(view: WebView, session: String, retired: () -> Unit): Boolean
    fun release(view: WebView)
    object Android : BraveReferencePhotoPlatform {
        override fun attach(view: WebView, session: String, retired: () -> Unit) = BrowserPrivacy.attach(view, session, retired)
        override fun release(view: WebView) = BrowserPrivacy.release(view)
    }
}

/** One application-context photo page. Creation is foreground-only; retention is a later,
 * separate read capability. Neither attaching nor the legacy imageSubmitted flag grants it. */
internal class BraveOwnedReferencePhotoPage(
    context: Context, private val broker: BraveWebsiteBroker, private val request: BraveWebsiteBroker.Request,
    webViewFactory: (Context) -> WebView = { WebView(it) },
    private val platform: BraveReferencePhotoPlatform = BraveReferencePhotoPlatform.Android,
) : AutoCloseable {
    private class FileDelivery(val request: BraveWebsiteBroker.Request, val view: WebView,
        val session: String, val upload: DirectImageUpload, val document: String, val serial: Long)
    private class Submitted(val delivery: FileDelivery, val prompt: String)

    // Capture the already resumed host BEFORE constructing a browser. No initial retain is allowed.
    private val creationMount = requireNotNull(broker.referenceCreationMount(request))
    private val upload = requireNotNull(request.imageUpload)
    private val session = requireNotNull(request.sessionId)
    private val prompt = requireNotNull(request.prompt)
    private val main = Handler(Looper.getMainLooper())
    private val document = "__rippleReference_" + UUID.randomUUID().toString().replace("-", "")
    private val createdAt = SystemClock.elapsedRealtime()
    private var readingAt: Long? = null
    private var serial = 0L
    private var closed = false
    private var markerReady = false
    private var marking = false
    private var finishedUrl: String? = null
    private var boundUrl: String? = null
    private var firstMount = true
    private var mount: Any? = null
    private var hostMount: Any? = null
    private var foregroundHost: (() -> Boolean)? = null
    private var preparationRetired = false
    private var retentionRevoked = false
    private var fileDelivery: FileDelivery? = null
    private var submitted: Submitted? = null
    private var submissionPending = false
    private var reader: BraveWebsiteDomReader? = null
    private var uploader: BraveCaptureUpload? = null
    val view: WebView

    private val lifetimePoll = object : Runnable {
        override fun run() {
            if (closed) return
            val now = SystemClock.elapsedRealtime()
            if (!live()) { close(); return }
            if (submitted != null && (request.background?.active() == false ||
                    now - createdAt !in 0 until BraveWebsiteBroker.REPLY_TIMEOUT_MS ||
                    readingAt?.let { now - it !in 0 until 90_000L } == true)) {
                fail("This photo reply's existing lifetime ended. Nothing was resent."); return
            }
            if (broker.hostInBackground && !mayRetain()) {
                broker.hostPaused(request); close(); return
            }
            if (!preparationRetired && now - createdAt >= 25_000) pausePreparation()
            main.postDelayed(this, 250)
        }
    }

    private val attached = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { main.post { prepareDocument() } }
        override fun onViewDetachedFromWindow(v: View) {
            if (!closed && !mayRetain() && mount != null) broker.hostPaused(request)
        }
    }

    init {
        check(Looper.myLooper() == Looper.getMainLooper())
        val app = WorkspaceStore.base(context) as? Application ?: error("An application context is required")
        view = webViewFactory(app)
        try {
            check(view.context === app) { "A photo page cannot retain an Activity context" }
            check(platform.attach(view, session, ::close)) { "The private photo page is unavailable" }
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.setSupportMultipleWindows(false)
            BrowserPrivacy.cookies(view).setAcceptThirdPartyCookies(view, false)
            GuardClient.configure(view)
            view.addOnAttachStateChangeListener(attached)
            view.webViewClient = object : GuardClient() {
                override fun shouldInterceptRequest(view: WebView, target: WebResourceRequest): android.webkit.WebResourceResponse? =
                    if (target.isForMainFrame && !BraveWebsiteContract.publicPage(target.url.toString())) BrowserPrivacy.blockedResponse()
                    else super.shouldInterceptRequest(view, target)
                override fun shouldOverrideUrlLoading(view: WebView, target: WebResourceRequest): Boolean =
                    !BraveWebsiteContract.publicPage(target.url.toString())
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    // A new document can never inherit a submitted document's proof, even at the same URL.
                    serial++; marking = false
                    if (markerReady || submitted != null) fail("Brave AI's photo document changed. Nothing was resent.")
                    markerReady = false; finishedUrl = null
                }
                override fun onPageFinished(view: WebView, url: String?) {
                    if (closed || view !== this@BraveOwnedReferencePhotoPage.view || url != view.url) return
                    finishedUrl = url; prepareDocument()
                }
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    fail("Brave AI's photo page stopped. Nothing was resent."); close(); return true
                }
                override fun onReceivedError(view: WebView, target: WebResourceRequest, error: android.webkit.WebResourceError) {
                    if (target.isForMainFrame) fail("Brave AI's photo page could not load. Nothing was resent.")
                }
            }
            view.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
                override fun onShowFileChooser(owner: WebView, callback: ValueCallback<Array<android.net.Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
                    val currentDriver = uploader
                    val selected = if (owner === view && canPrepare()) currentDriver?.choose(owner, params) else null
                    try {
                        callback.onReceiveValue(selected?.let { arrayOf(it) })
                        // The callback can synchronously pause, switch, revoke consent or throw.
                        // Record only its RETURNED delivery to the still-current foreground document.
                        if (selected != null && selected == upload.uri && currentDriver === uploader && canPrepare())
                            fileDelivery = FileDelivery(request, view, session, upload, document, serial)
                    } catch (_: Exception) { fail("The photo file handoff did not finish. Nothing was resent.") }
                    return true
                }
            }
            val metrics = app.resources.displayMetrics
            val (width, height) = BraveOwnedTextPage.initialViewport(metrics.widthPixels, metrics.heightPixels)
            view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            view.setOnTouchListener { _, _ -> !request.manual }
            view.loadUrl(AskBraveBrowser.LANDING_URL) // Exactly once; never textUrl, reload, recreation or replay.
            main.postDelayed(lifetimePoll, 250)
        } catch (failure: Throwable) { close(); throw failure }
    }

    private fun live(): Boolean = !closed && request.ownedReferencePage === this &&
        request.imageUpload === upload && request.sessionId == session && request.prompt == prompt && broker.current(request)
    private fun foreground(): Boolean = live() && hostMount?.let(broker::referenceMountCurrent) == true &&
        foregroundHost?.invoke() == true && view.isAttachedToWindow
    private fun canPrepare(): Boolean = !preparationRetired && !request.manual && !request.automaticPaused &&
        markerReady && boundUrl == view.url && AskBraveBrowser.uploadPage(view.url) &&
        SystemClock.elapsedRealtime() - createdAt < 25_000 && foreground()
    private fun deliveryMatches(): Boolean = fileDelivery?.let {
        it.request === request && it.view === view && it.upload === upload && it.session == session &&
            it.document == document && it.serial == serial
    } == true
    private fun delivered(): Boolean = deliveryMatches() && canPrepare()
    /** After accepted UP, a same-document pushState may change the public Ask query.
     * This admits no more input and never admits a new document or host. */
    private fun postGestureCurrent(ticket: Long): Boolean = ticket == serial && markerReady &&
        !retentionRevoked && !preparationRetired && !request.manual && !request.automaticPaused &&
        foreground() && BraveWebsiteContract.publicPage(view.url) && SystemClock.elapsedRealtime() - createdAt < 25_000
    private fun postSubmissionCurrent(): Boolean = deliveryMatches() && postGestureCurrent(serial)

    private fun prepareDocument() {
        if (closed || markerReady || marking || preparationRetired || !foreground()) return
        val url = finishedUrl?.takeIf { it == view.url && AskBraveBrowser.uploadPage(it) } ?: return
        if (SystemClock.elapsedRealtime() - createdAt >= 25_000) { pausePreparation(); return }
        val ticket = serial
        marking = true
        val script = "(()=>{const key=" + JSONObject.quote(document) + ",expected=" + JSONObject.quote(url) +
            ";if(location.href!==expected||Object.prototype.hasOwnProperty.call(document,key))return false;" +
            "Object.defineProperty(document,key,{value:true,writable:false,configurable:false});return true;})()"
        view.evaluateJavascript(script) { raw ->
            if (closed || preparationRetired || ticket != serial) return@evaluateJavascript
            marking = false
            if (raw != "true" || !foreground() || view.url != url || preparationRetired) {
                fail("The photo document changed before preparation. Nothing was resent."); return@evaluateJavascript
            }
            markerReady = true; boundUrl = url
            uploader = BraveCaptureUpload(view, upload, prompt, current = ::canPrepare, touch = ::touch,
                submitted = ::submittedInForeground, attention = { broker.attention(request, it) },
                documentMarker = document, fileDeliveryReturned = ::delivered, submittedCurrent = ::postSubmissionCurrent)
        }
    }

    private fun touch(x: Float, y: Float): Boolean {
        if (!canPrepare() || !x.isFinite() || !y.isFinite() || x !in 0f..view.width.toFloat() || y !in 0f..view.height.toFloat()) return false
        val ticket = serial
        val down = SystemClock.uptimeMillis()
        var downAccepted = false
        var ended = false
        view.setOnTouchListener(null)
        try {
            for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                if (!canPrepare()) return false
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                val accepted = try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                if (action == MotionEvent.ACTION_DOWN) downAccepted = accepted
                if (action == MotionEvent.ACTION_UP && accepted) ended = true
                if (!accepted) return false
            }
            return postGestureCurrent(ticket)
        } finally {
            if (downAccepted && !ended) {
                val cancel = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { view.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            }
            view.setOnTouchListener { _, _ -> !request.manual }
        }
    }

    private fun submittedInForeground() {
        if (submissionPending || submitted != null) return
        val delivery = fileDelivery
        if (delivery == null || !postSubmissionCurrent()) { fail("The photo submission could not be authenticated. Nothing was resent."); return }
        submissionPending = true
        val ticket = serial
        // Native Ask already happened. Retire its driver before a read-only marker acknowledgement;
        // neither a late callback nor the acknowledgement can activate input or supply another file.
        uploader?.close(); uploader = null
        val script = "(()=>{const key=" + JSONObject.quote(document) +
            ";return Object.prototype.hasOwnProperty.call(document,key)&&document[key]===true;})()"
        view.evaluateJavascript(script) { raw ->
            if (closed || preparationRetired) return@evaluateJavascript
            if (raw != "true" || ticket != serial || fileDelivery !== delivery || !postSubmissionCurrent()) {
                fail("The photo submission document changed. Nothing was resent."); return@evaluateJavascript
            }
            submitted = Submitted(delivery, prompt)
            readingAt = SystemClock.elapsedRealtime()
            retirePreparation() // Also clears every foreground UI closure; never rearmed on remount.
            broker.imageSubmitted(request) // Existing acceptance gate only; never the retention proof.
            foregroundReading()
        }
    }
    private enum class PreparationPhase(val detail: String) {
        PAGE("page load"), DOCUMENT("document check"), CONTROL("upload control"),
        FILE("file request"), RETURN("file return"), PROMPT("photo and prompt"), ACK("submission acknowledgement")
    }
    private fun preparationPhase(): PreparationPhase = when {
        submissionPending -> PreparationPhase.ACK
        marking -> PreparationPhase.DOCUMENT
        uploader != null -> when (uploader!!.preparationPhase()) {
            BraveCaptureUpload.PreparationPhase.UPLOAD_CONTROL -> PreparationPhase.CONTROL
            BraveCaptureUpload.PreparationPhase.FILE_REQUEST -> PreparationPhase.FILE
            BraveCaptureUpload.PreparationPhase.PHOTO_AND_PROMPT -> if (fileDelivery == null) PreparationPhase.RETURN else PreparationPhase.PROMPT
            BraveCaptureUpload.PreparationPhase.SUBMISSION -> PreparationPhase.ACK
        }
        markerReady || finishedUrl != null -> PreparationPhase.DOCUMENT
        else -> PreparationPhase.PAGE
    }
    private fun pausePreparation() {
        val phase = preparationPhase().detail
        // Existing attention retires input before publishing the recovery message.
        // Keep this exact page under the original request deadline for explicit manual inspection.
        broker.attention(request, "Brave AI photo preparation paused at $phase. Open Brave AI website from the gear menu to inspect this page. Nothing was retried.")
    }
    private fun retirePreparation() {
        preparationRetired = true
        foregroundHost = null
        uploader?.close(); uploader = null
    }
    fun revokeRetention() { retentionRevoked = true; retirePreparation() }

    fun mayRetain(): Boolean {
        val proof = submitted ?: return false
        val delivery = proof.delivery
        val now = SystemClock.elapsedRealtime()
        return !retentionRevoked && markerReady && live() && request.referencePhoto && request.directTextSend &&
            !request.manual && !request.automaticPaused && request.error == null && request.background?.active() == true &&
            proof.prompt == prompt && delivery === fileDelivery && delivery.request === request && delivery.view === view &&
            delivery.upload === upload && delivery.session == session && delivery.document == document && delivery.serial == serial &&
            now - createdAt in 0 until BraveWebsiteBroker.REPLY_TIMEOUT_MS &&
            readingAt?.let { now - it in 0 until 90_000L } == true
    }
    private fun readable(): Boolean = markerReady && live() &&
        (mayRetain() || view.isAttachedToWindow && hostMount?.let(broker::referenceMountCurrent) == true)
    fun foregroundReading() {
        if (reader != null || !request.imageSubmitted || request.manual || request.automaticPaused || !readable()) return
        if (readingAt == null) readingAt = SystemClock.elapsedRealtime()
        reader = BraveWebsiteDomReader(view, broker, request, ownsHost = ::readable,
            documentMarker = document, retainedTextPage = ::mayRetain)
    }

    fun attach(owner: Any, hostToken: Any, isForeground: () -> Boolean): WebView? {
        if (closed) return null
        if (!broker.current(request)) { close(); return null }
        // An outgoing/stale factory has no authority to retire the replacement's live page.
        if (!broker.referenceMountCurrent(hostToken) || !runCatching(isForeground).getOrDefault(false)) return null
        if (firstMount && hostToken !== creationMount) {
            fail("The photo request's window changed. Nothing was resent.")
            return null
        }
        firstMount = false; mount = owner; hostMount = hostToken
        broker.hostReturned(request) // Exact resumed mount only; never refreshes the captured lease.
        // After the submitted proof, no Activity, Lifecycle or Compose closure is retained.
        foregroundHost = if (!preparationRetired) isForeground else null
        (view.parent as? ViewGroup)?.removeView(view)
        BrowserPageTimers.setRunning(view, true)
        main.post { prepareDocument(); foregroundReading() }
        return view
    }
    fun retain(): Boolean {
        retirePreparation()
        if (!mayRetain() || !broker.continueInBackground(request)) return false
        mount = null; hostMount = null
        (view.parent as? ViewGroup)?.removeView(view)
        return true
    }
    fun detach(owner: Any) {
        if (mount !== owner) return
        if (!retain()) broker.hostPaused(request)
        mount = null; hostMount = null; foregroundHost = null
    }
    private fun fail(message: String) { revokeRetention(); broker.fail(request, message); close() }
    override fun close() {
        if (closed) return
        closed = true; serial++; retentionRevoked = true
        // Reader-first, idempotent, and only this request's WebView/profile attachment.
        runCatching { reader?.close() }; reader = null
        runCatching { retirePreparation() }
        main.removeCallbacksAndMessages(null)
        mount = null; hostMount = null; foregroundHost = null
        runCatching { view.removeOnAttachStateChangeListener(attached) }
        runCatching { BrowserPageTimers.release(view) }
        runCatching { platform.release(view) }
        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
        runCatching { view.stopLoading() }
        runCatching { view.destroy() }
        broker.cancel(request)
    }
}
