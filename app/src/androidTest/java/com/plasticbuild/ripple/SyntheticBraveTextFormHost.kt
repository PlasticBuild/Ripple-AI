package com.plasticbuild.ripple

import android.os.SystemClock
import android.view.View
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.ui.SearchBrowser
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.lang.ref.WeakReference
import java.util.UUID

/** Test-owned request identity survives host/view remounts; an uncertain send is never retried. */
internal class SyntheticBraveTextFormAttempt(val request: BraveWebsiteBroker.Request) {
    val documentMarker = "__rippleSyntheticForm_" + UUID.randomUUID().toString().replace("-", "")
    private var bound = false
    private var viewOwner = WeakReference<Any>(null)
    var passiveAdopted = false; private set
    var fillClaimed = false; private set
    fun claimFill(view: Any): Boolean {
        if (!owns(view) || fillClaimed || attempted || passiveAdopted || noticeAttempts != 0) return false
        fillClaimed = true // Potential send ownership is consumed before any mutating JavaScript dispatch.
        return true
    }
    fun bind(view: Any): Boolean {
        if (bound) return viewOwner.get() === view
        if (attempted || passiveAdopted) return false
        viewOwner = WeakReference(view); bound = true; return true
    }
    fun owns(view: Any): Boolean = bound && viewOwner.get() === view
    fun canAdopt(view: Any, row: JSONObject): Boolean = owns(view) && fillClaimed && !attempted && !submitted && !passiveAdopted &&
        fieldMutationAcks == 1 && exactFieldAcks == 1 && firstMutationRoundsBefore == 0 &&
        firstMutationUserBubblesBefore == 0 && noticeAttempts == 0 && acceptedNoticeGestures == 0 && runCatching {
            row.getString("state") == "blocked_prior_round" &&
                listOf("rounds", "userBubbles", "exactQuestions", "nonemptyQuestions", "visibleQuestions").all { row.getInt(it) == 1 } &&
                listOf("documentMarked", "uniqueOwnedRound", "activationPresent", "attachmentsAbsent").all { row.getBoolean(it) }
        }.getOrDefault(false)
    fun adopt(view: Any, row: JSONObject): Boolean {
        if (!canAdopt(view, row)) return false
        passiveAdopted = true // Retire preparation before handing over to the read-only adapter.
        return true
    }
    var attempted = false; private set
    var submitted = false; private set
    var noticeAttempts = 0; private set
    var fieldMutationAcks = 0; private set
    var exactFieldAcks = 0; private set
    var firstMutationRoundsBefore = -1; private set
    var firstMutationUserBubblesBefore = -1; private set
    var acceptedNoticeGestures = 0; private set
    fun fieldFilled(roundsBefore: Int, bubblesBefore: Int, exact: Boolean) {
        check(fillClaimed && !attempted && !passiveAdopted && fieldMutationAcks == 0 && roundsBefore in 0..256 && bubblesBefore == 0)
        if (fieldMutationAcks == 0) {
            firstMutationRoundsBefore = roundsBefore; firstMutationUserBubblesBefore = bubblesBefore
        }
        fieldMutationAcks++
        if (exact) exactFieldAcks++
    }
    fun noticeAccepted() { check(acceptedNoticeGestures < noticeAttempts); acceptedNoticeGestures++ }
    fun claimNotice(): Boolean { if (fillClaimed || attempted || passiveAdopted || noticeAttempts >= 2) return false; noticeAttempts++; return true }
    fun claim(): Boolean { if (fillClaimed || attempted || passiveAdopted) return false; attempted = true; return true }
    fun submitted() { check(attempted); submitted = true }
}

