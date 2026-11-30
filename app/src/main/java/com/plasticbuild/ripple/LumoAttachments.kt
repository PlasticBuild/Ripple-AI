package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Xml
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.zip.ZipFile

internal data class LumoImage(val jpeg: String, val preview: Bitmap? = null) {
    // A transient capability for this exact immutable outbound String. Copies/imports
    // deliberately lose it, and it does not alter image equality or saved formats.
    @Transient private var preparedUpload: PreparedUploadJpeg? = null
    internal fun verifiedUploadJpeg(): String? = preparedUpload?.jpeg?.takeIf { it === jpeg }
    companion object {
        internal fun preparedUpload(value: PreparedUploadJpeg, preview: Bitmap?) =
            LumoImage(value.jpeg, preview).also { it.preparedUpload = value }
    }
}
internal data class LumoAttachment(val name: String, val images: List<LumoImage> = emptyList(), val text: String? = null,
    val pdf: LumoPdf? = null, val document: LumoDocument? = null) {
    init { require(pdf == null || document == null) { "A PDF must retain only its PDF original." } }
    val bytes: Int get() = images.sumOf { it.jpeg.length * 2 + (it.preview?.allocationByteCount ?: 0) } + (text?.length ?: 0) * 2 + (pdf?.size ?: 0) + (document?.size ?: 0)
    fun discard() { images.forEach { it.preview?.let { bitmap -> if(!bitmap.isRecycled)bitmap.recycle() } } }
}

/** Only user-picked content is read; temporary document copies are removed after decoding. */
internal object LumoAttachments {
    private val runPrefix = "lumo-attachment-${java.util.UUID.randomUUID()}-"
    internal fun cleanupStale(context: Context) {
        context.cacheDir.listFiles().orEmpty().filter { it.isFile && it.name.startsWith("lumo-attachment-") && !it.name.startsWith(runPrefix) }
            .forEach { it.delete() }
    }
    const val MAX_FILE_BYTES = 12 * 1024 * 1024
    const val MAX_TEXT_CHARS = 64000
    const val MAX_PDF_PAGES = 6
    val fileTypes = if (!CoreTestFeatures.documents) arrayOf("image/*", "text/*") else
        (listOf("image/*", "application/pdf", "text/*", "application/octet-stream") + LumoDocument.fileTypes).distinct().toTypedArray()

