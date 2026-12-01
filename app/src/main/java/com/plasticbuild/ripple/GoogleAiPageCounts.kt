package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.Collections

/** Local, manual diagnostics only. No text, URL, image, cookie or provider ID can enter Counts. */
internal object GoogleAiPageCounts {
    private val flags = linkedSetOf("owned", "aiMode", "currentHasImageSession", "blocked",
        "aiEntryHasImageSession", "stopping", "answerRootFound", "answerContainsInput", "copyFound", "candidateRootFound",
        "gateAccountsPage", "gateConsentPage", "gateSorryPage")
    private val counters = linkedMapOf("aiEntryCount" to 128, "composerCount" to 32,
        "mainColumns" to 32, "copyButtons" to 32, "columnViewerGroups" to 32,
        "columnDataImButtons" to 32, "answerViewerGroups" to 32,
        "exactCards" to 24, "genericDataImButtons" to 24, "copyAssociatedDataImButtons" to 24,
        "columnsWithCopy" to 32, "columnsWithVisibleDataIm" to 32, "columnVisibleDataImButtons" to 32,
        "copyAncestorLevels" to 32, "copyAncestorsWithInput" to 32, "copyAncestorsWithCards" to 32,
        "copyAncestorsWithCardsNoInput" to 32, "copyAncestorsSingleCopyCardsNoInput" to 32,
        "copyAncestorsDataContainerSingleCopyCardsNoInput" to 32,
        "gateCaptchaMatched" to 32, "gateCaptchaVisible" to 32,
        "gateConsentMatched" to 32, "gateConsentVisible" to 32)
    private val cardCounters = linkedSetOf("visibleCards", "oneVisibleImg", "completeImg",
        "naturalEligibleImg", "dataJpegPngWebp", "emptySrc", "otherDataSrc", "metadataTooLarge",
        "metadataJson", "metadataArray", "knownThumbnailHost", "uniqueAttribution",
        "matchingAttributionId", "publicPublisher", "outsideInput", "metadataFullyValid", "validMetadataWithUsableImage")

    class Counts internal constructor(flags: Map<String, Boolean>, counters: Map<String, Int>) {
        val flags: Map<String, Boolean> = Collections.unmodifiableMap(LinkedHashMap(flags))
        val counters: Map<String, Int> = Collections.unmodifiableMap(LinkedHashMap(counters))
        fun display(): String = buildString {
            append("Google page counts · local observation\n")
            val priorityFlags = setOf("blocked", "gateAccountsPage", "gateConsentPage", "gateSorryPage",
                "candidateRootFound", "answerRootFound", "answerContainsInput")
            val priorityCounts = setOf("gateCaptchaMatched", "gateCaptchaVisible", "gateConsentMatched", "gateConsentVisible",
                "copyAssociatedDataImButtons", "associated.metadataFullyValid",
                "associated.validMetadataWithUsableImage", "columnDataImButtons", "columnCards.metadataFullyValid",
                "copyAncestorsSingleCopyCardsNoInput", "copyAncestorsDataContainerSingleCopyCardsNoInput")
            this@Counts.flags.filterKeys { it in priorityFlags }.forEach { (key, value) -> append(key).append('=').append(value).append('\n') }
            this@Counts.counters.filterKeys { it in priorityCounts }.forEach { (key, value) -> append(key).append('=').append(value).append('\n') }
            this@Counts.flags.filterKeys { it !in priorityFlags }.forEach { (key, value) -> append(key).append('=').append(value).append('\n') }
            this@Counts.counters.filterKeys { it !in priorityCounts }.forEach { (key, value) -> append(key).append('=').append(value).append('\n') }
            append("Counts do not prove image ingestion, returned-image correctness or a completed request.")
        }
    }

