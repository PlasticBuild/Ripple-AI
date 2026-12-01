package com.plasticbuild.ripple

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.plasticbuild.ripple.ui.SearchBrowser
import kotlinx.coroutines.*
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.net.URLDecoder

/** Closed diagnostic vocabulary: never a URL, query, page string or Throwable. */
internal enum class ImageReadPhase {
    ADMITTED, READER_CREATED, POLL, WAITING_ATTACHMENT, WAITING_DOCUMENT, OWNED_TRANSITION, WAITING_WITNESS, WAITING_RESULTS,
    READ_FINISHED, ADMISSION_OWNER, ADMISSION_SETTINGS, ADMISSION_BUSY, BROKER_TIMEOUT,
    HOST_PAUSED, HOST_DISPOSED, CREATION_OWNER, DUPLICATE_VIEW, VIEW_DISPOSED, OWNER_STOPPED,
    READER_OWNER, CALLBACK_OWNER, READER_TIMEOUT, FOREIGN_NAVIGATION, FORMAT_CHANGED,
}

internal class ImageReadTrace(private val source: OnlineSource, private val publicRequest: Boolean) {
    private val started = SystemClock.uptimeMillis()
    private var emitted = 0
    var polls = 0; private set
    var documentChanges = 0; private set
    var evaluations = 0; private set
    var callbacks = 0; private set
    var stopReason: ImageReadPhase? = null; private set
    fun polled(view: WebView) { polls++; record(ImageReadPhase.POLL, view) }
    fun dispatched() { evaluations++ }
    fun observed() { callbacks++ }
    fun documentChanged(view: WebView) { documentChanges++; record(ImageReadPhase.OWNED_TRANSITION, view) }
    fun record(phase: ImageReadPhase, view: WebView? = null, terminal: Boolean = false) {
        if (terminal) { if (stopReason != null) return; stopReason = phase }
        else if (stopReason != null) return
        val status = DebugDiagnostics.status.value
        if (!publicRequest || !status.enabled || !status.recording || status.privateBlocked || emitted >= 24 && !terminal) return
        emitted++
        // Opt-in journal controls also guard this bounded, numeric-only logcat trace.
        runCatching { Log.w("RippleImageRead", "source=${source.ordinal} phase=${phase.ordinal} n=$emitted polls=$polls " +
            "elapsed=${(SystemClock.uptimeMillis() - started).coerceIn(0, 12_000)} docs=$documentChanges evals=$evaluations callbacks=$callbacks " +
            "attached=${if (view?.isAttachedToWindow == true) 1 else 0} width=${view?.width?.coerceIn(0, 16_384) ?: 0} height=${view?.height?.coerceIn(0, 16_384) ?: 0}") }
    }
}

/** Query-only browser owner. It has no access to chat text or original photos. */
internal class BraveImagesBroker(private val active: () -> Boolean) {
    internal class Request(val query: String, val allowed: () -> Boolean, val source: OnlineSource = OnlineSource.BRAVE,
        publicRequest: Boolean = false) {
        val result = CompletableDeferred<VisualAppearanceLookup.SearchBatch>()
        val session = BrowserPrivacy.openGhostSession()
        val trace = ImageReadTrace(source, publicRequest)
        var view: WebView? = null
    }
    var request by mutableStateOf<Request?>(null); private set
    var lastAdmissionFailure: ImageReadPhase? = null; private set
    fun current(value: Request) = request === value && !value.result.isCompleted && active() &&
        value.allowed() && BrowserPrivacy.isSessionActive(value.session)
    suspend fun search(query: String, allowed: () -> Boolean): VisualAppearanceLookup.SearchBatch = searchSource(OnlineSource.BRAVE, query, allowed)
    suspend fun searchSource(source: OnlineSource, query: String, allowed: () -> Boolean): VisualAppearanceLookup.SearchBatch = withContext(Dispatchers.Main.immediate) {
        check(query.isNotBlank() && query.length <= 240 && query.none(Char::isISOControl))
        require(source in RenderedImagePage.SOURCES)
        val publicRequest = currentCoroutineContext()[GhostOnlinePolicy] != null && !GhostOnlinePolicy.active()
        val refused = when { !active() -> ImageReadPhase.ADMISSION_OWNER; !allowed() -> ImageReadPhase.ADMISSION_SETTINGS
            request != null -> ImageReadPhase.ADMISSION_BUSY; else -> null }
        lastAdmissionFailure = refused
        if (refused != null) {
            ImageReadTrace(source, publicRequest).record(refused, terminal = true)
            return@withContext VisualAppearanceLookup.SearchBatch(emptyList(), "Image browser unavailable; retry from the current chat", false)
        }
        val value = Request(query, allowed, source, publicRequest); request = value
        value.trace.record(ImageReadPhase.ADMITTED)
        try {
            withTimeoutOrNull(12_000) { value.result.await() }
                ?: run {
                    value.trace.record(ImageReadPhase.BROKER_TIMEOUT, value.view, terminal = true)
                    VisualAppearanceLookup.SearchBatch(emptyList(), "${source.title} image lookup timed out; open image results", false)
                }
        } finally { clear(value) }
    }
    fun finish(value: Request, result: VisualAppearanceLookup.SearchBatch) {
        if (current(value)) {
            value.trace.record(ImageReadPhase.READ_FINISHED, value.view, terminal = true)
            value.result.complete(result)
        }
    }
    fun clear(value: Request? = request, reason: ImageReadPhase = ImageReadPhase.OWNER_STOPPED) {
        if (value == null || request !== value) return
        request = null
        if (!value.result.isCompleted) value.trace.record(reason, value.view, terminal = true)
        value.result.complete(VisualAppearanceLookup.SearchBatch(emptyList(), "Image browser unavailable; retry from the current chat", false))
        BrowserPrivacy.closeGhostSession(value.session)
    }
}

