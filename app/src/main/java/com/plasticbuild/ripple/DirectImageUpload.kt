package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.BlurredAlertDialog as AlertDialog

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.core.content.FileProvider
import com.plasticbuild.ripple.utils.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.UUID

/** A private, bounded selection handed to an existing provider's real upload form. */
internal class DirectImageUpload internal constructor(
    val engineName: String,
    val revision: Int,
    val uri: Uri,
    private val file: File,
    private val createdAt: Long,
    internal val identity: String,
    private val customConfiguration: String? = CustomBrowserEngines.configuration(engineName),
    val landingUrl: String = requireNotNull(DirectUploadPolicy.landingUrl(engineName))
) : Closeable {
    internal val fileName: String get() = file.name
    private var consumed = false
    private var closed = false

    private fun configurationCurrent() = !CustomBrowserEngines.isId(engineName) ||
        customConfiguration != null && customConfiguration == CustomBrowserEngines.configuration(engineName)

    @Synchronized fun canOffer(pageUrl: String?, engine: String, expectedRevision: Int = revision): Boolean =
        !closed && !consumed && configurationCurrent() && DirectUploadPolicy.matches(engineName, revision, createdAt, engine, expectedRevision,
            pageUrl, SystemClock.elapsedRealtime()) && file.isFile && file.length() in 1..MAX_BYTES

    @Synchronized fun consume(pageUrl: String?, engine: String, expectedRevision: Int = revision): Uri? {
        if (!canOffer(pageUrl, engine, expectedRevision)) return null
        consumed = true
        return uri
    }

    /** Keep the normal provider file-input UI untouched until its image has been submitted. */
    @Synchronized fun isUploadForm(pageUrl: String?) = !closed && !consumed && configurationCurrent() && DirectUploadPolicy.allowedOrigin(engineName, pageUrl)

    @Synchronized override fun close() { closed = true; file.delete() }

    companion object {
        private const val MAX_BYTES = 4L * 1024 * 1024
        suspend fun prepare(context: Context, bitmap: Bitmap, engineName: String, revision: Int): DirectImageUpload {
            CustomBrowserEngines.initialize(context)
            val customConfiguration = CustomBrowserEngines.configuration(engineName)
            val landing = DirectUploadPolicy.landingUrl(engineName)
            require(landing != null && (!CustomBrowserEngines.isId(engineName) || customConfiguration != null)) { "This website is no longer available." }
            var createdFile: File? = null
            try {
                return withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    if (bitmap.isRecycled || bitmap.width.toLong() * bitmap.height > 40_000_000L)
                        throw IOException("The selected area is no longer available. Select it again.")
                    val folder = File(context.cacheDir, "search-upload")
                    if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Image upload storage is unavailable.")
                    val now = System.currentTimeMillis()
                    folder.listFiles().orEmpty().filter { it.isFile && it.name.matches(Regex("crop-[a-f0-9-]{36}\\.jpg")) && now-it.lastModified() > 24*60*60*1000L }.forEach { it.delete() }
                    if (folder.listFiles().orEmpty().count { it.isFile } >= 12) throw IOException("Close another image search before preparing a new upload.")
                    val id = UUID.randomUUID().toString()
                    val file = File(folder, "crop-$id.jpg").also { createdFile = it }
                    val image = ImageUtils.resizeBitmap(bitmap, 1280)
                    try {
                        file.outputStream().use { output ->
                            output.write(PhotoUploadPrivacy.encode(image, Bitmap.CompressFormat.JPEG, 90))
                        }
                    } finally { if (image !== bitmap) image.recycle() }
                    currentCoroutineContext().ensureActive()
                    if (file.length() !in 1..MAX_BYTES) throw IOException("This selection is too large. Select a smaller area.")
                    val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                    DirectImageUpload(engineName, revision, uri, file, SystemClock.elapsedRealtime(), id, customConfiguration, landing)
                }
            } catch (failure: Throwable) { createdFile?.delete(); throw failure }
        }
    }
}

