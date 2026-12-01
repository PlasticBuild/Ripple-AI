package com.plasticbuild.ripple

import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI

/** Only observed Google AI answer cards. These are never input crops or outgoing attachments. */
internal object GoogleAiReturnedImages {
    const val MAX_IMAGES = 4
    const val IMAGE_ONLY_CAPTION = "Google returned photos."
    data class Candidate(val id: String, val thumbnail: String, val publisher: String, val title: String)
    data class Batch(val candidates: List<Candidate>, val attachment: LumoAttachment)
    data class Work(val generation: Long, val request: Long, val revision: Long, val document: Double,
        val response: Long, val imageSet: String, val messageId: String, val answer: String,
        val candidates: List<Candidate>)

    fun parse(value: Any?): List<Candidate> {
        val rows = value as? JSONArray ?: return emptyList()
        if (rows.length() > MAX_IMAGES) return emptyList()
        return (0 until rows.length()).mapNotNull { index -> runCatching {
            val row = rows.getJSONObject(index)
            require(row.keys().asSequence().toSet() == setOf("id", "thumbnail", "publisher", "title"))
            val id = row.get("id") as? String ?: error("Missing image identity")
            val thumbnail = row.get("thumbnail") as? String ?: error("Missing thumbnail")
            val publisher = row.get("publisher") as? String ?: error("Missing publisher")
            val title = row.get("title") as? String ?: error("Missing title")
            require(id.length in 1..160 && id.none(Char::isISOControl))
            require(title.length in 1..160 && title.none(Char::isISOControl))
            require(RenderedImagePage.thumbnailOwned(thumbnail, OnlineSource.GOOGLE))
            require(PublicWebReader.safeUrl(publisher) == publisher)
            val host = URI(publisher).host.lowercase(java.util.Locale.ROOT)
            require(host != "google.com" && !host.endsWith(".google.com") &&
                host != "googleusercontent.com" && !host.endsWith(".googleusercontent.com") &&
                host != "gstatic.com" && !host.endsWith(".gstatic.com"))
            Candidate(id, thumbnail, publisher, title)
        }.getOrNull() }.distinctBy { it.id }.distinctBy { it.thumbnail }
    }

