package com.plasticbuild.ripple

import android.os.SystemClock
import android.view.View
import android.webkit.WebView
import org.json.JSONTokener
import org.json.JSONObject

/** One pending callback at a time; late callbacks cannot answer a later turn or another document. */
internal class BraveWebsiteDomReader(private val view: WebView, private val broker: BraveWebsiteBroker,
    private val request: BraveWebsiteBroker.Request, private val ownsHost: () -> Boolean = { true },
    private val documentMarker: String? = null,
    private val retainedTextPage: (() -> Boolean)? = null) : AutoCloseable {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private fun detachedAllowed() = retainedTextPage?.invoke() == true && broker.backgroundEligible(request)
    private fun schedule(action: Runnable, delay: Long = 0) {
        if (retainedTextPage != null) main.postDelayed(action, delay) else view.postDelayed(action, delay)
    }
    private val diagnostics = BraveReaderDiagnostics(view.context, broker.ghost)
    private var closed = false
    private var serial = 0
    private var flight = false
    private var attachedOnce = view.isAttachedToWindow
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { attachedOnce = true }
        override fun onViewDetachedFromWindow(v: View) {
            if (!closed && attachedOnce && !detachedAllowed()) { if (ownsHost()) broker.cancel(request); close() }
        }
    }
    private val deadline = SystemClock.uptimeMillis() + 90_000
    private val poll = Runnable { inspect() }
    private val timeout = Runnable {
        if (!closed) { if (ownsHost()) { diagnostics.timedOut(); broker.fail(request, "Brave AI did not finish in time. Retry the message.") }; close() }
    }
    init {
        view.addOnAttachStateChangeListener(attachment)
        schedule(poll); schedule(timeout, 90_000)
    }
    private fun inspect() {
        if (closed) return
        if (!ownsHost()) { close(); return }
        if (!broker.current(request)) { broker.cancel(request); close(); return }
        if (SystemClock.uptimeMillis() >= deadline) { diagnostics.timedOut(); broker.fail(request, "Brave AI did not finish in time. Retry the message."); close(); return }
        // AndroidView.factory creates this reader before mounting its returned WebView.
        // Initial attachment may wait only within the original deadline; a later detach retires the owner.
        if (!view.isAttachedToWindow && !detachedAllowed()) {
            diagnostics.waiting("attachment")
            if (attachedOnce) { broker.cancel(request); close() } else schedule(poll, 300)
            return
        }
        attachedOnce = true
        if (request.manual || request.automaticPaused || flight) { schedule(poll, 300); return }
        val url = view.url
        if (url == null || url == "about:blank") { diagnostics.waiting("page"); schedule(poll, 300); return }
        if (!BraveWebsiteContract.publicPage(url)) { broker.fail(request, "Brave AI navigated away. Continue in its website; no unrelated page was read."); close(); return }
        diagnostics.waitingForFirstCallback()
        flight = true
        val ticket = ++serial
        view.evaluateJavascript(BraveWebsiteDocumentGuard.script(requireNotNull(request.prompt), request.purpose, documentMarker)) { raw ->
            if (closed || ticket != serial) return@evaluateJavascript
            if (!ownsHost()) { close(); return@evaluateJavascript }
            flight = false
            if (!broker.current(request)) { broker.cancel(request); close(); return@evaluateJavascript }
            if (request.manual || request.automaticPaused || view.url != url || !BraveWebsiteContract.publicPage(view.url)) {
                schedule(poll, 300); return@evaluateJavascript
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
            } catch (_: Exception) { diagnostics.finished(DiagnosticEvent.BRAVE_READ_FORMAT); broker.fail(request, "The Brave AI page format changed. Open the website to continue."); close(); return@evaluateJavascript }
            schedule(poll, 300)
        }
    }
    override fun close() { if (!closed) { closed = true; serial++; flight = false; main.removeCallbacks(poll); main.removeCallbacks(timeout); view.removeCallbacks(poll); view.removeCallbacks(timeout); view.removeOnAttachStateChangeListener(attachment) } }
}
