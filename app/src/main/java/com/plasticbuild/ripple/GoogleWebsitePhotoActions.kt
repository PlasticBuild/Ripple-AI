package com.plasticbuild.ripple

import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebView
import kotlinx.coroutines.*
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException

/** Google AI composer controls/chip observed on 2026-10-26. No navigation or form/API substitution. */
internal object GoogleWebsitePhotoActions {
    /** Fixed app-owned labels only; never page text, URLs, filenames or cookie data. */
    enum class Reason(val detail: String) {
        NONE(""), INITIAL_DOCUMENT("page is still opening"), ORIGIN("unsupported photo page"),
        VERIFICATION("Google needs verification"), COMPOSER_AMBIGUOUS("multiple photo composers"),
        MULTIPLE_CHIPS("multiple photos in Google's composer"), FOREIGN_CHIP("another photo in Google's composer"),
        IMAGE_MENU_AMBIGUOUS("multiple image menus"), IMAGE_INPUT_COUNT("image chooser changed"),
        IMAGE_INPUT_DISABLED("image chooser disabled"), IMAGE_INPUT_CAPTURE("camera-only image chooser"),
        ATTACH_AMBIGUOUS("multiple attachment controls")
    }
    data class Probe(val state: String, val document: Double, val x: Double, val y: Double,
        val vw: Double, val vh: Double, val chip: String, val reason: Reason = Reason.NONE)
    fun parse(raw: String): Probe = runCatching {
        require(raw.length <= 4096)
        val decoded = JSONTokener(raw).nextValue()
        val row = if (decoded is String) JSONObject(decoded) else decoded as JSONObject
        require(row.keys().asSequence().toSet() == setOf("state", "document", "x", "y", "vw", "vh", "chip", "reason"))
        val state = row.getString("state"); require(state in setOf("WAIT", "ATTACH", "IMAGE", "UPLOADING", "READY", "BLOCKED"))
        val reason = Reason.valueOf(row.getString("reason"))
        require((state == "BLOCKED") == (reason != Reason.NONE))
        val document = row.getDouble("document"); require(document.isFinite() && document > 0)
        val chip = row.getString("chip"); require(chip.length <= 160)
        Probe(state, document, row.getDouble("x"), row.getDouble("y"), row.getDouble("vw"), row.getDouble("vh"), chip, reason)
    }.getOrElse { throw IOException("Google's photo control could not be verified. Nothing was retried.", it) }

    fun probe(filename: String) = """
        (()=>{
          const visible=e=>{if(!e||!e.isConnected||e.closest('[hidden],[aria-hidden="true"],[inert]'))return false;
            for(let n=e;n&&n.nodeType===1;n=n.parentElement){const s=getComputedStyle(n);if(s.display==='none'||s.visibility==='hidden'||Number(s.opacity)===0)return false;}
            const r=e.getBoundingClientRect();return r.width>0&&r.height>0;};
          const v=visualViewport,vw=v?v.width:innerWidth,vh=v?v.height:innerHeight,vx=v?v.offsetLeft:0,vy=v?v.offsetTop:0;
          const result=(state,e=null,chip='',reason='NONE')=>{const r=e?e.getBoundingClientRect():null;return JSON.stringify({state,document:performance.timeOrigin,x:r?r.left+r.width/2-vx:0,y:r?r.top+r.height/2-vy:0,vw,vh,chip,reason});};
          const blocked=reason=>result('BLOCKED',null,'',reason);
          if(location.href==='about:blank')return blocked('INITIAL_DOCUMENT');
          if(location.protocol!=='https:'||!['google.com','www.google.com'].includes(location.hostname)||location.port||location.username||location.password||location.pathname!=='/search'||new URL(location.href).searchParams.get('udm')!=='50')return blocked('ORIGIN');
          ${GoogleWebsitePagePolicy.verificationScript}
          if(rippleGoogleGate.blocked)return blocked('VERIFICATION');
          const fields=[...document.querySelectorAll('textarea[aria-label="Ask anything"]')].filter(visible);
          if(fields.length!==1)return fields.length?blocked('COMPOSER_AMBIGUOUS'):result('WAIT');
          const plate=fields[0].closest('[data-xid="aim-zero-state-input-plate"],[data-xid="aim-mars-input-plate"]');
          if(!plate||!visible(plate))return result('WAIT');
          const chips=[...plate.querySelectorAll('div[role="button"][aria-label]')].filter(e=>visible(e)&&e.querySelector('img'));
          const exact=chips.filter(e=>e.getAttribute('aria-label')===${JSONObject.quote(filename)}&&(!e.hasAttribute('title')||e.getAttribute('title')===${JSONObject.quote(filename)}));
          if(chips.length>1)return blocked('MULTIPLE_CHIPS');
          if(chips.length===1&&exact.length!==1)return blocked('FOREIGN_CHIP');
          if(exact.length===1){const chip=exact[0],imgs=[...chip.querySelectorAll('img')].filter(visible),progress=[...chip.querySelectorAll('[role="progressbar"][aria-label="Uploading file"]')].some(visible);
            if(progress||imgs.length!==1||!imgs[0].complete||imgs[0].naturalWidth<=0||imgs[0].naturalHeight<=0)return result('UPLOADING');
            return result('READY',null,imgs[0].naturalWidth+'x'+imgs[0].naturalHeight);}
          const images=[...document.querySelectorAll('button[role="menuitem"][aria-label="Add images"]')].filter(visible);
          if(images.length>1)return blocked('IMAGE_MENU_AMBIGUOUS');
          if(images.length===1){const files=images[0].querySelectorAll('input[type="file"]');if(files.length!==1)return blocked('IMAGE_INPUT_COUNT');if(files[0].disabled)return blocked('IMAGE_INPUT_DISABLED');if(files[0].hasAttribute('capture'))return blocked('IMAGE_INPUT_CAPTURE');return result('IMAGE',images[0]);}
          const buttons=[...plate.querySelectorAll('button[aria-label="Add files and tools"],button[aria-label="Add files, tools, and select a model"][aria-haspopup="menu"]')].filter(visible);
          return buttons.length===1&&!buttons[0].disabled?result('ATTACH',buttons[0]):buttons.length>1?blocked('ATTACH_AMBIGUOUS'):result('WAIT');
        })()
    """.trimIndent()
}

