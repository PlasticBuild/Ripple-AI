package com.plasticbuild.ripple

import android.os.SystemClock
import android.view.View
import android.webkit.WebView
import org.json.JSONTokener
import org.json.JSONObject

/** Test-only pinned production reader adapter. Its only behavioral addition is the same-document marker
 * checked atomically around every unchanged public DOM read; native ownership/deadline/decoding stay exact. */
internal class SyntheticBravePassiveReader(private val view: WebView, private val broker: BraveWebsiteBroker,
    private val request: BraveWebsiteBroker.Request, private val documentMarker: String, private val ownsHost: () -> Boolean = { true }) : AutoCloseable {
    private val diagnostics = BraveReaderDiagnostics(view.context, broker.ghost)
    private var closed = false
    private var serial = 0
    private var flight = false
    private var attachedOnce = view.isAttachedToWindow
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { attachedOnce = true }
        override fun onViewDetachedFromWindow(v: View) {
            if (!closed && attachedOnce) { if (ownsHost()) broker.cancel(request); close() }
        }
    }
    private val deadline = SystemClock.uptimeMillis() + 90_000
    private val poll = Runnable { inspect() }
    private val timeout = Runnable {
        if (!closed) { if (ownsHost()) { diagnostics.timedOut(); broker.fail(request, "Ask Brave did not finish in time. Retry the message.") }; close() }
    }
    init {
        view.addOnAttachStateChangeListener(attachment)
        view.post(poll); view.postDelayed(timeout, 90_000)
    }
    private fun inspect() {
        if (closed) return
        if (!ownsHost()) { close(); return }
        if (!broker.current(request)) { broker.cancel(request); close(); return }
        if (SystemClock.uptimeMillis() >= deadline) { diagnostics.timedOut(); broker.fail(request, "Ask Brave did not finish in time. Retry the message."); close(); return }
        // AndroidView.factory creates this reader before mounting its returned WebView.
        // Initial attachment may wait only within the original deadline; a later detach retires the owner.
        if (!view.isAttachedToWindow) {
            diagnostics.waiting("attachment")
            if (attachedOnce) { broker.cancel(request); close() } else view.postDelayed(poll, 300)
            return
        }
        attachedOnce = true
        if (request.manual || request.automaticPaused || flight) { view.postDelayed(poll, 300); return }
        val url = view.url
        if (url == null || url == "about:blank") { diagnostics.waiting("page"); view.postDelayed(poll, 300); return }
        if (!BraveWebsiteContract.publicPage(url)) { broker.fail(request, "Ask Brave navigated away. Continue in its website; no unrelated page was read."); close(); return }
        diagnostics.waitingForFirstCallback()
        flight = true
        val ticket = ++serial
        view.evaluateJavascript("(()=>{const key=${JSONObject.quote(documentMarker)};" +
            "if(!Object.prototype.hasOwnProperty.call(document,key)||document[key]!==true)return {state:'refused',reason:'page_origin'};" +
            "return " + BraveWebsiteContract.readerScript(requireNotNull(request.prompt), request.purpose) + ";})()") { raw ->
            if (closed || ticket != serial) return@evaluateJavascript
            if (!ownsHost()) { close(); return@evaluateJavascript }
            flight = false
            if (!broker.current(request)) { broker.cancel(request); close(); return@evaluateJavascript }
            if (request.manual || request.automaticPaused || view.url != url || !BraveWebsiteContract.publicPage(view.url)) {
                view.postDelayed(poll, 300); return@evaluateJavascript
            }
            try {
                if (raw.length > BraveWebsiteContract.MAX_RECORD * 6) throw IllegalArgumentException("oversized result")
                val decoded = JSONTokener(raw).nextValue()
                val record = when (decoded) { is JSONObject -> decoded; is String -> JSONObject(decoded); else -> null }
                when (record?.optString("state")) {
                    "complete" -> { val reply = BraveWebsiteContract.reply(record.toString()); diagnostics.finished(DiagnosticEvent.BRAVE_READ_COMPLETE); broker.accept(request, reply); close(); return@evaluateJavascript }
                    "refused" -> { diagnostics.finished(DiagnosticEvent.BRAVE_READ_REFUSED); broker.fail(request, BraveWebsiteContract.refusalMessage(record.optString("reason"))); close(); return@evaluateJavascript }
                    "waiting" -> diagnostics.waiting(record.optString("phase"))
                }
            } catch (_: Exception) { diagnostics.finished(DiagnosticEvent.BRAVE_READ_FORMAT); broker.fail(request, "The Ask Brave page format changed. Open the website to continue."); close(); return@evaluateJavascript }
            view.postDelayed(poll, 300)
        }
    }
    override fun close() { if (!closed) { closed = true; serial++; flight = false; view.removeCallbacks(poll); view.removeCallbacks(timeout); view.removeOnAttachStateChangeListener(attachment) } }
}
