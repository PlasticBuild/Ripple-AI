package com.plasticbuild.ripple

import org.json.JSONObject
import org.json.JSONTokener

/** Only public rendered controls observed by the owner; no API, cookies or hidden site state. */
internal object DuckAiWebsiteActions {
    val labels = mapOf("gpt-6-luna" to "6 Luna", "gpt-5.4-mini" to "5.4 mini", "claude-haiku-4-5" to "Haiku 4.5",
        "mistral-small-2603" to "Mistral", "tinfoil/gpt-oss-120b" to "gpt-oss", "tinfoil/gemma4-31b" to "Gemma")
    data class Probe(val document: Long, val composer: String, val model: String, val send: Boolean, val ask: Boolean,
        val accepted: Boolean, val attach: Boolean, val preview: Boolean, val previewWidth: Int, val previewHeight: Int,
        val userCount: Int, val userImageCount: Int, val modelRow: Int)
    fun unwrap(raw: String): String? = runCatching { when (val value = JSONTokener(raw).nextValue()) {
        is String -> value; is JSONObject -> value.toString(); else -> null
    } }.getOrNull()
    fun parseProbe(raw: String): Probe? = runCatching {
        require(raw.length <= 64_000)
        val row = JSONObject(requireNotNull(unwrap(raw)))
        require(row.keys().asSequence().toSet() == setOf("document", "composer", "model", "send", "ask", "accepted", "attach", "preview", "previewWidth", "previewHeight", "userCount", "userImageCount", "modelRow"))
        fun flag(key: String) = row.get(key) as? Boolean ?: error("Wrong flag")
        val document = (row.get("document") as? Number)?.toDouble() ?: error("No document")
        require(document.isFinite() && document > 0 && document <= Long.MAX_VALUE.toDouble() && document % 1.0 == 0.0)
        val composer = row.get("composer") as? String ?: error("No composer"); require(composer.length <= 48_000)
        val model = row.get("model") as? String ?: error("No model"); require(model.length <= 100)
        val width = row.get("previewWidth") as? Int ?: error("No width")
        val height = row.get("previewHeight") as? Int ?: error("No height")
        require(width in 0..8192 && height in 0..8192)
        val users = row.get("userCount") as? Int ?: error("No users")
        val userImages = row.get("userImageCount") as? Int ?: error("No user images")
        require(users in 0..1000 && userImages in 0..20)
        val modelRow = row.get("modelRow") as? Int ?: error("No row state"); require(modelRow in -1..2)
        Probe(document.toLong(), composer, model, flag("send"), flag("ask"), flag("accepted"), flag("attach"), flag("preview"), width, height, users, userImages, modelRow)
    }.getOrNull()

    private val helpers = """
        const visible=e=>{if(!e||e.closest('[hidden],[aria-hidden="true"],[inert]'))return false;const s=getComputedStyle(e),r=e.getBoundingClientRect();return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;};
        const owned=location.protocol==='https:'&&['duck.ai','www.duck.ai'].includes(location.hostname)&&(!location.port||location.port==='443')&&location.pathname==='/'&&!location.username&&!location.password;
        const fields=[...document.querySelectorAll('textarea[aria-label="Ask anything privately"],textarea[aria-label="Reply to Duck.ai"]')].filter(visible);
        const pickers=[...document.querySelectorAll('[data-testid="model-picker-button"]')].filter(visible);
        const model=pickers.length===1?(pickers[0].innerText||pickers[0].textContent||'').trim():'';
        const result=(status,reason=null)=>{const row={status,document:Math.floor(performance.timeOrigin)};if(reason)row.reason=reason;return JSON.stringify(row);};
        const blocked=reason=>result('BLOCKED',reason);
    """.trimIndent()

