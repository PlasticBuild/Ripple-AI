package com.plasticbuild.ripple

import java.net.URI
import org.json.JSONObject

/** Duck.ai's rendered website controls observed 2026-10-26; these are not API model identifiers. */
internal object DuckAiWebsiteContract {
    const val NAME = "Duck.ai"
    const val LANDING_URL = "https://duck.ai/"
    const val DEFAULT_MODEL = "gpt-6-luna"
    data class Model(val id: String, val title: String, val imageControl: Boolean, val pdfControl: Boolean)
    val models = listOf(
        Model(DEFAULT_MODEL, "GPT-6 Luna", true, true),
        Model("gpt-5.4-mini", "GPT-5.4 mini", true, true),
        Model("claude-haiku-4-5", "Claude Haiku 4.5", true, true),
        Model("mistral-small-2603", "Mistral Small 4", false, false),
        Model("tinfoil/gpt-oss-120b", "gpt-oss 120B", false, false),
        Model("tinfoil/gemma4-31b", "Gemma 4 31B", true, false),
    )

    fun allowedPage(url: String?): Boolean = runCatching {
        if (url.isNullOrBlank() || url.length > 4096 || url.any(Char::isISOControl)) return false
        val parsed = URI(url)
        parsed.scheme == "https" && parsed.host?.lowercase(java.util.Locale.ROOT) in setOf("duck.ai", "www.duck.ai") &&
            parsed.port in setOf(-1, 443) && parsed.rawUserInfo == null && parsed.rawPath in setOf("", "/") && parsed.rawFragment == null
    }.getOrDefault(false)

    data class Observation(val status: String, val latestUser: String, val responseId: String,
        val answer: String, val model: String, val done: Boolean, val imageCount: Int, val attentionReason: String? = null)

    private val attentionReasons = setOf("ORIGIN", "BLOCKER", "MULTIPLE_RESPONSES", "USER_LIMIT", "RESPONSE_LIMIT")
    fun attentionDescription(reason: String?): String = when (reason) {
        "ORIGIN" -> "unsupported page"
        "BLOCKER" -> "visible challenge or attention dialog"
        "MULTIPLE_RESPONSES" -> "multiple active response containers"
        "USER_LIMIT" -> "user text exceeds the reader limit"
        "RESPONSE_LIMIT" -> "response exceeds the reader limit"
        else -> "unclassified page attention"
    }

    fun parse(raw: String): Observation? = runCatching {
        require(raw.length in 2..120_000)
        val row = JSONObject(raw)
        val base = setOf("status", "latestUser", "responseId", "answer", "model", "done", "imageCount")
        require(row.keys().asSequence().toSet() in setOf(base, base + "attentionReason"))
        fun text(key: String, maximum: Int): String = (row.get(key) as? String ?: error("Wrong field type")).also {
            require(it.length <= maximum && '\u0000' !in it)
        }
        val status = text("status", 20)
        require(status in setOf("READY", "WAIT", "ATTENTION"))
        val reason = if (row.has("attentionReason")) text("attentionReason", 32).also {
            require(status == "ATTENTION" && it in attentionReasons)
        } else null
        val user = text("latestUser", 48_000)
        val response = text("responseId", 160)
        require(response.isBlank() || Regex("[A-Za-z0-9_-]+-assistant-message-[0-9]+-[0-9]+").matches(response))
        val answer = text("answer", 64_000)
        val model = text("model", 100)
        val done = row.get("done") as? Boolean ?: error("Wrong completion type")
        val images = row.get("imageCount") as? Int ?: error("Wrong image count type")
        require(images in 0..100)
        require(!done || status == "READY" && response.isNotBlank() && answer.isNotBlank())
        Observation(status, user, response, answer, model, done, images, reason)
    }.getOrNull()

