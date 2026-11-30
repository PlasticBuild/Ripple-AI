package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.zip.CRC32

/** Only the real sanitizer can mint this proof. It owns no source bytes or cache. */
internal class PreparedUploadJpeg private constructor(val jpeg: String) {
    companion object {
        fun prepare(original: String) = PreparedUploadJpeg(PhotoUploadPrivacy.outgoingJpeg(original))
    }
}

/** Export pixels, never the original photo container. Source files and local history stay intact. */
internal object PhotoUploadPrivacy {
    private const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_EDGE = 4096
    private const val MAX_PICKER_BYTES = 64L * 1024 * 1024
    private val cacheLock = Any()
    private val photoExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp", "avif", "tif", "tiff")

    /** ImageDecoder applies rotation/mirroring before the metadata container is discarded. */
    private fun decode(bytes: ByteArray): Bitmap = try {
        require(bytes.size in 1..MAX_BYTES)
        if (!photoSignature(bytes.copyOf(minOf(32, bytes.size)))) invalid()
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
    } catch (failure: Exception) { throw IOException("Could not prepare a metadata-free photo. Choose another photo.", failure) }

    /** Bake color into sRGB pixels before dropping ICC/EXIF, and retain PNG transparency. */
    fun encode(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray {
        if (bitmap.isRecycled || bitmap.width.toLong() * bitmap.height > 40_000_000L)
            throw IOException("This photo is no longer available or is too large.")
        require(format == Bitmap.CompressFormat.JPEG || format == Bitmap.CompressFormat.PNG)
        val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(bitmap.width, bitmap.height))
        val normalized = Bitmap.createBitmap((bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(normalized)
            canvas.drawColor(if (format == Bitmap.CompressFormat.JPEG) Color.WHITE else Color.TRANSPARENT)
            canvas.drawBitmap(bitmap, null, android.graphics.Rect(0, 0, normalized.width, normalized.height), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            val bytes = ByteArrayOutputStream().use { output ->
                if (!normalized.compress(format, quality.coerceIn(0, 100), output)) throw IOException("Could not prepare this photo.")
                if (output.size() > MAX_BYTES) throw IOException("This photo is too large to upload.")
                output.toByteArray()
            }
            return if (format == Bitmap.CompressFormat.JPEG) scrubJpeg(bytes) else scrubPng(bytes)
        } finally { normalized.recycle() }
    }

    /** Clean JPEGs keep their compressed pixels; legacy orientation/profiles are baked only once per send. */
    fun sanitizeEncoded(bytes: ByteArray): ByteArray {
        if (bytes.size !in 1..MAX_BYTES) throw IOException("This photo is too large to upload.")
        if (isJpeg(bytes)) {
            val scan = jpeg(bytes)
            if (!scan.requiresRendering) return scan.bytes
        }
        val bitmap = decode(bytes)
        return try { encode(bitmap, if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 90) }
        finally { bitmap.recycle() }
    }

    /** The outbound copy carries proof through preparation to serialization, without a second decode. */
    fun prepareUpload(image: LumoImage): LumoImage = if (image.verifiedUploadJpeg() != null) image
        else LumoImage.preparedUpload(PreparedUploadJpeg.prepare(image.jpeg), image.preview)

    /** Restored/copied/unprepared images still cross the full last guard. */
    fun outgoingJpeg(image: LumoImage): String = image.verifiedUploadJpeg() ?: outgoingJpeg(image.jpeg)

    /** Last guard for restored chat photos and every API's inline JPEG field. No raw fallback. */
    fun outgoingJpeg(base64: String): String {
        if (base64.length > (MAX_BYTES.toLong() * 4 / 3 + 8)) throw IOException("This photo is too large to upload.")
        val bytes = try { Base64.decode(base64, Base64.DEFAULT) }
        catch (failure: Exception) { throw IOException("This saved photo could not be prepared.", failure) }
        if (isJpeg(bytes)) {
            val scan = jpeg(bytes)
            if (!scan.requiresRendering) return Base64.encodeToString(scan.bytes, Base64.NO_WRAP)
        }
        val bitmap = decode(bytes)
        return try { Base64.encodeToString(encode(bitmap, Bitmap.CompressFormat.JPEG, 90), Base64.NO_WRAP) }
        finally { bitmap.recycle() }
    }

    fun scrubJpeg(bytes: ByteArray): ByteArray = jpeg(bytes).bytes
    private data class Jpeg(val bytes: ByteArray, val requiresRendering: Boolean)
    private fun isJpeg(bytes: ByteArray) = bytes.size >= 2 && u(bytes[0]) == 255 && u(bytes[1]) == 216
    private fun u(value: Byte) = value.toInt() and 255
    private fun invalid(): Nothing = throw IOException("This photo is damaged and cannot be uploaded safely.")

    /** Parse all scans, including progressive JPEGs. APP0–15/COM and bytes after EOI never leave. */
    private fun jpeg(bytes: ByteArray): Jpeg {
        if (!isJpeg(bytes) || bytes.size > MAX_BYTES) invalid()
        val output = ByteArrayOutputStream(bytes.size)
        output.write(bytes, 0, 2)
        var offset = 2; var scanSeen = false; var frameSeen = false; var render = false
        while (offset < bytes.size) {
            val start = offset
            if (u(bytes[offset++]) != 255) invalid()
            while (offset < bytes.size && u(bytes[offset]) == 255) offset++
            if (offset >= bytes.size) invalid()
            val marker = u(bytes[offset++])
            if (marker == 217) {
                if (!frameSeen || !scanSeen) invalid()
                output.write(255); output.write(217)
                return Jpeg(output.toByteArray(), render)
            }
            if (marker == 0 || marker == 216 || marker in 208..215 || marker == 1) invalid()
            if (offset + 2 > bytes.size) invalid()
            val length = (u(bytes[offset]) shl 8) or u(bytes[offset + 1])
            if (length < 2 || length > bytes.size - offset) invalid()
            val end = offset + length
            val metadata = marker in 224..239 || marker == 254
            // Reserved/vendor markers have opaque payloads and cannot be treated as pixels.
            if (!metadata && marker !in setOf(192, 193, 194, 195, 196, 197, 198, 199,
                    201, 202, 203, 204, 205, 206, 207, 218, 219, 220, 221, 222, 223)) invalid()
            // APP0 is JFIF density/thumbnail. Other APP fields can affect orientation/color.
            if (marker in 225..239) render = true
            if (marker in setOf(192, 193, 194, 195, 197, 198, 199, 201, 202, 203, 205, 206, 207)) {
                if (length < 8 || bytes[offset + 3] == 0.toByte() && bytes[offset + 4] == 0.toByte() || bytes[offset + 5] == 0.toByte() && bytes[offset + 6] == 0.toByte()) invalid()
                frameSeen = true
            }
            if (!metadata) output.write(bytes, start, end - start)
            offset = end
            if (marker == 218) {
                if (!frameSeen || length < 6) invalid()
                scanSeen = true
                val entropyStart = offset
                while (offset < bytes.size) {
                    if (u(bytes[offset]) != 255) { offset++; continue }
                    val nextMarker = offset++
                    while (offset < bytes.size && u(bytes[offset]) == 255) offset++
                    if (offset >= bytes.size) invalid()
                    val code = u(bytes[offset])
                    if (code == 0 || code in 208..215) { offset++; continue }
                    offset = nextMarker; break
                }
                output.write(bytes, entropyStart, offset - entropyStart)
            }
        }
        invalid()
    }

    /** Used on newly encoded sRGB PNGs only; keep transparency and required image chunks. */
    fun scrubPng(bytes: ByteArray): ByteArray {
        val signature = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        if (bytes.size > MAX_BYTES || bytes.size < 8 || !bytes.copyOfRange(0, 8).contentEquals(signature)) invalid()
        val output = ByteArrayOutputStream(bytes.size); output.write(signature)
        var offset = 8; var header = false; var pixels = false
        while (offset <= bytes.size - 12) {
            val length = readInt(bytes, offset)
            if (length < 0 || length > bytes.size - offset - 12) invalid()
            val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            if (!type.all { it in 'A'..'Z' || it in 'a'..'z' }) invalid()
            val crc = CRC32().apply { update(bytes, offset + 4, length + 4) }.value.toInt()
            if (crc != readInt(bytes, offset + 8 + length)) invalid()
            if (!header && type != "IHDR") invalid()
            when (type) {
                "IHDR" -> { if (header || length != 13) invalid(); header = true }
                "IDAT" -> pixels = true
                "IEND" -> { if (length != 0 || !pixels) invalid(); output.write(bytes, offset, 12); return output.toByteArray() }
            }
            if (type in setOf("IHDR", "PLTE", "IDAT", "tRNS")) output.write(bytes, offset, length + 12)
            else if (type[0] in 'A'..'Z') invalid()
            offset += length + 12
        }
        invalid()
    }
    private fun readInt(bytes: ByteArray, offset: Int) = (u(bytes[offset]) shl 24) or (u(bytes[offset + 1]) shl 16) or (u(bytes[offset + 2]) shl 8) or u(bytes[offset + 3])

    /** Browser documents keep their URI; photos get oriented, anonymous private copies. */
    suspend fun preparePicker(context: Context, candidates: Array<Uri>?): PreparedPhotoPicker? {
        if (candidates.isNullOrEmpty()) return null
        if (candidates.size > 16) throw IOException("Choose up to 16 files.")
        val created = mutableListOf<File>()
        try {
            return withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                var total = 0L
                val uris = candidates.map { uri ->
                    currentCoroutineContext().ensureActive()
                    if (uri.scheme != "content") throw IOException("Choose files using the file picker.")
                    val mime = resolver.getType(uri).orEmpty().lowercase(java.util.Locale.ROOT)
                    var name = ""
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) name = cursor.getString(0).orEmpty()
                    }
                    val isNamedPhoto = mime.startsWith("image/") || name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in photoExtensions
                    resolver.openInputStream(uri)?.use { input ->
                        val prefix = ByteArray(32); var count = 0; var emptyReads = 0
                        while (count < prefix.size) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(prefix, count, prefix.size - count)
                            if (read < 0) break
                            if (read == 0) { if (++emptyReads >= 8) throw IOException("This selected file stopped responding.") }
                            else { emptyReads = 0; count += read }
                        }
                        if (!isNamedPhoto && !photoSignature(prefix.copyOf(count))) return@use uri
                        val bytes = readBounded(input, prefix.copyOf(count))
                        total += bytes.size
                        if (total > MAX_PICKER_BYTES) throw IOException("Choose fewer or smaller photos.")
                        val clean = sanitizeEncoded(bytes)
                        currentCoroutineContext().ensureActive()
                        val folder = File(context.cacheDir, "photo-upload")
                        val file = synchronized(cacheLock) {
                            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Photo upload storage is unavailable.")
                            val now = System.currentTimeMillis()
                            folder.listFiles().orEmpty().filter { it.name.matches(Regex("image-[a-f0-9-]{36}\\.(jpg|png)")) && now - it.lastModified() > 24 * 60 * 60 * 1000L }.forEach { it.delete() }
                            if (folder.listFiles().orEmpty().size >= 32 || folder.listFiles().orEmpty().sumOf { it.length() } + clean.size > 96L * 1024 * 1024)
                                throw IOException("Close another upload window before adding more photos.")
                            File(folder, "image-${UUID.randomUUID()}.${if (isJpeg(clean)) "jpg" else "png"}").also { file ->
                                created.add(file); file.writeBytes(clean)
                            }
                        }
                        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                    } ?: throw IOException("This selected file could not be opened.")
                }.toTypedArray()
                currentCoroutineContext().ensureActive()
                PreparedPhotoPicker(uris, created.toList())
            }
        } catch (failure: Throwable) { created.forEach { it.delete() }; throw failure }
    }
    private fun photoSignature(bytes: ByteArray): Boolean {
        if (isJpeg(bytes)) return true
        val ascii = bytes.toString(Charsets.ISO_8859_1)
        return (bytes.size >= 8 && u(bytes[0]) == 137 && ascii.substring(1, 4) == "PNG") ||
            ascii.startsWith("GIF8") || ascii.startsWith("BM") || ascii.startsWith("II*") || ascii.startsWith("MM\u0000*") ||
            (ascii.startsWith("RIFF") && ascii.length >= 12 && ascii.substring(8, 12) == "WEBP") ||
            (ascii.length >= 12 && ascii.substring(4, 8) == "ftyp" && ascii.substring(8, 12) in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif", "avis"))
    }
    internal suspend fun readBounded(input: InputStream, prefix: ByteArray): ByteArray {
        val output = ByteArrayOutputStream(); output.write(prefix); val buffer = ByteArray(16 * 1024)
        var emptyReads = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) { if (++emptyReads >= 8) throw IOException("This selected file stopped responding."); continue }
            emptyReads = 0
            if (count > MAX_BYTES - output.size()) throw IOException("Choose a photo smaller than 32 MB.")
            output.write(buffer, 0, count)
        }
        currentCoroutineContext().ensureActive()
        return output.toByteArray()
    }
}

internal class PreparedPhotoPicker(val uris: Array<Uri>, private val files: List<File>) : java.io.Closeable {
    override fun close() { files.forEach { it.delete() } }
}
