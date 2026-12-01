package com.plasticbuild.ripple

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView

/** Captured only at this Send's foreground entry; later calls cannot borrow it. */
internal class BraveTextSendContinuation private constructor(private val permit: BackgroundResponsePermit) {
    private var revoked = false
    fun active(): Boolean {
        if (!permit.active()) revoked = true
        return !revoked
    }
    companion object {
        fun capture(ownedPages: Boolean, ghost: Boolean, review: Boolean, image: Boolean,
            purpose: BraveWebsitePurpose, textSend: Boolean, permit: BackgroundResponsePermit?): BraveTextSendContinuation? =
            if (ownedPages && !ghost && !review && !image && purpose == BraveWebsitePurpose.ANSWER &&
                textSend && permit?.active() == true) BraveTextSendContinuation(permit) else null
    }
}

/** Exact request/mount ownership. An outgoing host cannot retire its replacement. */
internal class BraveTextPageLifetime(private val current: () -> Boolean, private val mayRetain: () -> Boolean,
    private val dispose: () -> Unit) : AutoCloseable {
    private var mount: Any? = null
    private var retained = false
    private var closed = false
    fun attach(owner: Any): Boolean {
        if (closed || !current()) { close(); return false }
        mount = owner; retained = false
        return true
    }
    fun owns(owner: Any): Boolean = !closed && mount === owner
    fun active(): Boolean {
        if (closed) return false
        if (!current() || mount == null && (!retained || !mayRetain())) { close(); return false }
        return true
    }
    fun retain(): Boolean {
        if (closed || !current() || !mayRetain()) { close(); return false }
        retained = true
        return true
    }
    fun detach(owner: Any): Boolean {
        if (mount !== owner) return true
        mount = null
        return retain()
    }
    override fun close() {
        if (closed) return
        closed = true; mount = null; retained = false; dispose()
    }
}

/** The Request owns one application-context GET text page, without Activity/Compose callbacks.
 * Reattachment never loads again. Images, form activation and Ghost retain their existing browser path.
 */
internal class BraveOwnedTextPage(context: Context, private val broker: BraveWebsiteBroker,
    private val request: BraveWebsiteBroker.Request) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private var closed = false
    private var initialized = false
    private var reader: BraveWebsiteDomReader? = null
    private val lifetime = BraveTextPageLifetime({ broker.current(request) }, { broker.backgroundEligible(request) }, ::destroy)
    val view: WebView
    private val poll = object : Runnable {
        override fun run() { if (!closed && lifetime.active()) main.postDelayed(this, 250) }
    }

    init {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(eligible(broker, request)) { "Only this approved, leased text answer may own a retained page" }
        val app = WorkspaceStore.base(context) as? Application ?: error("An application context is required")
        view = WebView(app)
        try {
            // Profile attachment precedes all settings, clients and network loads.
            check(BrowserPrivacy.attach(view, request.sessionId, ::close)) { "The temporary browser profile is unavailable" }
            view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.setSupportMultipleWindows(false)
            GuardClient.configure(view)
            view.webViewClient = object : GuardClient() {
                override fun shouldInterceptRequest(view: WebView, target: WebResourceRequest): android.webkit.WebResourceResponse? =
                    if (target.isForMainFrame && !BraveWebsiteContract.publicPage(target.url.toString())) BrowserPrivacy.blockedResponse()
                    else super.shouldInterceptRequest(view, target)
                override fun shouldOverrideUrlLoading(view: WebView, target: WebResourceRequest): Boolean =
                    !BraveWebsiteContract.publicPage(target.url.toString())
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    broker.fail(request, "Brave AI's page stopped. Retry explicitly; nothing was resent.")
                    close()
                    return true
                }
                override fun onReceivedError(view: WebView, target: WebResourceRequest, error: android.webkit.WebResourceError) {
                    if (target.isForMainFrame) broker.fail(request, "Brave AI's page could not load. Nothing was resent.")
                }
            }
            // An immediate host loss may precede AndroidView's first layout. Give
            // this same page a finite viewport; a later mount relayouts without reloading.
            val metrics = app.resources.displayMetrics
            val (width, height) = initialViewport(metrics.widthPixels, metrics.heightPixels)
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            view.loadUrl(AskBraveBrowser.textUrl(requireNotNull(request.prompt))) // Exactly once per Request.
            initialized = true
            check(lifetime.retain()) { "The accepted text reply changed during page startup" }
            BrowserPageTimers.setRunning(view, true)
            reader = BraveWebsiteDomReader(view, broker, request, ownsHost = lifetime::active, retainedTextPage = lifetime::active)
            main.post(poll)
        } catch (failure: Throwable) { close(); throw failure }
    }

    fun attach(owner: Any): WebView {
        check(lifetime.attach(owner)) { "This Brave AI request has retired" }
        (view.parent as? ViewGroup)?.removeView(view)
        BrowserPageTimers.setRunning(view, true)
        if (reader == null) reader = BraveWebsiteDomReader(view, broker, request,
            ownsHost = lifetime::active, retainedTextPage = lifetime::active)
        main.removeCallbacks(poll); main.post(poll)
        return view
    }
    fun detach(owner: Any) {
        if (!lifetime.owns(owner)) return
        (view.parent as? ViewGroup)?.removeView(view)
        if (!lifetime.detach(owner)) broker.hostPaused(request)
    }
    fun retain(): Boolean {
        if (!broker.continueInBackground(request) || !lifetime.retain()) return false
        // A ViewGroup context can retain its Activity even though the WebView context is Application.
        (view.parent as? ViewGroup)?.removeView(view)
        return true
    }
    override fun close() { lifetime.close() }
    private fun destroy() {
        if (closed) return
        closed = true; main.removeCallbacks(poll); reader?.close(); reader = null
        if (initialized) broker.cancel(request)
        BrowserPageTimers.release(view); BrowserPrivacy.release(view)
        (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading(); view.destroy()
    }
    companion object {
        internal fun initialViewport(width: Int, height: Int): Pair<Int, Int> = width.coerceIn(320, 2048) to height.coerceIn(480, 4096)
        fun eligible(broker: BraveWebsiteBroker, request: BraveWebsiteBroker.Request): Boolean =
            request.textDelivery == BraveTextDelivery.GET && broker.backgroundEligible(request)
    }
}