/** Android-test-only alternate host. Broker approval, profile and reply reader remain real. */
@Composable
internal fun SyntheticBraveTextFormHost(broker: BraveWebsiteBroker,
    attemptFor: (BraveWebsiteBroker.Request) -> SyntheticBraveTextFormAttempt,
    report: (BraveWebsiteBroker.Request, JSONObject) -> Unit,
    priorRound: (BraveWebsiteBroker.Request, JSONObject) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val host = remember(broker, lifecycle) { BraveWebsiteHostLifecycle(broker, null, lifecycle) }
    DisposableEffect(host) { host.attach(); onDispose { host.close() } }
    val request = host.requestForRendering ?: return
    if (request.prompt == null) return // This exact fixture requires normal no-ask approval.
    val attempt = remember(request) { attemptFor(request) }
    check(attempt.request === request && !broker.ghost && request.imageUpload == null && request.purpose == BraveWebsitePurpose.ANSWER)
    var reader by remember(request) { mutableStateOf<AutoCloseable?>(null) }
    var preparer by remember(request) { mutableStateOf<SyntheticBraveTextFormSubmit?>(null) }
    var nativeView by remember(request) { mutableStateOf<WebView?>(null) }
    fun current(): Boolean = host.current && broker.current(request) && !request.manual && !request.automaticPaused &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && BrowserPrivacy.isGhostSession(request.sessionId) &&
        nativeView?.let(attempt::owns) == true
    DisposableEffect(host, request) { onDispose { host.requestDisposed(request) } }
    SearchBrowser(AskBraveBrowser.LANDING_URL, AskBraveBrowser.NAME, true,
        Modifier.fillMaxSize().zIndex(-1f).alpha(0f).clearAndSetSemantics { },
        onCreated = { view ->
            nativeView = view
            if (!attempt.bind(view)) broker.fail(request, "Synthetic form page ownership changed; nothing was resent.")
            view.setOnTouchListener { _, _ -> true }
            view.isFocusable = false; view.isFocusableInTouchMode = false; view.clearFocus()
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            view.alpha = 0f
        },
        onDisposed = { view -> if (nativeView === view) {
            host.pageDisposed(request); preparer?.close(); preparer = null; reader?.close(); reader = null; nativeView = null
        } },
        chatSessionId = request.sessionId, clearChrome = true, allowFileUploads = false, webInteractionEnabled = false,
        keepRunningWhilePaused = { false },
        onAutomationReady = { view, _ ->
            if (!current() || attempt.fillClaimed || attempt.attempted || attempt.passiveAdopted) {
                broker.fail(request, "Synthetic text-form host cannot restart a prior submission.")
            } else preparer = SyntheticBraveTextFormSubmit(view, requireNotNull(request.prompt), attempt,
                current = ::current,
                submitted = {
                    if (current() && attempt.passiveAdopted) reader =
                        SyntheticBravePassiveReader(view, broker, request, attempt.documentMarker,
                            ownsHost = { host.current && nativeView === view && attempt.owns(view) && attempt.passiveAdopted })
                }, report = { accepted, fieldChars, noticeAttempts ->
                    check(attempt.passiveAdopted && !accepted && attempt.fillClaimed)
                    report(request, JSONObject().put("delivery", "passive_observed")
                        .put("askAttempts", 0).put("gestureAccepted", false)
                        .put("readerStarted", reader != null).put("fieldChars", fieldChars)
                        .put("promptChars", requireNotNull(request.prompt).length)
                        .put("metricsNoticeAttempts", noticeAttempts).put("publicLandingOnly", true))
                }, priorRound = { record -> if (current() && !attempt.attempted) {
                    record.put("fieldMutationAcks", attempt.fieldMutationAcks).put("exactFieldAcks", attempt.exactFieldAcks)
                        .put("firstMutationRoundsBefore", attempt.firstMutationRoundsBefore)
                        .put("firstMutationUserBubblesBefore", attempt.firstMutationUserBubblesBefore)
                        .put("noticeAttempts", attempt.noticeAttempts).put("acceptedNoticeGestures", attempt.acceptedNoticeGestures)
                        .put("askAttempted", attempt.attempted).put("fillClaimed", attempt.fillClaimed)
                    priorRound(request, record)
                } },
                fail = { message -> if (host.current) broker.fail(request, message) })
        })
    DisposableEffect(request) { onDispose { preparer?.close(); reader?.close() } }
}