    fun parse(raw: String): Counts {
        require(raw.length in 1..8192)
        val json = when (val decoded = JSONTokener(raw).nextValue()) {
            is JSONObject -> decoded
            is String -> { require(decoded.length <= 8192); JSONObject(decoded) }
            else -> error("Unusable count observation")
        }
        require(json.keys().asSequence().all { it == "schema" || it in setOf("cardCounts", "columnCardCounts", "associatedCardCounts") || it in flags || it in counters })
        require(number(json, "schema", 1) == 1 && json.has("owned"))
        val parsedFlags = linkedMapOf<String, Boolean>()
        val parsedCounts = linkedMapOf<String, Int>()
        flags.filter(json::has).forEach { key -> parsedFlags[key] = json.get(key) as? Boolean ?: error("Invalid count flag") }
        counters.filterKeys(json::has).forEach { (key, limit) -> parsedCounts[key] = number(json, key, limit) }
        for ((field, prefix) in listOf("cardCounts" to "cards", "columnCardCounts" to "columnCards", "associatedCardCounts" to "associated")) {
            if (!json.has(field)) continue
            val cards = json.get(field) as? JSONObject ?: error("Invalid card counts")
            require(cards.keys().asSequence().all { it in cardCounters })
            cardCounters.filter(cards::has).forEach { key -> parsedCounts["$prefix.$key"] = number(cards, key, 24) }
        }
        return Counts(parsedFlags, parsedCounts)
    }

    private fun number(json: JSONObject, key: String, limit: Int): Int {
        val value = json.get(key)
        require(value is Int || value is Long)
        val actual = (value as Number).toLong()
        require(actual in 0..limit.toLong())
        return actual.toInt()
    }

    private fun document(value: Double): String {
        require(value.isFinite() && value > 0)
        return value.toString()
    }
    internal fun scriptForDocument(expected: Double): String = """
        (() => {
          if(performance.timeOrigin!==${document(expected)})return {schema:1,owned:false};
          const observation=(
        $script
          );return observation;
        })()
    """.trimIndent()
    internal fun sameDocumentScript(expected: Double): String = "(()=>performance.timeOrigin===${document(expected)})()"

    /** The private document stamp fences the read but is never returned in the diagnostic result. */
    internal suspend fun capture(expectedDocument: Double, current: () -> Boolean,
        read: suspend (String) -> String): Counts {
        fun check() { if (!current()) throw CancellationException("Google count owner changed") }
        currentCoroutineContext().ensureActive(); check()
        val raw = read(scriptForDocument(expectedDocument))
        currentCoroutineContext().ensureActive(); check()
        val counts = parse(raw)
        val stillCurrent = read(sameDocumentScript(expectedDocument))
        currentCoroutineContext().ensureActive(); check()
        if (stillCurrent != "true") throw IOException("Google count document changed")
        return counts
    }

