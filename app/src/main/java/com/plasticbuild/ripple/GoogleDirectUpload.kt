package com.plasticbuild.ripple

import android.graphics.PointF
import android.os.SystemClock
import android.webkit.WebView
import org.json.JSONObject

/** Current capture privacy settings permit this crop/provider. This contains no image or cookie data. */
internal object GoogleDirectUploadPolicy {
    enum class Target { CAMERA, UPLOAD, FILE }
    data class Hit(val target: Target, val x: Float, val y: Float)

    fun point(x: Double, y: Double, viewportWidth: Double, viewportHeight: Double,
              viewWidth: Int, viewHeight: Int): PointF? {
        if (listOf(x, y, viewportWidth, viewportHeight).any { !it.isFinite() } ||
            viewportWidth <= 0 || viewportHeight <= 0 || viewWidth <= 0 || viewHeight <= 0 ||
            x <= 0 || y <= 0 || x >= viewportWidth || y >= viewportHeight) return null
        val sx = viewWidth / viewportWidth
        val sy = viewHeight / viewportHeight
        if (kotlin.math.abs(sx - sy) > kotlin.math.max(sx, sy) * .05) return null
        // The discovery script supplies visual-viewport coordinates, not screen coordinates.
        return PointF((x / viewportWidth * viewWidth).toFloat(), (y / viewportHeight * viewHeight).toFloat())
    }

    fun result(url: String?): Boolean {
        if (url == null || url.length > 8192 || !DirectUploadPolicy.allowedOrigin("Google", url)) return false
        val uri = java.net.URI(url!!)
        val resultPath = if (uri.host.equals("lens.google.com", true)) uri.path in setOf("/search", "/v3/results") else uri.path == "/search"
        val session = uri.rawQuery.orEmpty().split('&').any {
            val pair = it.split('=', limit=2)
            pair.size == 2 && pair[0] in setOf("vsrid", "vsint", "lns_vfs", "lns_mode", "gsessionid") && pair[1].isNotBlank()
        }
        return resultPath && session
    }

    /** Read-only discovery. Never supplies bytes, sets a file value, submits a form, or accepts consent. */
    val discovery = """
        (() => {
          const out = status => JSON.stringify({status});
          if (location.protocol !== 'https:' || !['google.com','www.google.com','lens.google.com'].includes(location.hostname) ||
              location.port && location.port !== '443' || location.username || location.password) return out('BLOCKED');
          ${GoogleWebsitePagePolicy.verificationScript}
          if (/captcha|challenge|signin|login|\/sorry(?:\/|$)|\/consent(?:\/|$)/i.test(location.pathname) ||
              rippleGoogleGate.blocked) return out('BLOCKED');
          const v = window.visualViewport;
          const vw = v ? v.width : innerWidth, vh = v ? v.height : innerHeight;
          const vx = v ? v.offsetLeft : 0, vy = v ? v.offsetTop : 0;
          function hit(element, target) {
            if (!element || element.matches(':disabled') || element.closest('[hidden],[aria-hidden="true"],[aria-disabled="true" i],[inert]')) return null;
            for (let ancestor=element; ancestor; ancestor=ancestor.parentElement) if (+getComputedStyle(ancestor).opacity === 0) return null;
            const s = getComputedStyle(element);
            if (s.display === 'none' || s.visibility !== 'visible' || +s.opacity === 0) return null;
            // A wrapped inline upload link has separate hit regions; its bounding-box center may be empty.
            const rects = target === 'UPLOAD' ? [...element.getClientRects()] : [element.getBoundingClientRect()];
            for (const r of rects) {
              if (r.width < 2 || r.height < 2) continue;
              const x = r.left + r.width/2, y = r.top + r.height/2;
              if (x <= vx || y <= vy || x >= vx+vw || y >= vy+vh) continue;
              const top = document.elementFromPoint(x, y);
              if (top && (element === top || element.contains(top))) return {status:target,x:x-vx,y:y-vy,vw,vh};
            }
            return null;
          }
          const compatible = input => !input.matches(':disabled') && !input.closest('[aria-disabled="true" i],[inert]') && !input.hasAttribute('capture') &&
            (!input.accept || input.accept.split(',').some(t => ['*/*','image/*','image/jpeg','image/jpg','.jpg','.jpeg'].includes(t.trim().toLowerCase())));
          const files = [...document.querySelectorAll('input[type="file"]')].filter(compatible);
          const fileHits = [];
          for (const input of files) {
            const own = hit(input, 'FILE');
            if (own) fileHits.push(own);
            else for (const label of input.labels || []) { const h = hit(label, 'FILE'); if (h) fileHits.push(h); }
          }
          if (fileHits.length === 1) return JSON.stringify(fileHits[0]);
          if (fileHits.length > 1) return out('AMBIGUOUS');
          // Localized/unrecognized pages deliberately stay interactive instead of guessing controls.
          const names = new Set(['search by image','search by image with google lens','upload a file']);
          const name = e => (e.getAttribute('aria-label') || e.getAttribute('title') || e.textContent || '').replace(/\s+/g,' ').trim().toLowerCase();
          const recognized = [...document.querySelectorAll('button,[role="button"],a,span,label')]
            .filter(e => names.has(name(e)) && (e.matches('button,[role="button"],a[aria-label],a[title]') || name(e) === 'upload a file'));
          // One exact-name anchor/label may wrap a same-name span. Keep its single native activation target.
          const candidates = recognized.filter(e => !recognized.some(parent => parent !== e && parent.contains(e) && name(parent) === name(e)))
            .map(e => hit(e, name(e) === 'upload a file' ? 'UPLOAD' : 'CAMERA')).filter(Boolean);
          if (candidates.length === 1) return JSON.stringify(candidates[0]);
          return out(candidates.length > 1 ? 'AMBIGUOUS' : 'WAIT');
        })();
    """.trimIndent()
}