/** Test-only single-fill policy. After claiming a fill, all polls are passive; there are no native controls. */
internal object SyntheticBraveTextFormPolicy {
    fun discovery(prompt: String, allowFill: Boolean, documentMarker: String): String = """
        (()=>{
          const out=state=>JSON.stringify({state});
          if(location.href==='about:blank')return out('wait');
          const u=new URL(location.href);
          if(u.protocol!=='https:'||u.hostname!=='search.brave.com'||(u.port&&u.port!=='443')||!['/ask','/ask/'].includes(u.pathname)||u.username||u.password||u.search||u.hash)return out('blocked_origin');
          if(document.querySelector('iframe[src*="captcha"],iframe[src*="challenge"],form[action*="login"],form[action*="signin"]'))return out('blocked_verification');
          const visible=e=>{if(!e||!e.isConnected||!e.getClientRects().length||e.closest('[hidden],[aria-hidden="true"],[inert]'))return false;for(let p=e;p;p=p.parentElement){const s=getComputedStyle(p);if(s.display==='none'||s.visibility!=='visible'||+s.opacity===0)return false;}return true;};
          const prior=[...document.querySelectorAll('.tap-round .message.user .user-bubble-text')];
          const marker=${JSONObject.quote(documentMarker)};
          if(prior.length){
            const rounds=[...document.querySelectorAll('.tap-round')],r=rounds.length===1?rounds[0]:null;
            const owned=e=>r&&e.closest('.tap-round')===r;
            const uniqueOwnedRound=!!r&&visible(r)&&prior.length===1&&owned(prior[0]);
            const busyTrue=!!r&&[...r.querySelectorAll('.reasoning[aria-busy="true"]')].some(owned);
            const busyFalse=!!r&&[...r.querySelectorAll('.reasoning[aria-busy="false"]')].some(owned);
            const retry=!!r&&[...r.querySelectorAll('.tap-round-footer button[aria-label="Try again"]')].some(e=>visible(e)&&owned(e));
            const stops=[...document.querySelectorAll('button')].filter(e=>visible(e)&&/^(stop|stop generating)$/i.test(e.getAttribute('aria-label')||e.innerText.trim()));
            return JSON.stringify({state:'blocked_prior_round',rounds:rounds.length,userBubbles:prior.length,
              exactQuestions:prior.filter(e=>e.innerText.trim()===${JSONObject.quote(prompt)}.trim()).length,
              nonemptyQuestions:prior.filter(e=>e.innerText.trim().length>0).length,visibleQuestions:prior.filter(visible).length,
              documentMarked:Object.prototype.hasOwnProperty.call(document,marker)&&document[marker]===true,
              uniqueOwnedRound,activationPresent:(!!r&&!r.classList.contains('is-complete')&&(busyTrue||stops.length===1))||(!!r&&r.classList.contains('is-complete')&&busyFalse&&retry&&stops.length===0),
              attachmentsAbsent:!document.querySelector('.tap-input-image-thumb img,button.tap-input-attachment-dismiss[aria-label="Clear"]')});
          }
          // A claimed document can never be filled again, including after a cleared field or lost callback.
          if(Object.prototype.hasOwnProperty.call(document,marker))return out('settling');
          const fields=[...document.querySelectorAll('textarea#tap-input-field[aria-label="Search"]')].filter(visible);
          const ask=[...document.querySelectorAll('button.tap-input-primary-button[aria-label="Ask"]')].filter(visible);
          if(fields.length>1||ask.length>1)return out('blocked_control_ambiguity');
          if(fields.length!==1||ask.length!==1)return out('wait');
          if(document.querySelector('.tap-input-image-thumb img,button.tap-input-attachment-dismiss[aria-label="Clear"]'))return out('blocked_attachment');
          if([...document.querySelectorAll('div#usage-metrics-notice')].some(visible))return out('blocked_notice_present');
          const field=fields[0],expected=${JSONObject.quote(prompt)};
          if(field.value!=='')return out('blocked_existing_draft');
          if(field.matches(':disabled')||field.readOnly||field.getAttribute('aria-disabled')==='true')return out('wait');
          if(field.maxLength>=0&&expected.length>field.maxLength)return out('blocked_field_limit');
          const rect=field.getBoundingClientRect(),x=rect.left+rect.width/2,y=rect.top+rect.height/2,top=document.elementFromPoint(x,y);
          if(!top||!(top===field||field.contains(top)))return out('wait');
          if(!${allowFill})return out('ready_to_fill');
          const roundsBefore=document.querySelectorAll('.tap-round').length,userBubblesBefore=prior.length;
          if(roundsBefore!==0||userBubblesBefore!==0)return out('blocked_prior_state');
          // This app-owned property is claimed atomically BEFORE the possibly-submitting input event.
          Object.defineProperty(document,marker,{value:true,writable:false,enumerable:false,configurable:false});
          Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(field,expected);
          field.dispatchEvent(new Event('input',{bubbles:true}));
          return JSON.stringify({state:'field_filled',roundsBefore,userBubblesBefore,
            fieldChars:field.value.length,fieldExact:field.value===expected});
        })()
    """.trimIndent()
}