    // Read-only page/image counts plus the exact shared verification observation; no page actions.
    val script: String = """
// Manual count-only observation. No text/URLs/IDs/images/HTML leave this function.
(() => {
  const out={schema:1,owned:false},current=new URL(location.href);
  ${GoogleWebsitePagePolicy.verificationScript}
  Object.assign(out,{blocked:rippleGoogleGate.blocked,gateAccountsPage:rippleGoogleGate.accountsPage,
    gateConsentPage:rippleGoogleGate.consentPage,gateSorryPage:rippleGoogleGate.sorryPage,
    gateCaptchaMatched:rippleGoogleGate.captchaMatched,gateCaptchaVisible:rippleGoogleGate.captchaVisible,
    gateConsentMatched:rippleGoogleGate.consentMatched,gateConsentVisible:rippleGoogleGate.consentVisible});
  if(current.protocol!=='https:'||current.port||current.username||current.password||
     !['www.google.com','google.com'].includes(current.hostname)||current.pathname!=='/search')return out;
  out.owned=true;
  const hasSession=u=>['vsrid','vsint','lns_vfs','lns_mode','gsessionid'].some(k=>!!u.searchParams.get(k));
  out.aiMode=current.searchParams.get('udm')==='50';out.currentHasImageSession=hasSession(current);
  const bounded=(node,selector,limit=32)=>Array.from(node.querySelectorAll(selector)).slice(0,limit);
  const visible=el=>{
    if(!el||!el.isConnected||el.closest('[hidden],[aria-hidden="true"]'))return false;
    let depth=0;for(let p=el;p&&p.nodeType===1;p=p.parentElement){
      if(++depth>48)return false;const s=getComputedStyle(p);
      if(s.display==='none'||s.visibility==='hidden'||Number(s.opacity)===0)return false;
    }
    const r=el.getBoundingClientRect();return r.width>0&&r.height>0;
  };
  const inputSelector='textarea,input[type="file"],form,[contenteditable="true"]';
  const cardSelector='[role="button"][data-im]';
  const groupSelector='[data-sn-container][data-viewer-group][data-ignore-copy]';
  const publicUrl=raw=>{
    if(typeof raw!=='string'||raw.length>2048||/[\x00-\x20\\]/.test(raw))return null;
    try{const u=new URL(raw);return u.protocol==='https:'&&!u.username&&!u.password&&!u.hash&&(!u.port||u.port==='443')?u:null;}catch(_){return null;}
  };
  const tuple=v=>Array.isArray(v)&&v.length===3&&publicUrl(v[0])&&Number.isInteger(v[1])&&Number.isInteger(v[2])&&v[1]>0&&v[2]>0&&v[1]<=100000&&v[2]<=100000;
  const summarize=cards=>{
    const c={visibleCards:0,oneVisibleImg:0,completeImg:0,naturalEligibleImg:0,dataJpegPngWebp:0,emptySrc:0,otherDataSrc:0,
      metadataTooLarge:0,metadataJson:0,metadataArray:0,knownThumbnailHost:0,uniqueAttribution:0,
      matchingAttributionId:0,publicPublisher:0,outsideInput:0,metadataFullyValid:0,validMetadataWithUsableImage:0};
    for(const card of cards){
      if(!visible(card))continue;c.visibleCards++;
      const outside=!card.closest('form,nav,header,[role="navigation"],[role="banner"]');if(outside)c.outsideInput++;
      const imgs=bounded(card,'img',3).filter(visible);let src='',imageReady=false;
      if(imgs.length===1){
        c.oneVisibleImg++;const im=imgs[0];src=im.currentSrc||im.src||'';
        if(im.complete)c.completeImg++;
        const dimensions=im.naturalWidth>=96&&im.naturalHeight>=96&&im.naturalWidth<=8192&&im.naturalHeight<=8192;
        if(dimensions)c.naturalEligibleImg++;imageReady=im.complete&&dimensions;
        if(!src)c.emptySrc++;else if(/^data:image\/(jpeg|png|webp);base64,/.test(src))c.dataJpegPngWebp++;else if(src.startsWith('data:'))c.otherDataSrc++;
      }
      const raw=card.getAttribute('data-im')||'';if(raw.length>4096){c.metadataTooLarge++;continue;}
      let data;try{data=JSON.parse(raw);c.metadataJson++;}catch(_){continue;}
      if(!Array.isArray(data)||data.length<5||data.length>12)continue;c.metadataArray++;
      const thumb=Array.isArray(data[2])?publicUrl(data[2][0]):null;
      const known=thumb&&/^encrypted-tbn[0-3]\.gstatic\.com${'$'}/.test(thumb.hostname)&&thumb.pathname==='/images';
      if(known)c.knownThumbnailHost++;
      const meta=data.filter(v=>v&&typeof v==='object'&&!Array.isArray(v)&&Object.prototype.hasOwnProperty.call(v,'2003'));
      if(meta.length!==1)continue;c.uniqueAttribution++;
      const a=meta[0]['2003'];if(!Array.isArray(a)||a.length<4||a.length>64)continue;
      if(a[1]===data[1])c.matchingAttributionId++;
      const page=publicUrl(a[2]);
      const publisher=page&&!/(^|\.)(google|googleusercontent|gstatic)\.com${'$'}/.test(page.hostname);
      if(publisher)c.publicPublisher++;
      const title=typeof a[3]==='string'?a[3].replace(/[\x00-\x1f\x7f]/g,' ').trim().slice(0,160):'';
      if(typeof data[1]!=='string'||data[1].length<1||data[1].length>160||!tuple(data[2])||!tuple(data[3])||
         !known||a[1]!==data[1]||!publisher||!title)continue;
      c.metadataFullyValid++;
      const srcValid=src.startsWith('data:')?(/^data:image\/(jpeg|png|webp);base64,/.test(src)&&src.length<=700000):src===thumb.href;
      if(outside&&imageReady&&srcValid)c.validMetadataWithUsableImage++;
    }
    return c;
  };
  const ai=bounded(document,'a[href]',128).filter(a=>visible(a)&&(a.getAttribute('aria-label')||a.textContent||'').trim().toLowerCase()==='ai mode').map(a=>{
    try{const u=new URL(a.href);return u.origin===current.origin&&u.pathname==='/search'&&u.searchParams.get('udm')==='50'?u:null;}catch(_){return null;}
  }).filter(Boolean);
  out.aiEntryCount=ai.length;out.aiEntryHasImageSession=ai.some(hasSession);
  out.stopping=bounded(document,'button[aria-label="Stop"]').some(visible);
  out.composerCount=bounded(document,'textarea[aria-label="Ask anything"]').filter(visible).length;
  const cols=bounded(document,'[data-container-id="main-col"]').filter(visible),col=cols[cols.length-1];
  out.mainColumns=cols.length;if(!col)return out;
  out.columnsWithCopy=cols.filter(n=>bounded(n,'button[aria-label="Copy text"]').some(visible)).length;
  out.columnsWithVisibleDataIm=cols.filter(n=>bounded(n,cardSelector).some(visible)).length;
  const copies=bounded(col,'button[aria-label="Copy text"]').filter(visible),copy=copies[copies.length-1];
  out.copyButtons=copies.length;out.copyFound=!!copy;
  out.columnViewerGroups=bounded(col,groupSelector).filter(visible).length;
  const generic=bounded(col,cardSelector);out.columnDataImButtons=generic.length;
  out.columnVisibleDataImButtons=generic.filter(visible).length;
  out.columnCardCounts=summarize(generic.slice(0,24));
  let legacyRoot=null,candidate=null,depth=0;
  const ancestors={copyAncestorLevels:0,copyAncestorsWithInput:0,copyAncestorsWithCards:0,
    copyAncestorsWithCardsNoInput:0,copyAncestorsSingleCopyCardsNoInput:0,copyAncestorsDataContainerSingleCopyCardsNoInput:0};
  for(let n=copy&&copy.parentElement;n&&n!==col&&++depth<=32;n=n.parentElement){
    ancestors.copyAncestorLevels++;
    const input=!!n.querySelector(inputSelector),cards=bounded(n,cardSelector),single=bounded(n,'button[aria-label="Copy text"]').filter(visible).length===1;
    if(input)ancestors.copyAncestorsWithInput++;
    if(cards.length){
      ancestors.copyAncestorsWithCards++;
      if(!input){ancestors.copyAncestorsWithCardsNoInput++;
        if(single){ancestors.copyAncestorsSingleCopyCardsNoInput++;
          if(n.hasAttribute('data-container-id')){ancestors.copyAncestorsDataContainerSingleCopyCardsNoInput++;if(!candidate)candidate=n;}
        }
      }
    }
    if(!legacyRoot&&n.hasAttribute('data-container-id')&&single&&n.querySelector(groupSelector))legacyRoot=n;
  }
  Object.assign(out,ancestors);
  out.candidateRootFound=!!candidate;
  out.copyAssociatedDataImButtons=candidate?Math.min(24,bounded(candidate,cardSelector,24).length):0;
  out.associatedCardCounts=summarize(candidate?bounded(candidate,cardSelector,24):[]);
  out.answerRootFound=!!legacyRoot;
  out.answerContainsInput=legacyRoot?!!legacyRoot.querySelector(inputSelector):false;
  const groups=legacyRoot?bounded(legacyRoot,groupSelector).filter(visible):[],group=groups[groups.length-1];
  out.answerViewerGroups=groups.length;
  const exact=group?bounded(group,'[role="list"] [role="listitem"] [role="button"][data-im]',24):[];
  out.exactCards=exact.length;out.genericDataImButtons=group?bounded(group,cardSelector,24).length:0;
  out.cardCounts=summarize(exact);
  return out;
})()

    """.trimIndent()
}