@Composable
internal fun BraveImagesHost(broker: BraveImagesBroker, modifier: Modifier = Modifier) {
    val request = broker.request ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateAsState()
    var reader by remember(request) { mutableStateOf<BraveImageReader?>(null) }
    DisposableEffect(request, lifecycle) {
        val watch = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) broker.clear(request, ImageReadPhase.HOST_PAUSED) }
        lifecycle.addObserver(watch)
        onDispose { lifecycle.removeObserver(watch); reader?.close(); broker.clear(request, ImageReadPhase.HOST_DISPOSED) }
    }
    if (!lifecycleState.isAtLeast(Lifecycle.State.RESUMED) || !broker.current(request)) return
    Box(modifier.alpha(0f).zIndex(-1f).clearAndSetSemantics { }) {
        SearchBrowser(RenderedImagePage.url(request.source, request.query), "${request.source.title} Images", true, Modifier.fillMaxSize(),
            onCreated = { view ->
                if (!broker.current(request)) broker.clear(request, ImageReadPhase.CREATION_OWNER)
                else if (request.view != null) broker.clear(request, ImageReadPhase.DUPLICATE_VIEW)
                else {
                    request.view = view
                    // The browser session is a new isolated profile. Reject cookies before document loading.
                    check(BrowserPrivacy.isGhostSession(request.session))
                    BrowserPrivacy.cookies(view).setAcceptCookie(false)
                    BrowserPrivacy.cookies(view).setAcceptThirdPartyCookies(view, false)
                    view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    view.isFocusable = false; view.isFocusableInTouchMode = false; view.clearFocus()
                    view.setOnTouchListener { _, _ -> true }
                    view.setDownloadListener { _, _, _, _, _ -> }
                    reader = BraveImageReader(view, broker, request)
                }
            },
            onDisposed = { view -> if (request.view === view) { reader?.close(); reader = null; broker.clear(request, ImageReadPhase.VIEW_DISPOSED) } },
            chatSessionId = request.session, clearChrome = true, allowFileUploads = false,
            webInteractionEnabled = false, allowAutomaticPageRetry = false)
    }
}