    /** Reads only the latest visible user turn and active response. No cookies, storage or hidden APIs. */
    val readScript = """
        (() => {
          const blank=(status,reason=null)=>{const value={status,latestUser:'',responseId:'',answer:'',model:'',done:false,imageCount:0};if(reason)value.attentionReason=reason;return JSON.stringify(value);};
          if(location.protocol!=='https:'||!['duck.ai','www.duck.ai'].includes(location.hostname)||
             location.port&&location.port!=='443'||location.pathname!=='/'||location.username||location.password)return blank('ATTENTION','ORIGIN');
          const visible=e=>{if(!e||e.closest('[hidden],[aria-hidden="true"],[inert]'))return false;
            const s=getComputedStyle(e),r=e.getBoundingClientRect();return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;};
          if([...document.querySelectorAll('iframe[src*="captcha"],form[action*="challenge"],[role="alertdialog"]')].some(visible))return blank('ATTENTION','BLOCKER');
          const users=[...document.querySelectorAll('[data-testid="user-message"]')].filter(visible),latest=users[users.length-1];
          // Each historical turn can retain its own active variant. Only the response after
          // the latest visible user belongs to the current turn; sibling variants remain ambiguous.
          const roots=[...document.querySelectorAll('div[data-activeresponse="true"][id*="-assistant-message-"]')].filter(visible)
            .filter(root=>latest&&latest.compareDocumentPosition(root)===Node.DOCUMENT_POSITION_FOLLOWING);
          if(roots.length>1)return blank('ATTENTION','MULTIPLE_RESPONSES');
          function userText(n){if(!n)return '';if(n.nodeType===3)return n.textContent||'';if(n.nodeType!==1||['H3','BUTTON','SVG'].includes(n.tagName)||n.getAttribute('data-testid')==='image-root')return '';return [...n.childNodes].map(userText).join('');}
          const plainUser=node=>userText(node).trim();
          const user=plainUser(users[users.length-1]);if(user.length>48000)return blank('ATTENTION','USER_LIMIT');
          if(!roots.length)return JSON.stringify({status:'WAIT',latestUser:user,responseId:'',answer:'',model:'',done:false,imageCount:0});
          const root=roots[0],heading=root.querySelector('[id^="heading-"]');
          const model=heading?(heading.textContent||'').trim():'';
          const copy=root.querySelector('button[data-copyairesponse="true"]');
          const stopping=[...document.querySelectorAll('button[aria-label="Stop generating"]')].some(visible);
          function walk(n){if(n.nodeType===3)return n.textContent||'';if(n.nodeType!==1)return '';
            const tag=n.tagName;if(['IMG','SVG','SCRIPT','STYLE','BUTTON','INPUT','TEXTAREA','FORM'].includes(tag)||
              n.getAttribute('data-response-heading')!==null||n.getAttribute('data-message-actions')!==null||(n.id||'').startsWith('heading-'))return '';
            if(tag==='BR')return '\n';const body=[...n.childNodes].map(walk).join('');
            if(tag==='PRE')return '\n```\n'+body.trim()+'\n```\n';
            if(tag==='A'){try{const u=new URL(n.getAttribute('href'),location.href);if(['https:','http:'].includes(u.protocol)&&!u.username&&!u.password)return '['+body.trim()+']('+u.href+')';}catch(_){}return body;}
            if(tag==='LI')return '\n• '+body.trim()+'\n';
            if(['P','DIV','SECTION','UL','OL','BLOCKQUOTE','H1','H2','H3','H4','H5','H6'].includes(tag))return '\n'+body+'\n';
            return body;}
          const answer=walk(root).replace(/\n[ \t]+/g,'\n').replace(/\n{3,}/g,'\n\n').trim();
          if(answer.length>64000||model.length>100||root.id.length>160)return blank('ATTENTION','RESPONSE_LIMIT');
          const imageCount=Math.min(100,[...root.querySelectorAll('img')].filter(e=>visible(e)&&e.naturalWidth>=96&&e.naturalHeight>=96).length);
          return JSON.stringify({status:'READY',latestUser:user,responseId:root.id,answer,model,done:!!copy&&visible(copy)&&!stopping&&!!answer,imageCount});
        })();
    """.trimIndent()
}
