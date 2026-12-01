package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import com.plasticbuild.ripple.utils.ImageUtils
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.UUID

/** One explicitly approved, metadata-erased JPEG for the owned website chooser, not a public upload. */
internal class DuckAiPhotoUpload internal constructor(val uri: Uri, private val file: File, val width: Int, val height: Int) : AutoCloseable {
    val filename: String get() = file.name
    private var consumed = false
    private var closed = false
    @Synchronized fun consume(): Uri? {
        if (closed || consumed || !file.isFile || file.length() !in 1..4L * 1024 * 1024) return null
        consumed = true; return uri
    }
    @Synchronized override fun close() { if (!closed) { closed = true; file.delete() } }
    companion object {
        suspend fun prepare(context: Context, attachment: LumoAttachment): DuckAiPhotoUpload {
            val single = attachment.images.singleOrNull() ?: throw IOException("Duck.ai accepts one photo per message; the originals remain in Ripple.")
            var result: DuckAiPhotoUpload? = null
            var ownedFile: File? = null
            var delivered = false
            try { return withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                if (single.jpeg.length > 12 * 1024 * 1024) throw IOException("This photo is too large to prepare for Duck.ai.")
                val bytes = android.util.Base64.decode(single.jpeg, android.util.Base64.DEFAULT)
                var bitmap: Bitmap? = null
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192 || bounds.outWidth.toLong() * bounds.outHeight > 16_000_000L)
                        throw IOException("The photo dimensions are unavailable or too large for this website upload.")
                    bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IOException("The photo could not be decoded.")
                } finally { bytes.fill(0) }
                val image = requireNotNull(bitmap)
                try {
                    val folder = File(context.cacheDir, "search-upload")
                    if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Photo upload storage is unavailable.")
                    if (folder.listFiles().orEmpty().count { it.isFile } >= 12) throw IOException("Close another image search before preparing a new upload.")
                    val file = File(folder, "duck-${UUID.randomUUID()}.jpg").also { ownedFile = it }
                    val resized = ImageUtils.resizeBitmap(image, 1280)
                    try {
                        val jpeg = PhotoUploadPrivacy.encode(resized, Bitmap.CompressFormat.JPEG, 90)
                        try { file.outputStream().use { it.write(jpeg) } } finally { jpeg.fill(0) }
                        if (file.length() !in 1..4L * 1024 * 1024) throw IOException("This photo is too large for Duck.ai.")
                        currentCoroutineContext().ensureActive()
                        DuckAiPhotoUpload(FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file), file, resized.width, resized.height)
                            .also { result = it }
                    } finally { if (resized !== image) resized.recycle() }
                } finally { image.recycle() }
            }.also { delivered = true }
            } finally { if (!delivered) { result?.close(); ownedFile?.delete() } }
        }
    }
}