    suspend fun read(context: Context, uri: Uri): LumoAttachment {
        if (uri.scheme != "content") throw IOException("Choose a photo or file from the file picker.")
        val resolver = context.contentResolver
        var name = "Attachment"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) name = cursor.getString(nameIndex).orEmpty().take(160)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex) && cursor.getLong(sizeIndex) > MAX_FILE_BYTES) throw IOException("Choose a file smaller than 12 MB.")
            }
        }
        val data = resolver.openInputStream(uri)?.use { readBounded(it, MAX_FILE_BYTES) } ?: throw IOException("This file could not be opened.")
        currentCoroutineContext().ensureActive()
        val mime = resolver.getType(uri).orEmpty().lowercase(Locale.ROOT)
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val documentMime = LumoDocument.mimeForImport(mime, name)
        if (!CoreTestFeatures.documents && (mime == "application/pdf" || extension == "pdf" ||
            !(documentMime in setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif", "image/bmp", "image/avif", "application/json", "application/xml") ||
                documentMime?.startsWith("text/") == true)))
            throw IOException("Choose a photo or text file in this core test build.")
        return when {
            mime == "application/pdf" || extension == "pdf" -> pdf(context, data, name)
            documentMime in setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif", "image/bmp", "image/avif") -> {
                val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ ->
                    val scale = minOf(1f, 1600f / maxOf(info.size.width, info.size.height))
                    decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                try { fromBitmap(decoded, name).copy(document = LumoDocument.fromBytes(data, requireNotNull(documentMime))) } finally { decoded.recycle() }
            }
            documentMime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                // Text is a convenience for chat. The local conversion engine needs the original,
                // including image-only documents or documents beyond the prompt text limit.
                val preview = try { docx(context, data, name) }
                catch (_: IOException) { LumoAttachment(name) }
                catch (_: org.xmlpull.v1.XmlPullParserException) { LumoAttachment(name) }
                preview.copy(document = LumoDocument.fromBytes(data, documentMime))
            }
            mime.startsWith("text/") || mime in setOf("application/json", "application/xml") || extension in setOf("txt", "md", "csv", "tsv", "json", "xml", "log", "html", "htm", "yaml", "yml", "py", "js", "kt", "java") -> {
                val content = try { decodeText(data) } catch (_: IOException) { null }
                LumoAttachment(name, text = content, document = LumoDocument.fromBytes(data, documentMime ?: "text/plain"))
            }
            documentMime != null -> LumoAttachment(name, document = LumoDocument.fromBytes(data, documentMime))
            else -> throw IOException("Choose a supported photo, PDF, Office document, ebook, archive, or text file.")
        }
    }

    suspend fun fromBitmap(bitmap: Bitmap, name: String = "Screen selection"): LumoAttachment {
        currentCoroutineContext().ensureActive()
        if (bitmap.isRecycled) throw IOException("This image is no longer available. Select it again.")
        val scale = minOf(1f, 1600f / maxOf(bitmap.width, bitmap.height))
        val normalized = Bitmap.createBitmap((bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(normalized); canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(bitmap, null, android.graphics.Rect(0, 0, normalized.width, normalized.height), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            var bytes: ByteArray? = null
            for (quality in intArrayOf(85, 70, 55)) {
                currentCoroutineContext().ensureActive()
                val encoded = ByteArrayOutputStream().use { out ->
                    if (!normalized.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw IOException("Could not prepare this image.")
                    PhotoUploadPrivacy.scrubJpeg(out.toByteArray())
                }
                if (encoded.size <= 3 * 1024 * 1024) { bytes = encoded; break }
            }
            val data = bytes ?: throw IOException("This image is too large. Choose a smaller area.")
            val previewScale = minOf(1f, 640f / maxOf(normalized.width, normalized.height))
            val preview = Bitmap.createScaledBitmap(normalized, (normalized.width * previewScale).toInt().coerceAtLeast(1), (normalized.height * previewScale).toInt().coerceAtLeast(1), true)
            // createScaledBitmap may return its argument; the thumbnail must survive cleanup.
            val retained = if (preview === normalized) normalized.copy(Bitmap.Config.ARGB_8888, false) else preview
            return LumoAttachment(name, listOf(LumoImage(Base64.encodeToString(data, Base64.NO_WRAP), retained)))
        } finally { normalized.recycle() }
    }

    private suspend fun pdf(context: Context, data: ByteArray, name: String): LumoAttachment = temporary(context, data, ".pdf") { file ->
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                if (renderer.pageCount !in 1..MAX_PDF_PAGES) throw IOException("Choose a PDF with up to $MAX_PDF_PAGES pages, or attach a smaller section.")
                val images = mutableListOf<LumoImage>()
                try { for (index in 0 until renderer.pageCount) {
                    currentCoroutineContext().ensureActive()
                    renderer.openPage(index).use { page ->
                        val scale = 1600f / maxOf(page.width, page.height).coerceAtLeast(1)
                        val bitmap = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(Color.WHITE); page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            images.addAll(fromBitmap(bitmap, "$name — page ${index + 1}").images)
                        } finally { bitmap.recycle() }
                    }
                    if(images.sumOf{it.jpeg.length}>8*1024*1024)throw IOException("This PDF is too large. Attach a smaller section.")
                }
                LumoAttachment(name, images, pdf = LumoPdf.fromBytes(data))
                } catch(failure:Throwable) { LumoAttachment(name,images).discard();throw failure }
            }
        }
    }

    private suspend fun docx(context: Context, data: ByteArray, name: String): LumoAttachment = temporary(context, data, ".docx") { file ->
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("word/document.xml") ?: throw IOException("This DOCX has no readable document text.")
            val xml = zip.getInputStream(entry).use { readBounded(it, 4 * 1024 * 1024) }
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(xml.inputStream(), null)
            val text = StringBuilder()
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                currentCoroutineContext().ensureActive()
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "t") text.append(parser.nextText())
                if (parser.eventType == XmlPullParser.END_TAG && parser.name in setOf("p", "tr")) text.append('\n')
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "tab") text.append('\t')
                if (text.length > MAX_TEXT_CHARS) throw IOException("Choose a document with less than $MAX_TEXT_CHARS characters.")
                parser.next()
            }
            if (text.isBlank()) throw IOException("This DOCX has no text. Attach images or a PDF instead.")
            LumoAttachment(name, text = text.toString().trim())
        }
    }

    private suspend fun <T> temporary(context: Context, data: ByteArray, suffix: String, action: suspend (File) -> T): T {
        val file = File.createTempFile(runPrefix, suffix, context.cacheDir)
        try { file.writeBytes(data); return action(file) } finally { file.delete() }
    }
    internal fun decodeText(data: ByteArray): String {
        val charset = if (data.size >= 2 && ((data[0] == 0xff.toByte() && data[1] == 0xfe.toByte()) || (data[0] == 0xfe.toByte() && data[1] == 0xff.toByte()))) Charsets.UTF_16 else Charsets.UTF_8
        val text = try { charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString().removePrefix("\uFEFF") } catch (_: Exception) { throw IOException("Save this text file as UTF-8 or UTF-16, then attach it again.") }
        if (text.isBlank() || text.contains('\u0000')) throw IOException("This file has no readable text.")
        if (text.length > MAX_TEXT_CHARS) throw IOException("Choose a text file with less than $MAX_TEXT_CHARS characters.")
        return text
    }
    private suspend fun readBounded(input: InputStream, maximum: Int): ByteArray {
        val out = ByteArrayOutputStream(); val buffer = ByteArray(16384)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer); if (read < 0) break
            if (out.size() + read > maximum) throw IOException("This file is too large to attach.")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