internal object DirectUploadPolicy {
    const val MAX_AGE_MS = 10 * 60 * 1000L
    /** These providers accept the selected JPEG itself; never use a public image host for them. */
    fun prefersDirectUpload(engine: String) = engine == "Google" || EngineSupport.displayName(engine) == AskBraveBrowser.NAME || CustomBrowserEngines.enabled(engine)
    /** Google's mobile camera control launches Lens; its desktop page exposes the web upload form.
     * Keep the installed Chromium version, and scope this choice to one explicit upload session. */
    fun userAgent(engine: String, directSession: Boolean, defaultUserAgent: String): String {
        if (!directSession || engine != "Google") return defaultUserAgent
        val version = Regex("\\bChrome/(\\d{1,4}(?:\\.\\d{1,6}){3})\\b")
            .find(defaultUserAgent)?.groupValues?.get(1) ?: return defaultUserAgent
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$version Safari/537.36"
    }
    /** Observed mobile Lens launcher, not an image upload form or ordinary result. */
    fun googleLensAppHandoff(url: String): Boolean = try {
        val uri = URI(url)
        uri.scheme == "https" && uri.host?.lowercase(Locale.ROOT) == "search.app.goo.gl" &&
            uri.userInfo == null && uri.port in setOf(-1, 443)
    } catch (_: Exception) { false }
    fun landingUrl(engine: String): String? = when(EngineSupport.displayName(engine)) {
        AskBraveBrowser.NAME -> AskBraveBrowser.LANDING_URL
        "Google" -> "https://www.google.com/imghp"
        else -> CustomBrowserEngines.landingUrl(engine)
    }
    fun allowedOrigin(engine: String, pageUrl: String?): Boolean = if (EngineSupport.displayName(engine) == AskBraveBrowser.NAME)
        AskBraveBrowser.uploadPage(pageUrl) else if (CustomBrowserEngines.isId(engine)) CustomBrowserEngines.allowedOrigin(engine, pageUrl) else try {
        val uri = URI(pageUrl ?: "")
        val hosts = when(engine) {
            "Google" -> setOf("google.com", "www.google.com", "lens.google.com")
            else -> emptySet()
        }
        uri.scheme == "https" && uri.host?.lowercase(Locale.ROOT) in hosts && uri.userInfo == null && uri.port in setOf(-1, 443) &&
            !Regex("captcha|challenge|signin|login|/sorry(?:/|$)", RegexOption.IGNORE_CASE).containsMatchIn(uri.path.orEmpty())
    } catch (_: Exception) { false }
    fun matches(engine: String, revision: Int, createdAt: Long, requestedEngine: String, requestedRevision: Int,
                pageUrl: String?, now: Long) = engine == requestedEngine && revision == requestedRevision &&
        now >= createdAt && now-createdAt <= MAX_AGE_MS && allowedOrigin(engine, pageUrl)
    fun acceptsJpeg(types: Array<String>) = types.isEmpty() || types.flatMap { it.split(',') }.any {
        it.trim().lowercase(Locale.ROOT) in setOf("", "*/*", "image/*", "image/jpeg", "image/jpg", ".jpg", ".jpeg")
    }
    fun safePickerUris(context: Context, candidates: Array<Uri>?): Array<Uri>? = candidates
        ?.filter { it.scheme == "content" && !it.authority.isNullOrBlank() && it.authority != context.packageName + ".fileprovider" }
        ?.take(16)?.toTypedArray()?.takeIf { it.isNotEmpty() }
}

@Composable
internal fun DirectUploadDialog(engineName: String, onUseSelection: () -> Unit, onChooseFile: () -> Unit, onCancel: () -> Unit) {
    val label = EngineSupport.label(engineName)
    AlertDialog(onDismissRequest = onCancel,
        title = { Text("Upload to $label") },
        text = { Text("Use the area you selected? It will be sent directly to $label, without an image-sharing service.") },
        confirmButton = { TextButton(onClick = onUseSelection) { Text("Use selected area") } },
        dismissButton = { Column {
            TextButton(onClick = onChooseFile) { Text("Choose another file") }
            TextButton(onClick = onCancel) { Text("Cancel") }
        } }
    )
}
