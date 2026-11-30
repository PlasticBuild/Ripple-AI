package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import org.json.JSONObject
import java.io.Closeable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor

/** Session-scoped page pixels only. No documents, OCR text or request identifiers are persisted. */
internal class PdfNativeOcr(
    val engine: PdfOcrSettings.Engine,
    private val recognize: (Bitmap, String) -> List<OcrWord>?,
    private val timeoutMillis: Long = TIMEOUT_MS,
) : Closeable {
    data class Response(val status: Int, val bytes: ByteArray = byteArrayOf())
    private class Cancelled : IOException()
    private class Active(val id: String, val thread: Thread) {
        val cancelled = AtomicBoolean(false)
        fun cancel() { cancelled.set(true); thread.interrupt() }
    }
    private val guard = Any()
    private var closed = false
    private var active: Active? = null
    private val used = hashSetOf<String>()
    private val cancelledBeforeStart = hashSetOf<String>()
    private val token = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val prefix = "/_ripple/ocr/$token/"

    fun handles(target: String): Boolean = URI(target).rawPath.startsWith("/_ripple/ocr/")

    /** Opaque per-owner capability; no inline script, paths or document data enter HTML. */
    fun injectHtml(input: InputStream): ByteArray {
        val original = ByteArrayOutputStream().use { bytes ->
            val buffer = ByteArray(8192)
            while (bytes.size() <= MAX_HTML) {
                val count = input.read(buffer, 0, minOf(buffer.size, MAX_HTML + 1 - bytes.size()))
                if (count < 0) break
                if (count == 0) throw IOException("Incomplete document")
                bytes.write(buffer, 0, count)
            }
            bytes.toByteArray()
        }
        require(original.size <= MAX_HTML) { "HTML exceeds its limit" }
        val html = original.toString(Charsets.UTF_8)
        require(!html.contains("ripple-pdf-ocr-token")) { "Duplicate OCR capability" }
        val head = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE).find(html)
            ?: throw IOException("Missing document head")
        val meta = "<meta name=\"ripple-pdf-ocr-token\" content=\"$token\" data-engine=\"${engine.id}\">"
        return (html.substring(0, head.range.last + 1) + meta + html.substring(head.range.last + 1)).toByteArray(Charsets.UTF_8)
    }

    fun respond(authority: String, method: String, target: String, headers: Map<String, String>, length: Int, input: InputStream): Response {
        val origin = "http://$authority"
        val uri = URI(target)
        if (!uri.rawPath.startsWith(prefix) || uri.rawQuery != null || headers["host"] != authority ||
            headers["x-ripple-ocr"] != token || headers["origin"]?.let { it != origin } == true ||
            headers["sec-fetch-site"]?.let { it != "same-origin" } == true ||
            (method == "POST" && headers["origin"] != origin)) return Response(403)
        if (synchronized(guard) { closed }) return Response(410)
        val route = uri.rawPath.removePrefix(prefix)
        if (method == "GET" && route == "config" && length == 0) return json(JSONObject()
            .put("version", 1).put("engine", engine.id).put("language", "auto")
            .put("maxImageBytes", MAX_IMAGE_BYTES).put("maxPixels", MAX_PIXELS).put("maxDimension", MAX_DIMENSION)
            .put("maxResultBytes", MAX_RESULT_BYTES).put("timeoutMs", TIMEOUT_MS))
        if (method != "POST") return Response(405)
        if (Regex("cancel/[a-f0-9]{32}").matches(route) && length == 0) {
            val id = route.substringAfter('/')
            synchronized(guard) {
                if (closed) return Response(410)
                if (active?.id == id) active?.cancel()
                else if (id !in used) {
                    if (cancelledBeforeStart.size + used.size >= MAX_REQUESTS) return Response(429)
                    cancelledBeforeStart.add(id)
                }
            }
            return json(JSONObject())
        }
        if (!Regex("page/[a-f0-9]{32}").matches(route) || length !in 1..MAX_IMAGE_BYTES ||
            headers["content-type"]?.substringBefore(';') != "image/png") return Response(400)
        val profile = engine.profile ?: return Response(409)
        val id = route.substringAfter('/')
        val owner = synchronized(guard) {
            if (closed) return Response(410)
            if (id in used) return Response(409)
            if (cancelledBeforeStart.remove(id)) { used.add(id); return Response(408) }
            if (active != null) return Response(409)
            if (used.size + cancelledBeforeStart.size >= MAX_REQUESTS) return Response(429)
            Active(id, Thread.currentThread()).also { active = it; used.add(id) }
        }
        val deadline = deadlines.schedule({ synchronized(guard) { if (active === owner) owner.cancel() } }, timeoutMillis, TimeUnit.MILLISECONDS)
        var image: Bitmap? = null
        var encoded: ByteArray? = null
        var leased = false
        try {
            fun check() { if (owner.cancelled.get() || Thread.currentThread().isInterrupted || synchronized(guard) { closed || active !== owner }) throw Cancelled() }
            // A retired owner's native call can take time to acknowledge cancel.
            // Its reservation survives until its real finally, across new sessions.
            if (!nativeLease.tryAcquire()) return Response(409)
            leased = true
            val data = ByteArray(length)
            encoded = data
            var offset = 0
            while (offset < length) {
                check()
                val count = input.read(data, offset, length - offset)
                if (count <= 0) throw IOException("Incomplete page")
                offset += count
            }
            check()
            if (!data.copyOfRange(0, minOf(8, data.size)).contentEquals(PNG)) return Response(422)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (!validDimensions(bounds.outWidth, bounds.outHeight)) return Response(422)
            val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size,
                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }) ?: return Response(422)
            image = bitmap
            if (!validDimensions(bitmap.width, bitmap.height)) return Response(422)
            check()
            val words = recognize(bitmap, profile) ?: throw IOException("Recognition unavailable")
            check()
            val result = result(bitmap.width, bitmap.height, words)
            check()
            return json(result)
        } catch (_: Cancelled) { return Response(if (synchronized(guard) { closed }) 410 else 408) }
        catch (_: InterruptedException) { return Response(if (synchronized(guard) { closed }) 410 else 408) }
        catch (_: OutOfMemoryError) { return Response(422) }
        catch (_: Exception) { return Response(if (owner.cancelled.get()) 408 else 422) }
        finally {
            deadline.cancel(false)
            image?.recycle(); encoded?.fill(0)
            synchronized(guard) { if (active === owner) active = null }
            if (leased) nativeLease.release()
            // Pool threads must not carry this request's cancellation into another request.
            Thread.interrupted()
        }
    }

    override fun close() = synchronized(guard) {
        if (!closed) { closed = true; active?.cancel(); used.clear(); cancelledBeforeStart.clear() }
    }

    companion object {
        const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
        const val MAX_PIXELS = 16_777_216L
        const val MAX_DIMENSION = 8192
        const val MAX_RESULT_BYTES = 512 * 1024
        const val TIMEOUT_MS = 120_000L
        private const val MAX_HTML = 2 * 1024 * 1024
        private const val MAX_REQUESTS = 1024
        private val PNG = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        private val nativeLease = Semaphore(1)
        private val deadlines = ScheduledThreadPoolExecutor(1) { job -> Thread(job, "pdf-ocr-deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
        fun create(context: Context, engine: PdfOcrSettings.Engine = PdfOcrSettings.selected(context)): PdfNativeOcr {
            val app = context.applicationContext
            return PdfNativeOcr(engine, { bitmap, profile -> CopyOcr.recognize(app, bitmap, profile) })
        }
        internal fun validDimensions(width: Int, height: Int): Boolean = width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION && width.toLong() * height <= MAX_PIXELS
        private fun json(record: JSONObject): Response {
            val bytes = record.toString().toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_RESULT_BYTES)
            return Response(200, bytes)
        }
        /** Explicit word boxes are escaped data, never HTML supplied by an OCR engine. */
        internal fun result(width: Int, height: Int, words: List<OcrWord>): JSONObject {
            require(validDimensions(width, height) && words.size <= 4096)
            val safe = words.map { word ->
                val text = word.text().trim()
                val bounds = RectF(word.bounds())
                require(text.length in 1..4096 && text.none { it.isISOControl() && !it.isWhitespace() } &&
                    listOf(bounds.left, bounds.top, bounds.right, bounds.bottom).all(Float::isFinite) &&
                    bounds.left >= 0 && bounds.top >= 0 && bounds.right <= width && bounds.bottom <= height &&
                    bounds.left < bounds.right && bounds.top < bounds.bottom)
                object : OcrWord { override fun text() = text; override fun bounds() = RectF(bounds) }
            }
            val text = CopyOcr.selectionText(safe)
            require(text.length <= 65536)
            val lines = mutableListOf<MutableList<OcrWord>>()
            safe.sortedBy { it.bounds().centerY() }.forEach { word ->
                val b = word.bounds()
                val line = lines.lastOrNull()
                val first = line?.firstOrNull()?.bounds()
                if (first != null && kotlin.math.abs(first.centerY() - b.centerY()) <= maxOf(first.height(), b.height()) * .55f && minOf(first.bottom, b.bottom) > maxOf(first.top, b.top)) requireNotNull(line).add(word)
                else lines.add(mutableListOf(word))
            }
            fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
            fun bbox(b: RectF) = "${floor(b.left).toInt()} ${floor(b.top).toInt()} ${ceil(b.right).toInt()} ${ceil(b.bottom).toInt()}"
            val hocr = buildString {
                append("<div class=\"ocr_page\" title=\"bbox 0 0 $width $height\">")
                lines.forEach { line ->
                    val boxes = line.map { it.bounds() }
                    val bounds = RectF(boxes.minOf { it.left }, boxes.minOf { it.top }, boxes.maxOf { it.right }, boxes.maxOf { it.bottom })
                    val rtl = line.sumOf { word -> word.text().count { Character.getDirectionality(it) in setOf(Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) } } > line.sumOf { word -> word.text().count { Character.getDirectionality(it) == Character.DIRECTIONALITY_LEFT_TO_RIGHT } }
                    append("<div class=\"ocr_par\" dir=\"${if (rtl) "rtl" else "ltr"}\"><span class=\"ocr_line\" title=\"bbox ${bbox(bounds)}; baseline 0 0\">")
                    line.sortedBy { it.bounds().left }.forEach { word -> append("<span class=\"ocrx_word\" title=\"bbox ${bbox(word.bounds())}\">${escape(word.text())}</span>") }
                    append("</span></div>")
                }
                append("</div>")
            }
            return JSONObject().put("version", 1).put("width", width).put("height", height).put("text", text).put("hocr", hocr)
        }
    }
}
