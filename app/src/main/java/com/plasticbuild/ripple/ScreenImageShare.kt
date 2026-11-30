package com.plasticbuild.ripple

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.util.UUID

/** Sharing is explicit. Images stay in private cache, with a grant for the chosen recipient. */
internal object ScreenImageShare {
    suspend fun prepare(context: Context, image: Bitmap): Uri {
        var created: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val coroutine = currentCoroutineContext()
                coroutine.ensureActive()
                if (image.isRecycled || image.width.toLong() * image.height > 40_000_000L)
                    throw IOException("This capture is unavailable. Capture the screen again.")
                val folder = File(context.cacheDir, "screen-share")
                if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Share storage is unavailable.")
                val now = System.currentTimeMillis()
                folder.listFiles().orEmpty().filter { it.name.matches(Regex("capture-[a-f0-9-]{36}\\.png")) && now - it.lastModified() > 86_400_000L }
                    .forEach { it.delete() }
                if (folder.listFiles().orEmpty().sumOf { it.length() } > 64L * 1024 * 1024)
                    throw IOException("Share cache is full. Try again later.")
                val file = File(folder, "capture-${UUID.randomUUID()}.png").also { created = it }
                file.outputStream().use { raw ->
                    val bounded = object : FilterOutputStream(raw) {
                        var bytes = 0L
                        override fun write(value: Int) { checkSize(1); out.write(value) }
                        override fun write(buffer: ByteArray, offset: Int, length: Int) { checkSize(length); out.write(buffer, offset, length) }
                        private fun checkSize(count: Int) {
                            bytes += count
                            if (bytes > 24L * 1024 * 1024) throw IOException("Select a smaller area to share.")
                            coroutine.ensureActive()
                        }
                    }
                    bounded.write(PhotoUploadPrivacy.encode(image, Bitmap.CompressFormat.PNG, 100))
                }
                currentCoroutineContext().ensureActive()
                FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            }
        } catch (failure: Throwable) { created?.delete(); throw failure }
    }

    fun intent(uri: Uri): Intent = Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("Screen capture", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }, "Share capture")
}