    suspend fun load(candidates: List<Candidate>, allowed: () -> Boolean,
        fetch: suspend (String, () -> Boolean) -> PublicWebBytes = PublicWebReader::fetchImage,
        encode: (ByteArray, () -> Unit) -> String = VisualAppearanceLookup::jpeg): Batch {
        require(candidates.size <= MAX_IMAGES)
        val images = mutableListOf<LumoImage>()
        val accepted = mutableListOf<Candidate>()
        var handedOff = false
        try {
            return withContext(Dispatchers.IO) {
            val owner = currentCoroutineContext()
            fun checkpoint() { owner.ensureActive(); if (!allowed()) throw CancellationException("Google answer owner changed") }
            for (candidate in candidates) {
                checkpoint()
                require(RenderedImagePage.thumbnailOwned(candidate.thumbnail, OnlineSource.GOOGLE) &&
                    PublicWebReader.safeUrl(candidate.publisher) == candidate.publisher)
                var preview: android.graphics.Bitmap? = null
                try {
                    val response = fetch(candidate.thumbnail, allowed)
                    val jpeg = try {
                        checkpoint()
                        if (response.status != 200) throw IOException("Photo preview unavailable")
                        require(response.contentType.substringBefore(';').lowercase(java.util.Locale.ROOT) in
                            setOf("image/jpeg", "image/png", "image/webp"))
                        encode(response.bytes, ::checkpoint)
                    } finally { response.bytes.fill(0) }
                    checkpoint()
                    val bytes = Base64.decode(jpeg, Base64.DEFAULT)
                    try {
                        require(bytes.size in 1..PublicWebReader.MAX_IMAGE_BYTES)
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        require(bounds.outWidth in 1..512 && bounds.outHeight in 1..512)
                        preview = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("Invalid preview")
                    } finally { bytes.fill(0) }
                    checkpoint()
                    images += LumoImage(jpeg, preview)
                    accepted += candidate
                    preview = null
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { checkpoint() /* One unavailable photo never hides Google's answer. */ }
                finally { preview?.let { if (!it.isRecycled) it.recycle() } }
            }
            checkpoint()
            Batch(accepted.toList(), LumoAttachment("Google AI returned photos", images.toList()))
            }.also { handedOff = true }
        } finally { if (!handedOff) images.forEach { it.preview?.let { bitmap -> if (!bitmap.isRecycled) bitmap.recycle() } } }
    }

    /** Public Google answer cards observed for lion, DDR4 and AK-47, 2026-10-25/26. */
    val dom = """
        let pool=window.__rippleGoogleAnswerNodes;
        if(!pool||pool.document!==document||!(pool.ids instanceof WeakMap)){
          pool={document,ids:new WeakMap(),next:0};window.__rippleGoogleAnswerNodes=pool;
        }
        const nodeStamp=node=>{if(!node)return 0;let id=pool.ids.get(node);if(!id&&pool.next<10000){id=++pool.next;pool.ids.set(node,id);}return id||0;};
        const copies=Array.from(column.querySelectorAll('button[aria-label="Copy text"]')).filter(visible),copy=copies[copies.length-1];
        const response=nodeStamp(copy),images=[];
        let answerRoot=null;
        for(let n=copy&&copy.parentElement;n&&n!==column;n=n.parentElement){
          if(n.hasAttribute('data-container-id')&&Array.from(n.querySelectorAll('button[aria-label="Copy text"]')).filter(visible).length===1&&
             n.querySelector('[data-sn-container][data-viewer-group][data-ignore-copy]')){answerRoot=n;break;}
        }
        let imageSet='';
        if(answerRoot&&!stopping&&!Array.from(answerRoot.querySelectorAll('textarea,input[type="file"],form,[contenteditable="true"]')).some(visible)){
          const groups=Array.from(answerRoot.querySelectorAll('[data-sn-container][data-viewer-group][data-ignore-copy]')).filter(visible),group=groups[groups.length-1];
          if(group){
            const publicUrl=raw=>{if(typeof raw!=='string'||raw.length>2048||/[\x00-\x20\\]/.test(raw))return null;try{
              const u=new URL(raw);return u.protocol==='https:'&&!u.username&&!u.password&&!u.hash&&(!u.port||u.port==='443')?u:null;
            }catch(_){return null;}};
            const tuple=v=>Array.isArray(v)&&v.length===3&&publicUrl(v[0])&&Number.isInteger(v[1])&&Number.isInteger(v[2])&&v[1]>0&&v[2]>0&&v[1]<=100000&&v[2]<=100000;
            for(const card of Array.from(group.querySelectorAll('[role="list"] [role="listitem"] [role="button"][data-im]')).slice(0,24)){
              if(images.length===4)break;
              if(!visible(card)||card.closest('form,nav,header,[role="navigation"],[role="banner"]'))continue;
              const imgs=Array.from(card.querySelectorAll('img')).filter(visible);if(imgs.length!==1)continue;
              const img=imgs[0],src=img.currentSrc||img.src||'';
              if(!img.complete||img.naturalWidth<96||img.naturalHeight<96||img.naturalWidth>8192||img.naturalHeight>8192)continue;
              if(src.startsWith('data:')&&(!/^data:image\/(jpeg|png|webp);base64,/.test(src)||src.length>700000))continue;
              let data;const raw=card.getAttribute('data-im')||'';if(raw.length>4096)continue;try{data=JSON.parse(raw);}catch(_){continue;}
              if(!Array.isArray(data)||data.length<5||data.length>12||typeof data[1]!=='string'||data[1].length<1||data[1].length>160||!tuple(data[2])||!tuple(data[3]))continue;
              const thumb=publicUrl(data[2][0]);if(!['encrypted-tbn0.gstatic.com','encrypted-tbn1.gstatic.com','encrypted-tbn2.gstatic.com','encrypted-tbn3.gstatic.com'].includes(thumb.hostname)||thumb.pathname!=='/images')continue;
              if(!src.startsWith('data:')&&src!==thumb.href)continue;
              const meta=data.filter(v=>v&&typeof v==='object'&&!Array.isArray(v)&&Object.prototype.hasOwnProperty.call(v,'2003'));
              if(meta.length!==1)continue;const attribution=meta[0]['2003'];
              // Google's image identity and publisher identity are different. The attribution
              // belongs to this exact card's data-im tuple; equality rejects valid live cards.
              if(!Array.isArray(attribution)||attribution.length<4||attribution.length>64||
                 typeof attribution[1]!=='string'||attribution[1].length<1||attribution[1].length>160||/[\x00-\x20\x7f]/.test(attribution[1]))continue;
              const page=publicUrl(attribution[2]),title=typeof attribution[3]==='string'?attribution[3].replace(/[\x00-\x1f\x7f]/g,' ').trim().slice(0,160):'';
              if(!page||!title||page.hostname==='google.com'||page.hostname.endsWith('.google.com')||page.hostname==='googleusercontent.com'||page.hostname.endsWith('.googleusercontent.com')||page.hostname==='gstatic.com'||page.hostname.endsWith('.gstatic.com'))continue;
              if(!images.some(v=>v.id===data[1]||v.thumbnail===thumb.href))images.push({id:data[1],thumbnail:thumb.href,publisher:page.href,title});
            }
            if(images.length)imageSet=String(nodeStamp(group))+':'+images.map(v=>v.id).join('|');
          }
        }
    """.trimIndent()
}

/** Request identity is independent of answer text; old complete DOM cannot settle a new Send. */
internal class GoogleAiImageFence {
    data class Snapshot(val document: Double, val response: Long, val answer: String, val imageSet: String)
    var generation = 0L; private set
    var request = 0L; private set
    private var enabled = true
    private var waiting = false
    private var progressed = false
    private var baseline: Snapshot? = null
    private var last: Snapshot? = null
    var current: GoogleAiReturnedImages.Work? = null; private set
    @Synchronized fun remember(value: Snapshot) { last = value }
    @Synchronized fun sent() { generation++; request++; enabled = true; waiting = true; progressed = false; baseline = last; current = null }
    @Synchronized fun cancel() { generation++; enabled = false; current = null }
    @Synchronized fun hold() { generation++; current = null }
    @Synchronized fun reset() { generation++; request++; enabled = true; waiting = false; progressed = false; baseline = null; last = null; current = null }
    @Synchronized fun observe(value: Snapshot, complete: Boolean): Boolean {
        last = value
        if (!complete) { if (waiting) progressed = true; return true }
        val old = baseline
        if (waiting && old != null && !progressed && value.document == old.document &&
            value.response == old.response && value.answer == old.answer) return false
        waiting = false
        return true
    }
    @Synchronized fun work(revision: Long, value: Snapshot, messageId: String, candidates: List<GoogleAiReturnedImages.Candidate>): GoogleAiReturnedImages.Work? {
        if (!enabled || waiting || candidates.isEmpty() || value.response <= 0 || value.imageSet.isBlank()) return null
        val old = baseline
        if (request > 0 && old != null && old.document == value.document && old.imageSet.isNotBlank() && old.imageSet == value.imageSet) return null
        val next = GoogleAiReturnedImages.Work(generation, request, revision, value.document, value.response, value.imageSet, messageId, value.answer, candidates)
        if (current != next) current = next
        return current
    }
    @Synchronized fun owns(work: GoogleAiReturnedImages.Work): Boolean = enabled && current === work && generation == work.generation && request == work.request &&
        last?.let { it.document == work.document && it.response == work.response &&
            it.answer == work.answer && it.imageSet == work.imageSet } == true
}