/** Only bounded visible result thumbnails from the exact owned query document are admitted. */
internal object BraveImagePage {
    data class Observation(val document: Double?, val result: VisualAppearanceLookup.SearchBatch?)
    fun url(query: String) = "https://search.brave.com/images?q=${Uri.encode(query)}"
    fun owns(value: String?, query: String): Boolean = runCatching {
        val uri = URI(value ?: return false)
        uri.scheme == "https" && uri.host == "search.brave.com" && uri.port == -1 && uri.rawUserInfo == null &&
            uri.rawFragment == null && uri.path == "/images" && uri.rawQuery.orEmpty().split('&').map { entry ->
                val pair = entry.split('=', limit = 2)
                URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
            } == listOf("q" to query)
    }.getOrDefault(false)
    fun parse(raw: String, query: String): Observation {
        require(raw.length <= 24_000)
        val value = JSONTokener(raw).nextValue()
        val json = when (value) { is JSONObject -> value; is String -> JSONObject(value); else -> error("Invalid image observation") }
        require(json.keys().asSequence().toSet() == setOf("state", "document", "results"))
        val document = (json.get("document") as? Number)?.toDouble() ?: error("Missing document")
        val rows = json.getJSONArray("results"); require(rows.length() <= 6)
        val state = json.getString("state")
        if (state == "bootstrap") { require(document == 0.0 && rows.length() == 0); return Observation(null, null) }
        require(document.isFinite() && document > 0)
        if (state != "complete") require(rows.length() == 0)
        val result = when (state) {
            "waiting" -> null
            "unowned" -> VisualAppearanceLookup.SearchBatch(emptyList(), "Image page changed; no unrelated page was read", false)
            "challenge" -> VisualAppearanceLookup.SearchBatch(emptyList(), "Challenge requires opening Brave Images", true)
            "complete" -> {
                val leads = (0 until rows.length()).map { index ->
                    val row = rows.getJSONObject(index)
                    require(row.keys().asSequence().toSet() == setOf("title", "image"))
                    val title = row.get("title") as? String ?: error("Invalid title")
                    val image = row.get("image") as? String ?: error("Invalid image")
                    require(title.length <= 240 && title.none(Char::isISOControl))
                    require(PublicWebReader.safeUrl(image) != null)
                    val uri = URI(image); require(uri.host == "imgs.search.brave.com" && uri.rawFragment == null)
                    VisualAppearanceLookup.Lead(title.ifBlank { "Brave image result" }, url(query), image)
                }.distinctBy { it.imageUrl }
                VisualAppearanceLookup.SearchBatch(leads, if (leads.isEmpty()) "No readable image results; open Brave Images"
                    else "Image results checked in Brave Images; citation links to the results page", true)
            }
            else -> error("Unknown image state")
        }
        return Observation(document, result)
    }
    fun script(query: String) = """
        (() => {
          const expected=${JSONObject.quote(query)}, results=[], documentId=performance.timeOrigin;
          const record=state=>({state,document:documentId,results});
          if(location.href==='about:blank')return {state:'bootstrap',document:0,results};
          const u=new URL(location.href);
          if(u.origin!=='https://search.brave.com'||u.pathname!=='/images'||u.hash||
             Array.from(u.searchParams).length!==1||u.searchParams.getAll('q').length!==1||u.searchParams.get('q')!==expected)
            return record('unowned');
          const visible=el=>{
            if(!el||!el.isConnected)return false;
            for(let n=el;n&&n.nodeType===1;n=n.parentElement){const s=getComputedStyle(n);
              if(s.display==='none'||s.visibility==='hidden'||Number(s.opacity)===0)return false;}
            const r=el.getBoundingClientRect();return r.width>=40&&r.height>=16&&r.bottom>0&&r.right>0&&r.top<innerHeight&&r.left<innerWidth;
          };
          const body=String(document.body?.innerText||'').slice(0,12000);
          if(/captcha/i.test(document.title)||/verify (?:that )?you are human|request has been flagged|complete (?:the|this) captcha/i.test(body))return record('challenge');
          for(const im of Array.from(document.images).slice(0,200)){
            if(results.length===6)break;
            if(im.parentElement?.tagName!=='DIV'||!im.parentElement.classList.contains('image-wrapper')||
               !visible(im)||!im.complete||im.naturalWidth<64||im.naturalHeight<16)continue;
            let src;try{src=new URL(im.currentSrc||im.src);}catch(_){continue;}
            if(src.protocol!=='https:'||src.hostname!=='imgs.search.brave.com'||src.port||src.username||src.password||src.hash||src.href.length>2048)continue;
            const title=String(im.alt||'').replace(/[\x00-\x1f\x7f]/g,' ').trim().slice(0,240);
            results.push({title,image:src.href});
          }
          return record(results.length?'complete':'waiting');
        })()
    """.trimIndent()
}

