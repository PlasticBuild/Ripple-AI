package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/** Camera output stays in a dedicated private cache directory and is never implicitly uploaded. */
internal object AssistantCamera {
    private const val PATH = "assistant_camera"
    private const val DIRECTORY = "assistant-camera"
    private const val MAX_RAW_BYTES = 32L * 1024 * 1024
    private val runId = UUID.randomUUID().toString()
    private val name = Regex("(?:capture-[a-f0-9-]{36}|ghost-[a-f0-9-]{36}-[a-f0-9-]{36})\\.jpg")

    fun cleanupTransient(context: Context) {
        File(context.cacheDir, DIRECTORY).listFiles().orEmpty()
            .filter { it.isFile && name.matches(it.name) && it.name.startsWith("ghost-") && !it.name.startsWith("ghost-$runId-") }
            .forEach { it.delete() }
    }

    fun create(context: Context, transient: Boolean = false): Uri {
        cleanupTransient(context)
        val folder = File(context.cacheDir, DIRECTORY)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Camera storage is unavailable.")
        val now = System.currentTimeMillis()
        val files = folder.listFiles().orEmpty().filter { it.isFile && name.matches(it.name) }
        files.filter { now - it.lastModified() > 24 * 60 * 60 * 1000L }.forEach { it.delete() }
        if (folder.listFiles().orEmpty().count { it.isFile && name.matches(it.name) } >= 8)
            throw IOException("Several camera captures are still pending. Close the other capture and try again.")
        val file = File(folder, if (transient) "ghost-$runId-${UUID.randomUUID()}.jpg" else "capture-${UUID.randomUUID()}.jpg")
        if (!file.createNewFile()) throw IOException("Could not prepare the camera.")
        return try { FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file) }
        catch (failure: Exception) { file.delete(); throw IOException("Could not prepare the camera.", failure) }
    }

    fun restore(context: Context, encodedUri: String?): Uri? = encodedUri?.takeIf { it.length <= 512 }?.let {
        runCatching { Uri.parse(it).takeIf { uri -> ownFile(context, uri)?.isFile == true } }.getOrNull()
    }

    suspend fun read(context: Context, uri: Uri): Bitmap = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val file = ownFile(context, uri) ?: throw IOException("This camera capture is no longer available.")
        if (file.length() !in 1..MAX_RAW_BYTES) throw IOException("The camera did not return a usable photo. Try a smaller photo.")
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val scale = minOf(1f, 1600f / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        try { currentCoroutineContext().ensureActive(); bitmap }
        catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }

    fun delete(context: Context, uri: Uri) { runCatching { ownFile(context, uri)?.delete() } }

    internal fun ownFile(context: Context, uri: Uri): File? {
        if (uri.scheme != "content" || uri.authority != context.packageName + ".fileprovider" || uri.query != null || uri.fragment != null) return null
        val parts = uri.pathSegments
        if (parts.size != 2 || parts[0] != PATH || !name.matches(parts[1])) return null
        val folder = File(context.cacheDir, DIRECTORY).canonicalFile
        val file = File(folder, parts[1]).canonicalFile
        return file.takeIf { it.parentFile == folder }
    }
}
