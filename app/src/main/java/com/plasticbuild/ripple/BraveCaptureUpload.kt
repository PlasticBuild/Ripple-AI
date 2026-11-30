package com.plasticbuild.ripple

import android.net.Uri
import android.os.SystemClock
import android.webkit.WebChromeClient
import android.webkit.WebView
import org.json.JSONObject
import org.json.JSONTokener

/** Only observed, rendered controls on Brave's public Ask page. No website state or private requests. */
internal object BraveCaptureUploadPolicy {
    fun discovery(prompt: String, supplied: Boolean, metricsNoticeDismissed: Boolean = false, observeTouches: Boolean = false): String = """
        (()=>{
          const out=state=>JSON.stringify({state});
          if(location.href==='about:blank')return out('wait');
          const u=new URL(location.href);
          if(u.protocol!=='https:'||u.hostname!=='search.brave.com'||(u.port&&u.port!=='443')||!['/ask','/ask/'].includes(u.pathname)||u.username||u.password)return out('blocked');
          if(document.querySelector('iframe[src*="captcha"],iframe[src*="challenge"],form[action*="login"],form[action*="signin"]'))return out('blocked');
          if(${observeTouches}){
            const key='__rippleKnownMetricsTouchV1';
            if(!window[key]){
              const counts={pointerdown:0,pointerup:0,touchstart:0,touchend:0,click:0,trusted:0,untrusted:0,lastX:null,lastY:null};
              const watch=e=>{
                const n=document.getElementById('usage-metrics-notice'),target=e.target;
                if(!n||n.tagName!=='DIV'||document.querySelectorAll('div#usage-metrics-notice').length!==1||!target||!n.contains(target)||
                    n.innerText.replace(/\s+/g,' ').trim()!=='Brave Search uses private usage metrics to estimate overall activity and performance. You can turn off this option in Settings. Learn more.'||
                    n.closest('dialog,[role="dialog"],[role="alertdialog"],[aria-modal="true"]')||
                    n.querySelector('input,select,textarea,form,[contenteditable]:not([contenteditable="false"]),[role="switch"],[role="checkbox"],[role="radio"],[role="button"]'))return;
                const buttons=[...n.querySelectorAll('button')];
                if(buttons.length!==1||buttons[0].getAttribute('aria-label')!=='Close'||!(buttons[0]===target||buttons[0].contains(target)))return;
                counts[e.type]=Math.min(32,counts[e.type]+1);
                const trust=e.isTrusted?'trusted':'untrusted';counts[trust]=Math.min(160,counts[trust]+1);
                const point=e.changedTouches&&e.changedTouches[0]||e;
                counts.lastX=Number.isFinite(point.clientX)?point.clientX:null;
                counts.lastY=Number.isFinite(point.clientY)?point.clientY:null;
              };
              for(const type of ['pointerdown','pointerup','touchstart','touchend','click'])document.addEventListener(type,watch,{capture:true,passive:true});
              window[key]=counts;
            }
          }
          const visible=e=>{if(!e||!e.isConnected||!e.getClientRects().length||e.closest('[hidden],[aria-hidden="true"],[inert]'))return false;for(let p=e;p;p=p.parentElement){const s=getComputedStyle(p);if(s.display==='none'||s.visibility!=='visible'||+s.opacity===0)return false;}return true;};
          function hit(e,state,allowMetricsNotice=false){
            if(!visible(e)||e.matches(':disabled')||e.getAttribute('aria-disabled')==='true')return out('wait');
            const v=visualViewport,r=e.getBoundingClientRect(),vx=v?v.offsetLeft:0,vy=v?v.offsetTop:0,vw=v?v.width:innerWidth,vh=v?v.height:innerHeight;
            const x=r.left+r.width/2,y=r.top+r.height/2,top=document.elementFromPoint(x,y);
            if(r.width<2||r.height<2||x<=vx||y<=vy||x>=vx+vw||y>=vy+vh||!top)return out('wait');
            if(!(top===e||e.contains(top))){
              if(allowMetricsNotice){
                const notices=[...document.querySelectorAll('div#usage-metrics-notice')].filter(visible);
                if(notices.length>1)return out('blocked');
                const n=notices[0];
                const known='Brave Search uses private usage metrics to estimate overall activity and performance. You can turn off this option in Settings. Learn more.';
                if(n&&n.contains(top)&&n.innerText.replace(/\s+/g,' ').trim()===known&&
                    !n.closest('dialog,[role="dialog"],[role="alertdialog"],[aria-modal="true"]')&&
                    !n.querySelector('input,select,textarea,form,[contenteditable]:not([contenteditable="false"]),[role="switch"],[role="checkbox"],[role="radio"],[role="button"]')){
                  const buttons=[...n.querySelectorAll('button')];
                  if(buttons.length===1&&buttons[0].getAttribute('aria-label')==='Close')return hit(buttons[0],'metrics_notice');
                }
              }
              return out('wait');
            }
            return JSON.stringify({state,x:x-vx,y:y-vy,vw,vh});
          }
          if(!${supplied}){
            const add=[...document.querySelectorAll('button[aria-label="Add image"]')].filter(visible);
            const input=[...document.querySelectorAll('input[type="file"].tap-image-input[accept="image/*"]')].filter(e=>!e.disabled&&!e.hasAttribute('capture'));
            if(add.length>1||input.length>1)return out('blocked');
            return add.length===1&&input.length===1?hit(add[0],'add',!${metricsNoticeDismissed}):out('wait');
          }
          const images=[...document.querySelectorAll('.tap-input-image-thumb img')].filter(visible);
          const clear=[...document.querySelectorAll('button.tap-input-attachment-dismiss[aria-label="Clear"]')].filter(visible);
          const fields=[...document.querySelectorAll('textarea#tap-input-field[aria-label="Search"]')].filter(visible);
          const ask=[...document.querySelectorAll('button.tap-input-primary-button[aria-label="Ask"]')].filter(visible);
          if(images.length>1||clear.length>1||fields.length>1||ask.length>1)return out('blocked');
          if(images.length!==1||clear.length!==1||fields.length!==1||ask.length!==1||!images[0].complete||images[0].naturalWidth<=0)return out('wait');
          const expected=${JSONObject.quote(prompt)};
          if(fields[0].value!==expected){
            Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(fields[0],expected);
            fields[0].dispatchEvent(new Event('input',{bubbles:true}));
            return out('wait');
          }
          return hit(ask[0],'ask');
        })()
    """.trimIndent()
}