internal class GooglePhotoFormFailure(val reason: GoogleWebsitePhotoActions.Reason) :
    IOException("Google's photo form needs attention (${reason.detail}). Nothing was retried; your photo is kept in Ripple.")

/** Fixed preparation stages only; never contains page, account, photo or URL data. */
internal enum class GooglePhotoPreparationStage(val description: String) {
    WAITING_FOR_PAGE("opening Google's page"), WAITING_FOR_CONTROLS("waiting for photo controls"),
    OPENING_MENU("opening the photo menu"), WAITING_FOR_CHOOSER("waiting for the photo chooser"),
    WAITING_FOR_CHIP("waiting for the uploaded photo")
}
internal enum class GooglePhotoPreparationWait { TOTAL_BUDGET, PAGE_SCRIPT }
internal data class GooglePhotoPreparationPause(val stage: GooglePhotoPreparationStage, val wait: GooglePhotoPreparationWait) {
    val message: String get() = (if (wait == GooglePhotoPreparationWait.PAGE_SCRIPT)
        "Google's photo controls stopped responding" else "Google did not finish preparing the photo") +
        " while ${stage.description}. Your photo and message are held. Open Google to review the same page; nothing was resent."
}
internal class GooglePhotoPreparationTimeout(val pause: GooglePhotoPreparationPause, cause: Throwable? = null) : IOException(pause.message, cause)

/** Only this outer budget is TOTAL_BUDGET. A nested page-script timeout is distinct.
 * Cancellation of the caller is propagated, never converted into a recoverable hold. */
internal suspend fun awaitGooglePhotoPreparation(timeoutMillis: Long = 90_000L,
    stage: () -> GooglePhotoPreparationStage, prepare: suspend () -> Unit) {
    try {
        val complete = withTimeoutOrNull(timeoutMillis) { prepare(); true }
        if (complete != true) throw GooglePhotoPreparationTimeout(GooglePhotoPreparationPause(stage(), GooglePhotoPreparationWait.TOTAL_BUDGET))
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw GooglePhotoPreparationTimeout(GooglePhotoPreparationPause(stage(), GooglePhotoPreparationWait.PAGE_SCRIPT), timeout)
    }
}

