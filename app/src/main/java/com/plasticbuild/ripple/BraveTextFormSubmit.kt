package com.plasticbuild.ripple

import android.os.SystemClock
import android.webkit.WebView
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI

/** One approved empty-field mutation; all later polls are passive. There are no native send/notice controls. */
internal object BraveTextFormPolicy {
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
            // Match the unchanged reader's visible top-level rounds and visible owned questions.
            // Keep the stricter ancestor-aware visibility above for field/notice controls.
            const readable=e=>{if(!e||!e.isConnected||!e.getClientRects().length)return false;const s=getComputedStyle(e);return s.display!=='none'&&s.visibility!=='hidden'&&s.opacity!=='0';};
            const rounds=Array.from(document.querySelectorAll('.tap-round')).filter(e=>readable(e)&&(!e.parentElement||!e.parentElement.closest('.tap-round'))),r=rounds.length===1?rounds[0]:null;
            const owned=e=>r&&e.closest('.tap-round')===r;
            const questions=r?Array.from(r.querySelectorAll('.message.user .user-bubble-text')).filter(e=>readable(e)&&owned(e)):[];
            // Entrance frames can briefly hide the round/question; only this marked page may wait.
            // Multiple visible top-level rounds remain contradictory, even though r is null.
            if(Object.prototype.hasOwnProperty.call(document,marker)&&document[marker]===true&&(rounds.length===0||(r&&questions.length===0)))return out('settling');
            const uniqueOwnedRound=!!r&&questions.length===1;
            const busyTrue=!!r&&[...r.querySelectorAll('.reasoning[aria-busy="true"]')].some(owned);
            const busyFalse=!!r&&[...r.querySelectorAll('.reasoning[aria-busy="false"]')].some(owned);
            const retry=!!r&&[...r.querySelectorAll('.tap-round-footer button[aria-label="Try again"]')].some(e=>visible(e)&&owned(e));
            const stops=[...document.querySelectorAll('button')].filter(e=>visible(e)&&/^(stop|stop generating)$/i.test(e.getAttribute('aria-label')||e.innerText.trim()));
            return JSON.stringify({state:'blocked_prior_round',rounds:rounds.length,userBubbles:questions.length,
              exactQuestions:questions.filter(e=>e.innerText.trim()===${JSONObject.quote(prompt)}.trim()).length,
              nonemptyQuestions:questions.filter(e=>e.innerText.trim().length>0).length,visibleQuestions:questions.length,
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

/** Foreground preparation only. Native request ownership and the document claim precede the possible send. */
internal class BraveTextFormSubmit(private val view: WebView, private val prompt: String,
    private val attempt: BraveTextFormState, private val current: () -> Boolean,
    private val activated: () -> Unit, private val attention: (String) -> Unit) : AutoCloseable {
    private var closed = false
    private var serial = 0
    private var inFlight = false
    private var initialDocument: String? = null
    private val deadline = SystemClock.elapsedRealtime() + 25_000
    private val poll = Runnable { inspect() }
    private val timeout = Runnable { if (!closed && current() && !attempt.manualReadingOnly) stop("Brave AI did not activate this request. Open its page to continue; nothing was resent.") else close() }
    init { view.post(poll); view.postDelayed(timeout, 25_000) }
    private fun usable(): Boolean = current() && view.isAttachedToWindow && attempt.owns(view) &&
        !attempt.activated && !attempt.manualReadingOnly && SystemClock.elapsedRealtime() < deadline && AskBraveBrowser.uploadPage(view.url)
    private fun stop(message: String) { close(); attention(message) }
    private fun schedule() { if (!closed) view.postDelayed(poll, 250) }
    private fun inspect() {
        if (closed) return
        if (!current() || !attempt.owns(view) || attempt.activated || attempt.manualReadingOnly) { close(); return }
        if (SystemClock.elapsedRealtime() >= deadline) { stop("Brave AI did not activate this request. Open its page to continue; nothing was resent."); return }
        if (!view.isAttachedToWindow || view.url == null || view.url == "about:blank") { schedule(); return }
        val url = requireNotNull(view.url)
        if (!AskBraveBrowser.uploadPage(url) || runCatching { URI(url).rawQuery != null || URI(url).rawFragment != null }.getOrDefault(true)) {
            stop("Brave AI request page left its fresh public landing document; nothing was resent."); return
        }
        if (initialDocument == null) initialDocument = url
        if (url != initialDocument) { stop("Brave AI request document changed."); return }
        if (!inFlight) inspectDocument(url, allowFill = false)
    }
    private fun inspectDocument(url: String, allowFill: Boolean) {
        val ticket = ++serial; inFlight = true
        evaluate(BraveTextFormPolicy.discovery(prompt, allowFill, attempt.documentMarker)) callback@{ raw ->
            if (closed || ticket != serial) return@callback
            inFlight = false
            if (!current() || !attempt.owns(view) || attempt.manualReadingOnly) { close(); return@callback }
            if (!usable() || view.url != url) { stop("Brave AI request ownership changed; nothing was resent."); return@callback }
            val row = decode(raw) ?: run { stop("Brave AI request page changed."); return@callback }
            when (val state = row.getString("state")) {
                "wait", "settling" -> schedule()
                "ready_to_fill" -> {
                    if (!attempt.fillClaimed && attempt.claimFill(view)) inspectDocument(url, allowFill = true)
                    else schedule() // A claimed request can wait only; a fresh document cannot revive its fill.
                }
                "field_filled" -> {
                    if (attempt.acknowledgeFill(view, row.getInt("roundsBefore"), row.getInt("userBubblesBefore"), row.getBoolean("fieldExact"))) schedule()
                    else stop("Brave AI's field ownership changed; nothing was resent.")
                }
                "blocked_prior_round" -> {
                    val proof = BraveTextFormRoundProof(row.getInt("rounds"), row.getInt("userBubbles"), row.getInt("exactQuestions"),
                        row.getInt("nonemptyQuestions"), row.getInt("visibleQuestions"), row.getBoolean("documentMarked"),
                        row.getBoolean("uniqueOwnedRound"), row.getBoolean("activationPresent"), row.getBoolean("attachmentsAbsent"))
                    if (attempt.activate(view, proof)) { close(); activated() }
                    // A question can render before Stop/reasoning. This only waits; it grants no activation or new fill.
                    else if (!proof.activationPresent && attempt.canActivate(view, proof.copy(activationPresent = true))) schedule()
                    else stop("Brave AI has not safely activated this request. Open its page to continue; nothing was resent.")
                }
                "blocked_existing_draft" -> stop("Brave AI already has a draft in this page. Open it to continue; nothing was overwritten or resent.")
                "blocked_field_limit" -> stop("Brave AI limits this text field. Shorten the request or shared history; nothing was sent or truncated.")
                else -> stop("Brave AI's page needs attention. Open it to continue; no verification or notice control was activated.")
            }
        }
    }
    private fun evaluate(script: String, callback: (String) -> Unit) {
        try { view.evaluateJavascript(script) { raw ->
            try { callback(raw) } catch (_: Exception) { stop("Brave AI request inspection failed; nothing was retried.") }
        } } catch (_: Exception) { stop("Brave AI request view became unavailable; nothing was retried.") }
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