/** One initial Add and at most one late-notice retry; the exact crop can be supplied only once. */
internal class BraveCaptureUpload(private val view: WebView, private val upload: DirectImageUpload,
    private val prompt: String, private val current: () -> Boolean, private val touch: (Float, Float) -> Boolean,
    private val submitted: () -> Unit, private val attention: (String) -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val documentMarker: String? = null,
    private val fileDeliveryReturned: (() -> Boolean)? = null,
    private val submittedCurrent: (() -> Boolean)? = null) : AutoCloseable {
    private var closed = false
    private var serial = 0
    private var inFlight = false
    private var metricsNoticeCloseAttempts = 0
    private var addClicked = false
    private var addAttempts = 0
    private var supplied = false
    private var sent = false
    internal enum class PreparationPhase { UPLOAD_CONTROL, FILE_REQUEST, PHOTO_AND_PROMPT, SUBMISSION }
    internal fun preparationPhase(): PreparationPhase = when {
        sent -> PreparationPhase.SUBMISSION
        supplied -> PreparationPhase.PHOTO_AND_PROMPT
        addClicked -> PreparationPhase.FILE_REQUEST
        else -> PreparationPhase.UPLOAD_CONTROL
    }
    private var initialDocument: String? = null
    private val chooser = GoogleDirectChooserPermit(clock)
    private val deadline = clock() + 25_000
    private val poll = Runnable { inspect() }
    private val timeout = Runnable { if (!closed) recover("Brave AI's upload controls did not become ready. Open the website from the gear menu to continue.") }
    init { BraveCaptureTouchTrace.start(view); view.post(poll); view.postDelayed(timeout, 25_000) }

    fun choose(owner: WebView, params: WebChromeClient.FileChooserParams): Uri? {
        if (closed || owner !== view || !usable() || !addClicked || supplied || sent || params.isCaptureEnabled ||
            params.mode != WebChromeClient.FileChooserParams.MODE_OPEN || !DirectUploadPolicy.acceptsJpeg(params.acceptTypes) ||
            !chooser.claim(0, view.url)) return null
        val image = upload.consume(view.url, AskBraveBrowser.NAME) ?: return null
        supplied = true
        return image
    }

    private fun discovery(supplied: Boolean): String {
        val base = BraveCaptureUploadPolicy.discovery(prompt, supplied, metricsNoticeCloseAttempts >= 2, BuildConfig.DEBUG)
        val marker = documentMarker ?: return base // Existing callers keep their exact script and policy.
        return "(()=>{const key=" + JSONObject.quote(marker) +
            ";if(!Object.prototype.hasOwnProperty.call(document,key)||document[key]!==true)return {state:'blocked'};return " + base + ";})()"
    }
    private fun usable(): Boolean = current() && view.isAttachedToWindow && AskBraveBrowser.uploadPage(view.url) && clock() < deadline
    private fun recover(message: String) { chooser.clear(); attention(message); close() }
    private fun schedule() { if (!closed) view.postDelayed(poll, 250) }
    private fun inspect() {
        if (closed) return
        if (!current() || clock() >= deadline) { recover("Image search paused. Open Brave AI from the gear menu to continue."); return }
        if (!view.isAttachedToWindow || view.url == null || view.url == "about:blank") { schedule(); return }
        if (!AskBraveBrowser.uploadPage(view.url)) { recover("Brave AI navigated away. No further image action was taken."); return }
        if (inFlight || sent) return
        if (supplied && fileDeliveryReturned?.invoke() == false) { schedule(); return }
        val url = view.url ?: return
        if (initialDocument == null) initialDocument = url
        if (url != initialDocument) { recover("Brave AI changed document before submission. Open its website to continue."); return }
        val ticket = ++serial
        val suppliedAtInspection = supplied
        val addClickedAtInspection = addClicked
        val width = view.width; val height = view.height; val sx = view.scrollX; val sy = view.scrollY
        inFlight = true
        view.evaluateJavascript(discovery(suppliedAtInspection)) callback@{ raw ->
            if (closed || ticket != serial) return@callback
            inFlight = false
            if (!usable() || view.url != url) { recover("Image search ownership changed. Select the area again."); return@callback }
            if (supplied != suppliedAtInspection || addClicked != addClickedAtInspection || sent) { schedule(); return@callback }
            val record = decode(raw) ?: run { recover("The Brave AI upload page changed. Open its website to continue."); return@callback }
            BraveCaptureTouchTrace.discovered(view, record.optString("state"))
            when (val action = record.optString("state")) {
                "blocked" -> recover("Brave AI needs attention. Open its website from the gear menu; no verification control was activated.")
                "wait" -> schedule()
                "metrics_notice", "add", "ask" -> {
                    if ((action == "metrics_notice" && (metricsNoticeCloseAttempts >= 2 || supplied)) ||
                        (action == "add" && (addClicked || supplied || addAttempts >= 2)) || (action == "ask" && (!supplied || sent))) { schedule(); return@callback }
                    val point = GoogleDirectUploadPolicy.point(record.optDouble("x"), record.optDouble("y"), record.optDouble("vw"), record.optDouble("vh"), width, height)
                    if (point == null || width != view.width || height != view.height || sx != view.scrollX || sy != view.scrollY) { schedule(); return@callback }
                    inFlight = true
                    view.evaluateJavascript(discovery(suppliedAtInspection)) verify@{ againRaw ->
                        if (closed || ticket != serial) return@verify
                        inFlight = false
                        if (!usable() || view.url != url) { recover("Image search ownership changed. Select the area again."); return@verify }
                        // A genuine chooser can complete while either DOM read is in flight.
                        // Discard its stale action rather than dismissing a notice or rearming Add.
                        if (supplied != suppliedAtInspection || addClicked != addClickedAtInspection || sent) { schedule(); return@verify }
                        val again = decode(againRaw)
                        if (again == null || again.optString("state") != action ||
                            listOf("x", "y", "vw", "vh").any { !again.optDouble(it).isFinite() || kotlin.math.abs(again.optDouble(it) - record.optDouble(it)) > .5 } ||
                            width != view.width || height != view.height || sx != view.scrollX || sy != view.scrollY) { schedule(); return@verify }
                        if (action != "ask" && !upload.canOffer(url, AskBraveBrowser.NAME)) { recover("This selected area has expired. Select it again."); return@verify }
                        if (action == "metrics_notice") {
                            // A dispatched tap is not proof that the notice closed. Re-discover
                            // and double-check the same exact notice before at most one retry.
                            // A late notice may cover Add after its initial gesture. Retire that
                            // unused chooser ticket; only a fresh double-verified Add can rearm it.
                            // Keep the same crop, two-Add limit, and original request deadline.
                            metricsNoticeCloseAttempts++; chooser.clear(); addClicked = false
                        } else if (action == "add") {
                            addAttempts++; addClicked = true; chooser.arm(0, url)
                        } else { chooser.clear() }
                        BraveCaptureTouchTrace.verified(view, action, point.x, point.y)
                        if (action == "ask" && fileDeliveryReturned?.invoke() == false) { recover("This photo delivery did not complete. Nothing was resent."); return@verify }
                        if (!touch(point.x, point.y)) {
                            recover("Brave AI did not accept the native gesture. Open its website from the gear menu to continue.")
                            return@verify
                        }
                        if (action == "ask") {
                            sent = true
                            if (submittedCurrent?.invoke() != false) submitted()
                            else recover("Photo submission ownership changed. Nothing was resent.")
                            close()
                        } else schedule()
                    }
                }
                else -> recover("The Brave AI upload page changed. Open its website to continue.")
            }
        }
    }
    private fun decode(raw: String): JSONObject? = runCatching {
        require(raw.length <= 2048)
        when (val value = JSONTokener(raw).nextValue()) { is JSONObject -> value; is String -> JSONObject(value); else -> null }
    }.getOrNull()
    override fun close() { if (!closed) { closed = true; serial++; inFlight = false; chooser.clear(); view.removeCallbacks(poll); view.removeCallbacks(timeout) } }
}