internal class BraveImageReader(private val view: WebView, private val broker: BraveImagesBroker,
    private val request: BraveImagesBroker.Request) : AutoCloseable {
    private val deadline = SystemClock.uptimeMillis() + if (request.source == OnlineSource.BRAVE) 10_000 else 7_000
    private var closed = false
    private var inFlight = false
    private var sequence = 0
    private var document: Double? = null
    private var ownedUrl: String? = null
    private var freshDocumentRequired = false
    private var candidateDocument: Double? = null
    private val tick = Runnable { poll() }
    init { request.trace.record(ImageReadPhase.READER_CREATED, view); schedule(0) }
    /** One periodic pump also enforces the original deadline when JavaScript never calls back. */
    private fun schedule(delay: Long = 200) {
        if (closed) return
        view.removeCallbacks(tick)
        view.postDelayed(tick, delay)
    }
    private fun changedDocument(url: String?) {
        sequence++; inFlight = false; document = null; ownedUrl = url
        freshDocumentRequired = true; candidateDocument = null
        request.trace.documentChanged(view)
    }
    private fun fail(detail: String, retryPublicData: Boolean = false, reason: ImageReadPhase = ImageReadPhase.FORMAT_CHANGED) {
        request.trace.record(reason, view, terminal = true)
        broker.finish(request, VisualAppearanceLookup.SearchBatch(emptyList(), detail, false, retryPublicData)); close()
    }
    private fun poll() {
        if (closed) return
        request.trace.polled(view)
        if (!broker.current(request) || request.view !== view) {
            broker.clear(request, ImageReadPhase.READER_OWNER); close(); return
        }
        if (SystemClock.uptimeMillis() >= deadline) {
            fail("${request.source.title} image lookup timed out; open image results",
                request.source != OnlineSource.BRAVE && RenderedImagePage.owns(view.url, request.source, request.query), ImageReadPhase.READER_TIMEOUT)
            return
        }
        val url = view.url
        if (!view.isAttachedToWindow || url == null || url == "about:blank") {
            request.trace.record(if (!view.isAttachedToWindow) ImageReadPhase.WAITING_ATTACHMENT else ImageReadPhase.WAITING_DOCUMENT, view)
            if (ownedUrl != null) changedDocument(null)
            schedule(); return
        }
        if (!RenderedImagePage.owns(url, request.source, request.query)) {
            fail("Image page changed; no unrelated page was read", reason = ImageReadPhase.FOREIGN_NAVIGATION); return
        }
        if (ownedUrl != null && ownedUrl != url) changedDocument(url)
        else if (ownedUrl == null) ownedUrl = url
        if (inFlight) { schedule(); return }
        inFlight = true
        val at = ++sequence
        request.trace.dispatched()
        view.evaluateJavascript(RenderedImagePage.script(request.source, request.query)) { raw ->
            if (closed || sequence != at) return@evaluateJavascript
            request.trace.observed()
            inFlight = false
            if (!broker.current(request) || request.view !== view) {
                broker.clear(request, ImageReadPhase.CALLBACK_OWNER); close(); return@evaluateJavascript
            }
            val currentUrl = view.url
            if (currentUrl == null || currentUrl == "about:blank") {
                changedDocument(null); return@evaluateJavascript
            }
            if (!RenderedImagePage.owns(currentUrl, request.source, request.query)) {
                fail("Image page changed; no unrelated page was read", reason = ImageReadPhase.FOREIGN_NAVIGATION)
                return@evaluateJavascript
            }
            if (currentUrl != url) {
                // Keep the same query owner and deadline, but discard this old document's data.
                changedDocument(currentUrl); return@evaluateJavascript
            }
            try {
                val observed = RenderedImagePage.parse(raw, request.source, request.query)
                // Empty terminal observations (including challenge/unowned) admit no photos.
                // Finish them immediately; a fresh-document witness must never turn an
                // already-observed challenge into a later timeout/public-data retry.
                val emptyTerminal = observed.result?.takeIf { it.results.isEmpty() }
                if (emptyTerminal != null) { broker.finish(request, emptyTerminal); close(); return@evaluateJavascript }
                // A callback can run before an overdue pump; it shares the exact original
                // deadline. Empty terminal challenge/unowned observations above never retry.
                if (SystemClock.uptimeMillis() >= deadline) {
                    fail("${request.source.title} image lookup timed out; open image results",
                        request.source != OnlineSource.BRAVE, ImageReadPhase.READER_TIMEOUT)
                    return@evaluateJavascript
                }
                if (observed.document == null) {
                    if (document != null || candidateDocument != null) changedDocument(currentUrl)
                    request.trace.record(ImageReadPhase.WAITING_DOCUMENT, view)
                    return@evaluateJavascript
                }
                if (freshDocumentRequired) {
                    if (candidateDocument != observed.document) {
                        candidateDocument = observed.document
                        request.trace.record(ImageReadPhase.WAITING_WITNESS, view)
                        return@evaluateJavascript
                    }
                    document = observed.document; candidateDocument = null; freshDocumentRequired = false
                } else if (document == null) document = observed.document
                else if (document != observed.document) {
                    // A same-URL reload must also retire its old data. Confirm the new numeric
                    // document identity with another fresh observation before admitting results.
                    changedDocument(currentUrl); candidateDocument = observed.document
                    return@evaluateJavascript
                }
                if (observed.result != null) { broker.finish(request, observed.result); close() }
                else request.trace.record(ImageReadPhase.WAITING_RESULTS, view)
            } catch (_: Exception) {
                fail("${request.source.title} image page format changed; open image results", request.source != OnlineSource.BRAVE)
            }
        }
        // The callback never reposts: waiting observations cannot multiply queued polls.
        schedule()
    }
    override fun close() { if (!closed) { closed = true; sequence++; view.removeCallbacks(tick) } }
}
