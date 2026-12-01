package com.plasticbuild.ripple

import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.net.URLDecoder

/** Query-only, cookie-free rendered image results. No arbitrary page or script state is read. */
internal object RenderedImagePage {
    val SOURCES = setOf(OnlineSource.BRAVE, OnlineSource.GOOGLE, OnlineSource.DUCKDUCKGO)
    fun url(source: OnlineSource, query: String) = VisualAppearanceLookup.resultsUrl(source, query)
    fun owns(value: String?, source: OnlineSource, query: String): Boolean {
        if (source == OnlineSource.BRAVE) return BraveImagePage.owns(value, query)
        return runCatching {
            val u = URI(value ?: return false)
            if (u.scheme != "https" || u.port != -1 || u.rawUserInfo != null || u.rawFragment != null) return false
            val pairs = u.rawQuery.orEmpty().split('&').map {
                val p = it.split('=', limit = 2)
                URLDecoder.decode(p[0], "UTF-8") to URLDecoder.decode(p.getOrElse(1) { "" }, "UTF-8")
            }
            if (pairs.map { it.first }.distinct().size != pairs.size) return false
            val params = pairs.toMap()
            when (source) {
                OnlineSource.GOOGLE -> u.host == "www.google.com" && u.path == "/search" &&
                    params["q"] == query && params["udm"] == "2" && params.keys.all { it in setOf("q", "udm", "sei", "sg_ss") }
                OnlineSource.DUCKDUCKGO -> u.host == "duckduckgo.com" && u.path == "/" &&
                    params == mapOf("q" to query, "iax" to "images", "ia" to "images")
                else -> false
            }
        }.getOrDefault(false)
    }
    internal fun thumbnailOwned(value: String, source: OnlineSource): Boolean = runCatching {
        if (PublicWebReader.safeUrl(value) == null) return false
        val u = URI(value)
        if (u.scheme != "https" || u.port != -1 || u.rawFragment != null) return false
        when (source) {
            OnlineSource.GOOGLE -> u.host.matches(Regex("encrypted-tbn[0-3]\\.gstatic\\.com")) && u.path == "/images"
            OnlineSource.DUCKDUCKGO -> u.host == "external-content.duckduckgo.com" && u.path == "/iu/"
            else -> false
        }
    }.getOrDefault(false)
    fun parse(raw: String, source: OnlineSource, query: String): BraveImagePage.Observation {
        if (source == OnlineSource.BRAVE) return BraveImagePage.parse(raw, query)
        require(source in SOURCES && raw.length <= 24_000)
        val value = JSONTokener(raw).nextValue()
        val json = when (value) { is JSONObject -> value; is String -> JSONObject(value); else -> error("Invalid image observation") }
        require(json.keys().asSequence().toSet() == setOf("state", "document", "results"))
        val document = (json.get("document") as? Number)?.toDouble() ?: error("Missing document")
        val rows = json.getJSONArray("results"); require(rows.length() <= 6)
        val state = json.getString("state")
        if (state == "bootstrap") { require(document == 0.0 && rows.length() == 0); return BraveImagePage.Observation(null, null) }
        require(document.isFinite() && document > 0)
        if (state != "complete") require(rows.length() == 0)
        val result = when (state) {
            "waiting" -> null
            "unowned" -> VisualAppearanceLookup.SearchBatch(emptyList(), "Image page changed; no unrelated page was read", false)
            "challenge" -> VisualAppearanceLookup.SearchBatch(emptyList(), "Challenge requires opening ${source.title} Images", true)
            "complete" -> {
                val leads = (0 until rows.length()).map { i ->
                    val row = rows.getJSONObject(i)
                    require(row.keys().asSequence().toSet() == setOf("title", "image"))
                    val title = row.get("title") as? String ?: error("Invalid title")
                    val image = row.get("image") as? String ?: error("Invalid image")
                    require(title.length <= 240 && title.none(Char::isISOControl) && thumbnailOwned(image, source))
                    VisualAppearanceLookup.Lead(title.ifBlank { "${source.title} image result" }, url(source, query), image)
                }.distinctBy { it.imageUrl }
                VisualAppearanceLookup.SearchBatch(leads, "Image results checked in ${source.title}; citation links to the results page", true)
            }
            else -> error("Unknown image state")
        }
        return BraveImagePage.Observation(document, result)
    }
    fun script(source: OnlineSource, query: String): String {
        if (source == OnlineSource.BRAVE) return BraveImagePage.script(query)
        require(source in SOURCES)
        val google = source == OnlineSource.GOOGLE
        return """
            (() => {
              const expected=${JSONObject.quote(query)}, google=$google, results=[], documentId=performance.timeOrigin;
              const record=state=>({state,document:documentId,results});
              if(location.href==='about:blank')return {state:'bootstrap',document:0,results};
              const u=new URL(location.href), entries=Array.from(u.searchParams);
              const unique=new Set(entries.map(p=>p[0])).size===entries.length;
              if(!unique||u.protocol!=='https:'||u.username||u.password||u.port||u.hash||u.searchParams.get('q')!==expected||
                (google?(u.hostname!=='www.google.com'||u.pathname!=='/search'||u.searchParams.get('udm')!=='2'||entries.some(p=>!['q','udm','sei','sg_ss'].includes(p[0]))):
                (u.hostname!=='duckduckgo.com'||u.pathname!=='/'||entries.length!==3||u.searchParams.get('ia')!=='images'||u.searchParams.get('iax')!=='images')))return record('unowned');
              const visible=el=>{
                if(!el||!el.isConnected||el.closest('[hidden],[aria-hidden="true"]'))return false;
                for(let n=el;n&&n.nodeType===1;n=n.parentElement){const s=getComputedStyle(n);
                  if(s.display==='none'||s.visibility==='hidden'||Number(s.opacity)===0)return false;}
                const r=el.getBoundingClientRect();return r.width>=40&&r.height>=24&&r.bottom>0&&r.right>0&&r.top<innerHeight&&r.left<innerWidth;
              };
              const body=String(document.body?.innerText||'').slice(0,12000);
              if(document.querySelector('#captcha-form,#challenge-form,iframe[src*="recaptcha"],iframe[src*="hcaptcha"]')||
                 /verify (?:that )?you are human|unusual traffic|complete (?:the|this) captcha|select all squares/i.test(body))return record('challenge');
              for(const im of Array.from(document.images).slice(0,300)){
                if(results.length===6)break;
                if(!visible(im)||!im.complete||im.naturalWidth<64||im.naturalHeight<24)continue;
                if(google?!im.closest('[data-preview-id][data-sv-cpt="4"]'):!im.closest('figure'))continue;
                let src;try{src=new URL(im.currentSrc||im.src,location.href);}catch(_){continue;}
                if(src.protocol!=='https:'||src.port||src.username||src.password||src.hash||src.href.length>2048||
                   (google?(!/^encrypted-tbn[0-3]\.gstatic\.com$/.test(src.hostname)||src.pathname!=='/images'):
                    (src.hostname!=='external-content.duckduckgo.com'||src.pathname!=='/iu/')))continue;
                const title=String(im.alt||'').replace(/[\x00-\x1f\x7f]/g,' ').trim().slice(0,240);
                results.push({title,image:src.href});
              }
              return record(results.length?'complete':'waiting');
            })()
        """.trimIndent()
    }
}