/** One coroutine/chooser lease for an explicitly sent photo, never a retry or a background upload. */
internal class GoogleWebsitePhotoSession(private val photo: GoogleWebsitePhotoUpload, private val pageOwner: Any,
    private val requestPolicy: GoogleRequestPolicy, private val current: () -> Boolean) {
    private val chooser = GoogleDirectChooserPermit()
    private var closed = false
    private var consumed = photo.suppliedTo(pageOwner)
    private var chooserUrl: String? = null
    private var readyStamp: Pair<Double, String>? = null
    private var stage = GooglePhotoPreparationStage.WAITING_FOR_PAGE
    fun close() { closed = true; chooser.clear() }
    fun choose(view: WebView, params: WebChromeClient.FileChooserParams): Uri? {
        if (closed || consumed || !current() || params.isCaptureEnabled || params.mode !in setOf(WebChromeClient.FileChooserParams.MODE_OPEN, WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) ||
            !DirectUploadPolicy.acceptsJpeg(params.acceptTypes) || view.url != chooserUrl || !chooser.claim(0, view.url)) return null
        return try {
            photo.recheck()
            photo.upload.consume(view.url, "Google")?.also { photo.supplied(pageOwner); consumed = true; stage = GooglePhotoPreparationStage.WAITING_FOR_CHIP }
        } catch (_: Exception) {
            // WebChromeClient callbacks must complete with no file after a late
            // cancellation or policy change, rather than throwing into WebView.
            chooser.clear()
            null
        }
    }
    suspend fun run(view: WebView, touch: (Float, Float) -> Boolean) {
        val touched = mutableSetOf<String>(); var document: Double? = null
        var providerSeen = false
        fun changedDocument(): IOException {
            val phase = if (consumed) "after the photo was supplied"
                else if (touched.isNotEmpty()) "after a photo control was used" else "before photo controls were used"
            return IOException("Google's photo page changed $phase. Nothing was retried; your photo is kept in Ripple.")
        }
        suspend fun read(): GoogleWebsitePhotoActions.Probe {
            ensureCurrent(); val url = view.url
            val raw = awaitGoogleScript { callback -> view.evaluateJavascript(GoogleWebsitePhotoActions.probe(photo.upload.fileName)) { callback(it) } }
            ensureCurrent(); if (url != view.url) throw IOException("Google navigated while preparing the photo. Nothing was retried.")
            return GoogleWebsitePhotoActions.parse(raw).also {
                // Initial navigation may pass through trusted Google documents with
                // no usable photo controls. Observe those without adopting their lifetime.
                // Returning to blank after any trusted page is still a terminal departure.
                if (it.reason == GoogleWebsitePhotoActions.Reason.INITIAL_DOCUMENT) {
                    if (providerSeen || consumed || document != null) throw changedDocument()
                    return@also
                }
                if (it.reason != GoogleWebsitePhotoActions.Reason.ORIGIN) {
                    providerSeen = true
                    if (stage == GooglePhotoPreparationStage.WAITING_FOR_PAGE) stage = GooglePhotoPreparationStage.WAITING_FOR_CONTROLS
                }
                if (document != null && document != it.document) throw changedDocument()
                if (document == null && it.reason != GoogleWebsitePhotoActions.Reason.ORIGIN &&
                    (consumed || it.state in setOf("ATTACH", "IMAGE", "UPLOADING", "READY"))) document = it.document
            }
        }
        var attached = false
        try { awaitGooglePhotoPreparation(stage = { stage }) {
            while (true) {
                currentCoroutineContext().ensureActive(); ensureCurrent()
                if (!view.isAttachedToWindow) {
                    if (attached) throw IOException("Google's photo page detached. Nothing was retried.")
                    delay(100); continue
                }
                attached = true
                if (view.visibility != android.view.View.VISIBLE || view.windowVisibility != android.view.View.VISIBLE)
                    throw CancellationException("Google photo page is no longer visible")
                if (document == null && view.url.let { it.isNullOrBlank() || it == "about:blank" }) {
                    if (providerSeen || consumed) throw changedDocument()
                    delay(100); continue
                }
                val value = read()
                if (document == null && value.reason == GoogleWebsitePhotoActions.Reason.INITIAL_DOCUMENT) {
                    delay(100); continue
                }
                when (value.state) {
                    "BLOCKED" -> throw GooglePhotoFormFailure(value.reason)
                    "READY" -> {
                        if (!consumed) throw IOException("An unowned photo is already in Google's composer. Nothing was sent.")
                        val stamp = value.document to value.chip
                        if (readyStamp == stamp) { photo.composerReady(pageOwner, value); return@awaitGooglePhotoPreparation }
                        readyStamp = stamp
                    }
                    "ATTACH", "IMAGE" -> if (!consumed && value.state !in touched) {
                        val again = read()
                        if (again != value) { delay(150); continue }
                        val point = GoogleDirectUploadPolicy.point(value.x, value.y, value.vw, value.vh, view.width, view.height)
                            ?: throw IOException("Google's photo control moved. Nothing was clicked.")
                        ensureCurrent()
                        if (value.state == "IMAGE" && !requestPolicy.claimRequest()) {
                            delay(requestPolicy.remainingMillis().coerceIn(1L, 200L)); continue
                        }
                        stage = if (value.state == "IMAGE") GooglePhotoPreparationStage.WAITING_FOR_CHOOSER else GooglePhotoPreparationStage.OPENING_MENU
                        touched += value.state
                        if (value.state == "IMAGE") { chooserUrl = view.url; chooser.arm(0, requireNotNull(view.url)) }
                        if (!touch(point.x, point.y)) throw IOException("Google's photo control did not accept input. Nothing was retried.")
                    }
                    "UPLOADING" -> { stage = GooglePhotoPreparationStage.WAITING_FOR_CHIP; readyStamp = null }
                    else -> readyStamp = null
                }
                delay(200)
            }
        } } finally { close() }
    }
    private fun ensureCurrent() {
        if (closed || !current()) throw CancellationException("Google photo owner retired")
        photo.recheck()
    }
}