    fun probeScript(filename: String = "", modelId: String = DuckAiWebsiteContract.DEFAULT_MODEL): String {
        require(modelId in labels)
        return """
        (()=>{$helpers
          if(!owned||fields.length!==1||pickers.length>1)return 'null';
          const buttons=[...document.querySelectorAll('button[type="submit"]')].filter(visible);
          const send=buttons.filter(b=>b.getAttribute('aria-label')==='Send'),ask=buttons.filter(b=>(b.innerText||b.textContent||'').trim()==='Ask'||b.getAttribute('aria-label')==='Ask');
          const attach=[...document.querySelectorAll('button[data-testid="duckai-attach-button"]')].filter(visible);
          const photos=[...document.querySelectorAll('[data-testid="image-root"][role="button"]')].filter(e=>visible(e)&&!e.closest('[data-testid="user-message"],[data-activeresponse]')&&e.getAttribute('aria-label')===${JSONObject.quote("Open $filename")});
          const root=photos.length===1?photos[0]:null,canvas=root?[...root.querySelectorAll('canvas')]:[],remove=root?[...root.querySelectorAll('button[aria-label="Remove image 1"]')].filter(visible):[];
          const users=[...document.querySelectorAll('[data-testid="user-message"]')].filter(visible),latest=users[users.length-1];
          const rows=[...document.querySelectorAll('[data-testid]')].filter(e=>e.getAttribute('data-testid')===${JSONObject.quote("model-picker-row-$modelId")}&&visible(e));
          return JSON.stringify({document:Math.floor(performance.timeOrigin),composer:fields[0].value,model,
            send:send.length===1&&!send[0].disabled,ask:ask.length===1&&!ask[0].disabled,accepted:send.length===1&&ask.length===0,attach:attach.length===1&&!attach[0].disabled,
            preview:!!root&&canvas.length===1&&remove.length===1&&canvas[0].width>0&&canvas[0].height>0,
            previewWidth:canvas.length===1?canvas[0].width:0,previewHeight:canvas.length===1?canvas[0].height:0,
            userCount:Math.min(users.length,1000),userImageCount:latest?Math.min(20,latest.querySelectorAll('[data-testid="image-root"]').length):0,
            modelRow:rows.length!==1?-1:rows[0].disabled||rows[0].getAttribute('aria-disabled')==='true'?2:rows[0].getAttribute('value')==='1'?1:0});
        })()
    """.trimIndent()
    }