/** A page load cannot claim a keyboard. Actual later touch/key/edit accessibility action can. */
internal class CaptureBrowserInputGate {
    var permitted: Boolean = false
        private set
    private var automated = false
    fun documentStarted() { permitted = false }
    fun automatedInput() { permitted = false; automated = true }
    fun userInput() { permitted = true; automated = false }
    fun suppressNavigationGesture(): Boolean = automated
}

/** WebChromeClient has no initiating-frame origin: only an outstanding exact native action may claim. */
internal class GoogleDirectChooserPermit(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private data class Ticket(val generation: Int, val url: String, val until: Long)
    private var ticket: Ticket? = null
    fun arm(generation: Int, url: String) { ticket = Ticket(generation, url, clock() + 5_000) }
    fun clear() { ticket = null }
    fun claim(generation: Int, url: String?): Boolean {
        val current = ticket ?: return false
        ticket = null
        return current.generation == generation && current.url == url && clock() <= current.until
    }
}

/** Bounded, main-thread, exact-view work. Its predicates are rechecked after every async JS result. */
internal class GoogleDirectUploadAutomation(
    private val view: WebView,
    private val upload: DirectImageUpload,
    private val current: () -> Boolean,
    private val touch: (Float, Float) -> Boolean,
    private val state: (State) -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val progress: (GoogleDirectUploadProtocol.Snapshot) -> Unit = {},
) : AutoCloseable {
    enum class State { PREPARING, UPLOADING, FINISHED, ATTENTION }
    private var closed = false
    private var generation = 0
    private var probeSerial = 0
    private var inFlight = false
    private var sent = false
    private var suppliedGeneration = -1
    private var suppliedUrl: String? = null
    private var ready = false
    private var attached = false
    private val chooser = GoogleDirectChooserPermit(clock)
    private val protocol = GoogleDirectUploadProtocol(clock) { receipt ->
        progress(receipt)
        state(when (receipt.phase) {
            GoogleDirectUploadProtocol.Phase.PREPARING, GoogleDirectUploadProtocol.Phase.WAITING_FOR_CHOOSER -> State.PREPARING
            GoogleDirectUploadProtocol.Phase.UPLOADING -> State.UPLOADING
            GoogleDirectUploadProtocol.Phase.RESULT_READY -> State.FINISHED
            GoogleDirectUploadProtocol.Phase.ATTENTION, GoogleDirectUploadProtocol.Phase.STOPPED -> State.ATTENTION
        })
    }
    private val deadline get() = protocol.deadline
    private var pending = false
    private val poll = Runnable { pending = false; inspect() }
    private val timeout = Runnable { if (!closed) attention() }
    val active: Boolean get() = !closed

    init { protocol.start(); schedule(0); view.postDelayed(timeout, 20_000) }

    fun documentChanged() { generation++; probeSerial++; inFlight=false; ready = false; chooser.clear(); schedule(150) }
    fun documentCommitted() { ready = true; schedule(0) }
    fun claimChooser(): Boolean = !closed && !sent && usable() && clock() < deadline && chooser.claim(generation, view.url)
    fun needsAttention(reason: GoogleDirectUploadProtocol.Reason) { if (!closed) attention(reason) }

    fun supplied() {
        if (closed || !protocol.supplied()) return
        sent = true; suppliedGeneration = generation; suppliedUrl = view.url
        chooser.clear()
        view.removeCallbacks(timeout); view.postDelayed(timeout, 60_000)
        schedule(200)
    }

    /** Pause/collapse never starts another click or consumes an old callback on return. */
    fun suspend() { if (!closed) { protocol.stop(); close() } }

    private fun schedule(delay: Long) {
        if (closed || pending) return
        pending = true; view.postDelayed(poll, delay)
    }

    private fun attention(reason: GoogleDirectUploadProtocol.Reason = GoogleDirectUploadProtocol.Reason.PAGE_UNAVAILABLE) {
        if (protocol.poll()) protocol.attention(reason)
        close()
    }
    private fun usable() = current() && view.isAttachedToWindow && view.visibility == android.view.View.VISIBLE && view.windowVisibility == android.view.View.VISIBLE

    private fun inspect() {
        if (closed) return
        if (clock() >= deadline) { attention(); return }
        if (!current()) { attention(); return }
        // AndroidView creates the instance before attachment; only that initial interval may wait.
        if (!attached && !view.isAttachedToWindow) { schedule(250); return }
        if (!usable()) { attention(); return }
        attached = true
        if (inFlight) return // A separate watchdog bounds even a renderer that never answers.
        if (!ready) { schedule(250); return }
        if (!DirectUploadPolicy.allowedOrigin("Google", view.url)) { attention(); return }
        if (sent && GoogleDirectUploadPolicy.result(view.url) && view.progress == 100) {
            protocol.result(); close(); return
        }
        // A completed unfamiliar post-upload document is shown immediately, never mislabeled a result.
        if (sent && view.progress == 100 && (generation > suppliedGeneration || view.url != suppliedUrl)) {
            attention(); return
        }
        val expectedGeneration = generation
        val expectedUrl = view.url
        val width = view.width; val height = view.height; val sx = view.scrollX; val sy = view.scrollY
        val expectedProbe = ++probeSerial
        inFlight = true
        fun endProbe() { if (expectedProbe == probeSerial) inFlight=false }
        view.evaluateJavascript(GoogleDirectUploadPolicy.discovery) { encoded ->
            if (closed || expectedProbe != probeSerial || expectedGeneration != generation) return@evaluateJavascript
            if (!usable() || clock() >= deadline) { attention(); return@evaluateJavascript }
            if (expectedUrl != view.url || width != view.width || height != view.height || sx != view.scrollX || sy != view.scrollY) {
                endProbe(); schedule(250); return@evaluateJavascript
            }
            val value = runCatching { JSONObject(org.json.JSONTokener(encoded).nextValue() as String) }.getOrNull()
                ?: run { attention(); return@evaluateJavascript }
            when (value.optString("status")) {
                "BLOCKED", "AMBIGUOUS" -> attention()
                "CAMERA", "UPLOAD", "FILE" -> {
                    if (sent) { endProbe(); schedule(250); return@evaluateJavascript }
                    val target = GoogleDirectUploadPolicy.Target.valueOf(value.getString("status"))
                    if (protocol.touched(target.name)) { endProbe(); schedule(250); return@evaluateJavascript }
                    val point = GoogleDirectUploadPolicy.point(value.optDouble("x"), value.optDouble("y"),
                        value.optDouble("vw"), value.optDouble("vh"), view.width, view.height)
                    if (point == null) {
                        // Native and visual viewport sizes can settle on different frames after a fold/resize.
                        // Do not click; retry only within the existing independent 20-second deadline.
                        endProbe(); schedule(250); return@evaluateJavascript
                    }
                    if (!upload.canOffer(view.url, "Google") || !current()) { attention(); return@evaluateJavascript }
                    // Re-discover once immediately before input; a resized/scrolled/replaced control is never clicked.
                    view.evaluateJavascript(GoogleDirectUploadPolicy.discovery) verify@{ reencoded ->
                        if (closed || expectedProbe != probeSerial || expectedGeneration != generation) return@verify
                        if (!usable() || clock() >= deadline) { attention(); return@verify }
                        if (expectedUrl != view.url) { endProbe(); schedule(250); return@verify }
                        val again = runCatching { JSONObject(org.json.JSONTokener(reencoded).nextValue() as String) }.getOrNull()
                        if (again == null || again.optString("status") != target.name ||
                            listOf("x", "y", "vw", "vh").any { !again.optDouble(it).isFinite() || kotlin.math.abs(again.optDouble(it) - value.optDouble(it)) > .5 } ||
                            width != view.width || height != view.height || sx != view.scrollX || sy != view.scrollY) {
                            endProbe(); schedule(250); return@verify
                        }
                        endProbe()
                        if (protocol.touched(target.name) || sent) { schedule(250); return@verify }
                        if (!upload.canOffer(view.url, "Google") || !current()) { attention(); return@verify }
                        protocol.touch(target.name, arm = { chooser.arm(generation, expectedUrl!!) },
                            dispatch = { touch(point.x, point.y) }, clear = chooser::clear)
                        if (protocol.snapshot.terminal) { close(); return@verify }
                        schedule(250)
                    }
                }
                "WAIT" -> { endProbe(); schedule(250) }
                else -> attention()
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true; protocol.stop(); generation++; probeSerial++; inFlight=false; chooser.clear()
        view.removeCallbacks(poll); view.removeCallbacks(timeout); pending = false
    }
}
