package com.plasticbuild.ripple

import android.content.Context
import android.net.Uri
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume

/** Conversation-owned resource; the pane can pause/reparent it without inventing a new document. */
internal interface DuckAiWebsitePageHandle : AutoCloseable {
    fun attach(): WebView
    fun detach()
    fun setRunning(running: Boolean)
}

/** One actual page. Exact native Send may activate its one verified Ask or Send control. */
internal class DuckAiWebsitePage(context: Context, private val broker: DuckAiWebsiteBroker, private val epoch: Long) : DuckAiWebsitePageHandle {
    val view = WebView(context.applicationContext ?: context)
    private val pageToken = broker.browserToken()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var closed = false
    private var waitingSince = 0L
    private var waitingRequest = 0L
    private var operation = "READER"
    private var generatedTouch = false
    private var reader: Job? = null
    private fun owns() = !closed && broker.started && broker.pageEpoch == epoch && BrowserPrivacy.isSessionActive(pageToken)
    init {
        try {
            check(BrowserPrivacy.attach(view, pageToken, ::close)) { "Duck.ai's private browser profile is unavailable." }
            view.settings.javaScriptEnabled = true; view.settings.domStorageEnabled = true
            view.settings.allowFileAccess = false; view.settings.allowContentAccess = true
            view.settings.setSupportMultipleWindows(false)
            GuardClient.configure(view)
            view.webViewClient = object : GuardClient() {
                override fun shouldInterceptRequest(web: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (!owns() || request.isForMainFrame && !DuckAiWebsiteContract.allowedPage(request.url.toString())) return BrowserPrivacy.blockedResponse()
                    return super.shouldInterceptRequest(web, request)
                }
                override fun shouldOverrideUrlLoading(web: WebView, request: WebResourceRequest): Boolean =
                    !owns() || !DuckAiWebsiteContract.allowedPage(request.url.toString())
                override fun onRenderProcessGone(web: WebView, detail: RenderProcessGoneDetail): Boolean {
                    // close() retires/fails only this epoch; an old renderer cannot fail a replacement page.
                    close(); return true
                }
                override fun onReceivedError(web: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame && owns()) broker.fail(IOException("Duck.ai's page could not load. Nothing was resent."))
                }
            }
            view.webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(web: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    val request = broker.pending
                    val uri = try {
                    val allowed = owns() && request != null && broker.current(request) && request.attachAttempted && request.modelVerified &&
                        !request.chooserConsumed && request.photo != null && request.model.imageControl && DuckAiWebsiteContract.allowedPage(web.url) &&
                        !params.isCaptureEnabled && params.mode in setOf(FileChooserParams.MODE_OPEN, FileChooserParams.MODE_OPEN_MULTIPLE) &&
                        params.acceptTypes.any { it.startsWith("image/") || it == ".jpg" || it == ".jpeg" }
                    if (allowed) request?.photo?.consume() else null
                    } catch (_: CancellationException) { null } catch (_: IOException) { null } catch (_: SecurityException) { null }
                    if (uri != null) request?.chooserConsumed = true
                    try { callback.onReceiveValue(uri?.let { arrayOf(it) }) } catch (_: RuntimeException) { /* Retired callback: never supply/retry again. */ }
                    return true
                }
                override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
                override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) { callback.invoke(origin, false, false) }
            }
            view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            val metrics = context.resources.displayMetrics
            val width = metrics.widthPixels.coerceIn(320, 2048); val height = metrics.heightPixels.coerceIn(480, 4096)
            view.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            view.loadUrl(DuckAiWebsiteContract.LANDING_URL)
            setRunning(broker.pageRunning())
        } catch (failure: Throwable) { close(); throw failure }
    }
    override fun setRunning(running: Boolean) {
        if (closed) return
        BrowserPageTimers.setRunning(view, running)
        if (!running) {
            val previous = reader; reader = null; previous?.cancel()
            return
        }
        if (reader?.isActive == true || !owns()) return
        val next = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext().job
            try { while (owns()) {
                val request = broker.pending
                if (request != null && request.wire != null && !request.result.isCompleted) tick(request)
                delay(300)
            } } catch (cancelled: CancellationException) {
                if (reader === owner && owns()) broker.fail(cancelled)
                throw cancelled
            } catch (failure: DuckAiWebsiteActionFailure) {
                if (reader === owner && owns()) broker.fail(failure)
            } catch (failure: Exception) {
                if (reader === owner && owns()) {
                    val stage = when (operation) { "MODEL_OPENED" -> "model picker"; "MODEL_SELECTED" -> "model selection";
                        "FILLED" -> "message entry"; "SUBMITTED" -> "Send control"; "ATTACH_OPENED" -> "attachment control"; else -> "page reader" }
                    val detail = when (failure) { is org.json.JSONException -> "invalid page data";
                        is IllegalArgumentException -> "invalid control data"; else -> "operation failed" }
                    broker.fail(IOException("Duck.ai's $stage could not be verified ($detail). Nothing was resent.", failure))
                }
            } finally { if (reader === owner) reader = null }
        }
        reader = next; next.start()
    }
    override fun attach(): WebView {
        check(owns()) { "Duck.ai page retired" }
        (view.parent as? ViewGroup)?.removeView(view)
        setRunning(broker.pageRunning())
        view.setOnTouchListener { _, _ -> !generatedTouch }
        return view
    }
    override fun detach() {
        setRunning(false)
        (view.parent as? ViewGroup)?.removeView(view)
    }
    private suspend fun evaluate(script: String): String = withTimeout(5_000) {
        suspendCancellableCoroutine { waiter ->
            try { view.evaluateJavascript(script) { if (waiter.isActive) waiter.resume(it ?: "null") } }
            catch (failure: Exception) { waiter.resumeWith(Result.failure(failure)) }
        }
    }
    private suspend fun action(request: DuckAiWebsiteBroker.Request, script: String, expected: String) {
        if (!owns() || !broker.current(request) || request.backgrounded) throw CancellationException("Duck.ai action owner changed")
        operation = expected
        val result = evaluate(script)
        if (!owns() || !broker.current(request)) throw CancellationException("Duck.ai action owner changed")
        val acknowledgement = DuckAiWebsiteActions.parseAction(result, request.document)
        if (acknowledgement?.status != expected) throw DuckAiWebsiteActionFailure(
            DuckAiWebsiteActions.actionFailureDescription(expected, acknowledgement))
        waitingSince = android.os.SystemClock.elapsedRealtime()
    }
    private fun requireAttachmentOwner(request: DuckAiWebsiteBroker.Request) {
        if (!owns() || !broker.current(request) || request.backgrounded || request.sendAttempted || request.acknowledged ||
            !request.modelVerified || !request.filled || request.photo == null || !DuckAiWebsiteContract.allowedPage(view.url) ||
            !view.isAttachedToWindow || !view.isShown || view.visibility != View.VISIBLE || view.windowVisibility != View.VISIBLE || !view.hasWindowFocus())
            throw CancellationException("Duck.ai attachment owner changed")
    }
    private suspend fun attachPhoto(request: DuckAiWebsiteBroker.Request, label: String, wire: String, retainedResponse: String?, retainedTitle: String?) {
        requireAttachmentOwner(request)
        if (request.attachAttempted) throw IOException("Duck.ai's attachment was already attempted. Nothing was retried.")
        operation = "ATTACH_OPENED"
        val script = DuckAiWebsiteActions.attachmentTarget(request.document, label, wire, retainedResponse, retainedTitle)
        suspend fun target(): DuckAiWebsiteActions.AttachmentTarget {
            requireAttachmentOwner(request)
            val raw = evaluate(script)
            requireAttachmentOwner(request)
            return DuckAiWebsiteActions.parseAttachmentTarget(raw, request.document)
                ?: throw IOException("Duck.ai's exact attachment control could not be verified. Nothing was clicked.")
        }
        val first = target(); val second = target()
        val point = DuckAiWebsiteActions.attachmentPoint(first, second, view.width, view.height)
            ?: throw IOException("Duck.ai's attachment control moved. Nothing was clicked.")
        requireAttachmentOwner(request)
        request.attachAttempted = true // Set before DOWN: a callback or failure must never cause a retry.
        waitingSince = android.os.SystemClock.elapsedRealtime()
        val down = android.os.SystemClock.uptimeMillis()
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coordinates = arrayOf(MotionEvent.PointerCoords().apply { x = point.first; y = point.second; pressure = 1f; size = 1f })
        generatedTouch = true
        var accepted = true
        try {
            for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                requireAttachmentOwner(request)
                val event = MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, 1, properties, coordinates,
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { accepted = view.dispatchTouchEvent(event) && accepted }
                finally { event.recycle() }
            }
        } finally { generatedTouch = false }
        if (!accepted) throw IOException("Duck.ai's attachment control did not accept input. Nothing was retried.")
    }
    private suspend fun tick(request: DuckAiWebsiteBroker.Request) {
        operation = "READER"
        if (!broker.current(request)) { broker.fail(if (request.backgrounded) BackgroundResponseExit("Duck.ai's background response expired. The partial answer is kept.") else IOException("Duck.ai's request settings or owner changed.")); return }
        if (!DuckAiWebsiteContract.allowedPage(view.url)) {
            if (view.url != null && view.url != "about:blank" && view.progress == 100)
                broker.fail(IOException("Duck.ai opened an unsupported page. Nothing was resent."))
            return
        }
        val probeScript = DuckAiWebsiteActions.probeScript(request.photo?.filename.orEmpty(), request.model.id)
        val reader = DuckAiWebsiteContract.readScript.trim().removeSuffix(";")
        val raw = evaluate("(()=>{const probe=$probeScript;const observation=$reader;return JSON.stringify({probe,observation});})()")
        if (!owns() || !broker.current(request)) return
        val row = JSONObject(DuckAiWebsiteActions.unwrap(raw) ?: return)
        val probe = DuckAiWebsiteActions.parseProbe(row.optString("probe")) ?: return
        val observation = DuckAiWebsiteContract.parse(row.optString("observation")) ?: return
        if (waitingRequest != request.id) { waitingRequest = request.id; waitingSince = android.os.SystemClock.elapsedRealtime() }
        if (request.document == 0L) {
            request.document = probe.document; request.baselineResponse = observation.responseId; request.baselineUserCount = probe.userCount
        }
        if (probe.document != request.document) { broker.fail(IOException("Duck.ai's request document changed. Nothing was resent.")); return }
        if (request.sendAttempted || request.acknowledged) {
            broker.observed(request, probe.document, observation, probe)
            if (!request.acknowledged && android.os.SystemClock.elapsedRealtime() - waitingSince > 10_000 && request.sendAttempted)
                broker.fail(IOException("Duck.ai's Send acknowledgement did not arrive. It may have received this turn; nothing was retried."))
            return
        }
        if (request.backgrounded) return // Never model-select, fill, upload or Send from the background.
        val label = requireNotNull(DuckAiWebsiteActions.labels[request.model.id])
        val retained = request.retainedModel && probe.model.isBlank() && observation.responseId == request.baselineResponse && observation.model == request.model.title
        val retainedResponse = request.baselineResponse.takeIf { retained }
        val retainedTitle = request.model.title.takeIf { retained }
        when (DuckAiModelReadiness.decide(
            modelLabel = probe.model,
            retainedModelVerified = retained,
            modelPreparationStarted = request.modelOpened || request.modelVerified,
            elapsedMillis = android.os.SystemClock.elapsedRealtime() - waitingSince
        )) {
            DuckAiModelReadiness.Decision.WAIT -> return
            DuckAiModelReadiness.Decision.TIMED_OUT -> {
                broker.fail(IOException("Duck.ai's model picker did not finish loading. Nothing was sent."))
                return
            }
            DuckAiModelReadiness.Decision.PROCEED -> Unit
        }
        if (probe.model != label && !retained) {
            if (request.modelVerified) { broker.fail(IOException("Duck.ai's page model changed. Nothing more was sent.")); return }
            if (!request.modelOpened) { request.modelOpened = true; action(request, DuckAiWebsiteActions.openModel(request.document), "MODEL_OPENED"); return }
            if (probe.modelRow == 2) { broker.fail(IOException("The selected Duck.ai model is disabled on its website. Choose an available model; nothing was sent.")); return }
            if (!request.modelSelected && probe.modelRow in 0..1) { request.modelSelected = true; action(request, DuckAiWebsiteActions.selectModel(request.document, request.model.id), "MODEL_SELECTED"); return }
            if (android.os.SystemClock.elapsedRealtime() - waitingSince > 5_000) broker.fail(IOException("Duck.ai did not confirm the selected model. Nothing was sent."))
            return
        }
        request.modelVerified = true
        val wire = requireNotNull(request.wire)
        if (!request.filled) { request.filled = true; action(request, DuckAiWebsiteActions.fill(request.document, label, wire, retainedResponse, retainedTitle), "FILLED"); return }
        if (probe.composer != wire) { broker.fail(IOException("Duck.ai's composer changed. Nothing more was sent.")); return }
        val photo = request.photo
        if (photo != null) {
            if (!request.attachAttempted) { attachPhoto(request, label, wire, retainedResponse, retainedTitle); return }
            val stamp = probe.previewWidth to probe.previewHeight
            // The provider may thumbnail/crop its canvas; exact unique filename+owned chooser bind the payload.
            val ready = request.chooserConsumed && probe.preview && probe.previewWidth in 1..8192 && probe.previewHeight in 1..8192
            if (!ready) {
                request.previewStamp = null
                if (android.os.SystemClock.elapsedRealtime() - waitingSince > 10_000) broker.fail(IOException("Duck.ai did not confirm this exact photo preview. Nothing was sent."))
                return
            }
            if (request.previewStamp != stamp) { request.previewStamp = stamp; return }
        }
        if (probe.ask == probe.send) return // Only one enabled, exact Ask OR Send is eligible.
        if (!broker.beginSend(request)) return
        action(request, DuckAiWebsiteActions.send(request.document, label, wire, retainedResponse, retainedTitle), "SUBMITTED")
    }
    override fun close() {
        if (closed) return
        closed = true; reader = null; scope.cancel(); BrowserPageTimers.release(view); BrowserPrivacy.release(view)
        (view.parent as? ViewGroup)?.removeView(view); view.stopLoading(); view.destroy()
        broker.pageClosed(epoch)
    }
}

/** Only constructed from the fixed action/reason vocabulary, never raw website text. */
private class DuckAiWebsiteActionFailure(message: String) : IOException(message)