    fun openModel(document: Long) = """(()=>{$helpers if(!owned)return blocked('ORIGIN');if(Math.floor(performance.timeOrigin)!==$document)return blocked('DOCUMENT');if(pickers.length!==1)return blocked('PICKER_COUNT');pickers[0].click();return result('MODEL_OPENED');})()"""
    fun selectModel(document: Long, id: String): String {
        require(id in labels)
        return """(()=>{$helpers if(!owned)return blocked('ORIGIN');if(Math.floor(performance.timeOrigin)!==$document)return blocked('DOCUMENT');const rows=[...document.querySelectorAll('[data-testid]')].filter(e=>e.getAttribute('data-testid')===${JSONObject.quote("model-picker-row-$id")}&&visible(e));if(rows.length!==1)return blocked('MODEL_ROW_COUNT');if(rows[0].getAttribute('aria-disabled')==='true'||rows[0].disabled)return blocked('MODEL_ROW_DISABLED');rows[0].click();return result('MODEL_SELECTED');})()"""
    }
    private fun modelGuard(modelLabel: String, retainedResponse: String?, expectedTitle: String?): String =
        if (retainedResponse == null || expectedTitle == null) "model===${JSONObject.quote(modelLabel)}"
        else "(model===${JSONObject.quote(modelLabel)}||(pickers.length===0&&(()=>{const users=[...document.querySelectorAll('[data-testid=\"user-message\"]')].filter(visible),latest=users[users.length-1];const roots=[...document.querySelectorAll('div[data-activeresponse=\"true\"][id*=\"-assistant-message-\"]')].filter(visible).filter(root=>latest&&latest.compareDocumentPosition(root)===Node.DOCUMENT_POSITION_FOLLOWING);if(roots.length!==1||roots[0].id!==${JSONObject.quote(retainedResponse)})return false;const heading=roots[0].querySelector('[id^=\"heading-\"]');return !!heading&&(heading.textContent||'').trim()===${JSONObject.quote(expectedTitle)};})()))"
    fun fill(document: Long, modelLabel: String, text: String, retainedResponse: String? = null, expectedTitle: String? = null): String {
        require(text.isNotBlank() && text.length <= 48_000)
        return """(()=>{$helpers const expected=${JSONObject.quote(text)};if(!owned)return blocked('ORIGIN');if(Math.floor(performance.timeOrigin)!==$document)return blocked('DOCUMENT');if(fields.length!==1)return blocked('COMPOSER_COUNT');if(!(${modelGuard(modelLabel, retainedResponse, expectedTitle)}))return blocked('MODEL');if(fields[0].disabled)return blocked('COMPOSER_DISABLED');if(fields[0].value&&fields[0].value!==expected)return blocked('COMPOSER_VALUE');if(fields[0].value!==expected){const setter=Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set;setter.call(fields[0],expected);fields[0].dispatchEvent(new Event('input',{bubbles:true}));}return fields[0].value===expected?result('FILLED'):blocked('FILL_VALUE');})()"""
    }
    fun send(document: Long, modelLabel: String, text: String, retainedResponse: String? = null, expectedTitle: String? = null): String {
        require(text.isNotBlank() && text.length <= 48_000)
        // The user's explicit native Send authorizes this one exact website Ask/Send action.
        return """(()=>{$helpers const buttons=[...document.querySelectorAll('button[type="submit"]')].filter(e=>visible(e)&&(e.getAttribute('aria-label')==='Send'||e.getAttribute('aria-label')==='Ask'||(e.innerText||e.textContent||'').trim()==='Ask'));if(!owned)return blocked('ORIGIN');if(Math.floor(performance.timeOrigin)!==$document)return blocked('DOCUMENT');if(fields.length!==1)return blocked('COMPOSER_COUNT');if(!(${modelGuard(modelLabel, retainedResponse, expectedTitle)}))return blocked('MODEL');if(fields[0].value!==${JSONObject.quote(text)})return blocked('COMPOSER_VALUE');if(buttons.length!==1)return blocked('SUBMIT_COUNT');if(buttons[0].disabled||buttons[0].getAttribute('aria-disabled')==='true')return blocked('SUBMIT_DISABLED');buttons[0].click();return result('SUBMITTED');})()"""
    }
    data class AttachmentTarget(val document: Long, val x: Double, val y: Double, val vw: Double, val vh: Double)
    /** Read-only target: the verified native gesture, not JavaScript click(), activates the chooser. */
    fun attachmentTarget(document: Long, modelLabel: String, text: String, retainedResponse: String? = null, expectedTitle: String? = null): String {
        require(text.isNotBlank() && text.length <= 48_000)
        return """
        (()=>{$helpers
          const buttons=[...document.querySelectorAll('button[data-testid="duckai-attach-button"]')].filter(visible);
          const b=buttons.length===1?buttons[0]:null,r=b?b.getBoundingClientRect():null,v=visualViewport;
          const vw=v?v.width:innerWidth,vh=v?v.height:innerHeight,vx=v?v.offsetLeft:0,vy=v?v.offsetTop:0;
          const x=r?r.left+r.width/2-vx:0,y=r?r.top+r.height/2-vy:0,hit=r?document.elementFromPoint(x+vx,y+vy):null;
          const ready=owned&&Math.floor(performance.timeOrigin)===$document&&fields.length===1&&!fields[0].disabled&&fields[0].value===${JSONObject.quote(text)}&&
            (${modelGuard(modelLabel, retainedResponse, expectedTitle)})&&!!b&&!b.disabled&&b.getAttribute('aria-disabled')!=='true'&&x>0&&y>0&&x<vw&&y<vh&&!!hit&&b.contains(hit);
          return JSON.stringify({document:Math.floor(performance.timeOrigin),ready:!!ready,x,y,vw,vh});
        })()
        """.trimIndent()
    }
    fun parseAttachmentTarget(raw: String, expectedDocument: Long): AttachmentTarget? = runCatching {
        require(raw.length <= 4096)
        val row = JSONObject(requireNotNull(unwrap(raw)))
        require(row.keys().asSequence().toSet() == setOf("document", "ready", "x", "y", "vw", "vh"))
        require(row.get("ready") == true)
        fun number(key: String) = (row.get(key) as? Number)?.toDouble()?.also { require(it.isFinite()) } ?: error("Wrong target number")
        val document = number("document")
        require(document > 0 && document % 1.0 == 0.0 && document == expectedDocument.toDouble())
        val target = AttachmentTarget(expectedDocument, number("x"), number("y"), number("vw"), number("vh"))
        require(target.vw in 1.0..8192.0 && target.vh in 1.0..8192.0 && target.x > 0 && target.y > 0 && target.x < target.vw && target.y < target.vh)
        target
    }.getOrNull()
    fun attachmentPoint(first: AttachmentTarget, second: AttachmentTarget, width: Int, height: Int): Pair<Float, Float>? {
        if (first != second || width !in 1..8192 || height !in 1..8192 || first.document <= 0 ||
            !listOf(first.x, first.y, first.vw, first.vh).all { it.isFinite() } || first.vw !in 1.0..8192.0 || first.vh !in 1.0..8192.0 ||
            first.x <= 0 || first.y <= 0 || first.x >= first.vw || first.y >= first.vh) return null
        return (first.x * width / first.vw).toFloat() to (first.y * height / first.vh).toFloat()
    }
    private val actionStatuses = setOf("MODEL_OPENED", "MODEL_SELECTED", "FILLED", "SUBMITTED", "ATTACH_OPENED", "BLOCKED")
    private val blockReasons = setOf("ORIGIN", "DOCUMENT", "PICKER_COUNT", "MODEL_ROW_COUNT", "MODEL_ROW_DISABLED",
        "COMPOSER_COUNT", "MODEL", "COMPOSER_DISABLED", "COMPOSER_VALUE", "FILL_VALUE", "SUBMIT_COUNT", "SUBMIT_DISABLED", "ATTACH_COUNT", "ATTACH_DISABLED")
    data class ActionObservation(val status: String, val reason: String?)
    fun parseAction(raw: String, expectedDocument: Long): ActionObservation? = runCatching {
        require(raw.length <= 1024)
        val row = JSONObject(requireNotNull(unwrap(raw)))
        val keys = row.keys().asSequence().toSet()
        require(keys == setOf("status", "document") || keys == setOf("status", "document", "reason"))
        val document = (row.get("document") as? Number)?.toDouble() ?: error("Wrong document type")
        require(document.isFinite() && document > 0 && document % 1.0 == 0.0 && document == expectedDocument.toDouble())
        val status = row.get("status") as? String ?: error("Wrong status type")
        require(status in actionStatuses)
        val reason = if (row.has("reason")) (row.get("reason") as? String ?: error("Wrong reason type")).also {
            require(status == "BLOCKED" && it in blockReasons)
        } else null
        ActionObservation(status, reason)
    }.getOrNull()
    fun action(raw: String, expectedDocument: Long): String? = parseAction(raw, expectedDocument)?.status
    fun actionFailureDescription(expected: String, result: ActionObservation?): String {
        val stage = when (expected) { "MODEL_OPENED" -> "model picker"; "MODEL_SELECTED" -> "model selection";
            "FILLED" -> "message entry"; "SUBMITTED" -> "Send control"; "ATTACH_OPENED" -> "attachment control"; else -> "page action" }
        val detail = when (result?.reason) {
            "ORIGIN" -> "page changed"; "DOCUMENT" -> "document changed"; "PICKER_COUNT" -> "missing or duplicate model picker"
            "MODEL_ROW_COUNT" -> "missing or duplicate model option"; "MODEL_ROW_DISABLED" -> "model option disabled"
            "COMPOSER_COUNT" -> "missing or duplicate message box"; "MODEL" -> "selected model changed"
            "COMPOSER_DISABLED" -> "message box disabled"; "COMPOSER_VALUE" -> "draft changed"; "FILL_VALUE" -> "draft was not accepted"
            "SUBMIT_COUNT" -> "missing or duplicate Send button"; "SUBMIT_DISABLED" -> "Send button disabled"
            "ATTACH_COUNT" -> "missing or duplicate attachment button"; "ATTACH_DISABLED" -> "attachment button disabled"
            else -> if (result == null) "invalid page acknowledgement" else "unexpected page acknowledgement"
        }
        return "Duck.ai could not verify its $stage ($detail). Nothing was resent."
    }
}