/** Test-only one-fill ownership. There is deliberately no native gesture capability. */
internal class SyntheticBraveTextFormSubmit(private val view: WebView, private val prompt: String,
    private val attempt: SyntheticBraveTextFormAttempt, private val current: () -> Boolean,
    private val submitted: () -> Unit, private val report: (Boolean, Int, Int) -> Unit,
    private val priorRound: (JSONObject) -> Unit, private val fail: (String) -> Unit) : AutoCloseable {
    private var closed = false
    private var serial = 0
    private var inFlight = false
    private var initialDocument: String? = null
    private val deadline = SystemClock.elapsedRealtime() + 25_000
    private val poll = Runnable { inspect() }
    private val timeout = Runnable { if (!closed) stop("Synthetic Ask Brave single-fill page did not activate; nothing was retried.") }
    init { view.post(poll); view.postDelayed(timeout, 25_000) }
    private fun usable(): Boolean = current() && view.isAttachedToWindow && attempt.owns(view) &&
        !attempt.attempted && !attempt.passiveAdopted && SystemClock.elapsedRealtime() < deadline && AskBraveBrowser.uploadPage(view.url)
    private fun stop(message: String) { close(); fail(message) }
    private fun schedule() { if (!closed) view.postDelayed(poll, 250) }
    private fun inspect() {
        if (closed) return
        if (!current() || !attempt.owns(view) || SystemClock.elapsedRealtime() >= deadline || attempt.attempted || attempt.passiveAdopted) {
            stop("Synthetic single-fill ownership ended; nothing was retried."); return
        }
        if (!view.isAttachedToWindow || view.url == null || view.url == "about:blank") { schedule(); return }
        val url = requireNotNull(view.url)
        if (!AskBraveBrowser.uploadPage(url) || runCatching { URI(url).rawQuery != null || URI(url).rawFragment != null }.getOrDefault(true)) {
            stop("Synthetic single-fill page left its fresh public landing document; nothing was resent."); return
        }
        if (initialDocument == null) initialDocument = url
        if (url != initialDocument) { stop("Synthetic single-fill document changed."); return }
        if (!inFlight) inspectDocument(url, allowFill = false)
    }
    private fun inspectDocument(url: String, allowFill: Boolean) {
        val ticket = ++serial; inFlight = true
        evaluate(SyntheticBraveTextFormPolicy.discovery(prompt, allowFill, attempt.documentMarker)) callback@{ raw ->
            if (closed || ticket != serial) return@callback
            inFlight = false
            if (!usable() || view.url != url) { stop("Synthetic single-fill ownership changed."); return@callback }
            val row = decode(raw) ?: run { stop("Synthetic single-fill page changed."); return@callback }
            when (val state = row.getString("state")) {
                "wait", "settling" -> schedule()
                "ready_to_fill" -> {
                    if (!attempt.fillClaimed && attempt.claimFill(view)) inspectDocument(url, allowFill = true)
                    else schedule() // A claimed request can wait only; a fresh document cannot revive its fill.
                }
                "field_filled" -> {
                    attempt.fieldFilled(row.getInt("roundsBefore"), row.getInt("userBubblesBefore"), row.getBoolean("fieldExact"))
                    schedule()
                }
                "blocked_prior_round" -> {
                    if (attempt.adopt(view, row)) {
                        row.put("state", "passive_current_round"); priorRound(row)
                        close(); submitted(); report(false, prompt.length, 0)
                    } else {
                        priorRound(row)
                        stop("Synthetic single-fill page needs attention ($state); no extra send was attempted.")
                    }
                }
                else -> stop("Synthetic single-fill page needs attention ($state); no extra send was attempted.")
            }
        }
    }
    private fun evaluate(script: String, callback: (String) -> Unit) {
        try { view.evaluateJavascript(script) { raw ->
            try { callback(raw) } catch (_: Exception) { stop("Synthetic single-fill inspection failed; nothing was retried.") }
        } } catch (_: Exception) { stop("Synthetic single-fill view became unavailable; nothing was retried.") }
    }
    private fun decode(raw: String): JSONObject? = runCatching {
        require(raw.length <= 2048)
        val row = when (val value = JSONTokener(raw).nextValue()) { is JSONObject -> value; is String -> JSONObject(value); else -> error("No record") }
        val state = row.getString("state")
        val counts = setOf("rounds", "userBubbles", "exactQuestions", "nonemptyQuestions", "visibleQuestions")
        val proof = setOf("documentMarked", "uniqueOwnedRound", "activationPresent", "attachmentsAbsent")
        val fields = when (state) {
            "blocked_prior_round" -> counts + proof + "state"
            "field_filled" -> setOf("state", "roundsBefore", "userBubblesBefore", "fieldChars", "fieldExact")
            else -> setOf("state")
        }
        require(row.keys().asSequence().toSet() == fields && state in setOf("wait", "settling", "ready_to_fill", "field_filled", "blocked_origin", "blocked_verification", "blocked_prior_round", "blocked_control_ambiguity", "blocked_attachment", "blocked_notice_present", "blocked_field_limit", "blocked_prior_state", "blocked_existing_draft"))
        if (state == "field_filled") {
            require(row.get("roundsBefore") is Int && row.getInt("roundsBefore") == 0)
            require(row.get("userBubblesBefore") is Int && row.getInt("userBubblesBefore") == 0)
            require(row.get("fieldChars") is Int && row.getInt("fieldChars") in 0..BraveWebsiteContract.MAX_PROMPT)
            require(row.get("fieldExact") is Boolean)
            require(!row.getBoolean("fieldExact") || row.getInt("fieldChars") == prompt.length)
        }
        if (state == "blocked_prior_round") {
            require(counts.all { row.get(it) is Int && row.getInt(it) in 0..256 } && proof.all { row.get(it) is Boolean })
            val bubbles = row.getInt("userBubbles")
            require(row.getInt("rounds") > 0 && bubbles > 0 && row.getInt("exactQuestions") <= row.getInt("nonemptyQuestions"))
            require(row.getInt("nonemptyQuestions") <= bubbles && row.getInt("visibleQuestions") <= bubbles)
        }
        row
    }.getOrNull()
    override fun close() { if (!closed) { closed = true; serial++; inFlight = false; view.removeCallbacks(poll); view.removeCallbacks(timeout) } }
}
