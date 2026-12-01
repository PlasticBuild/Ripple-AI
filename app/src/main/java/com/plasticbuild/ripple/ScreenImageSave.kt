package com.plasticbuild.ripple

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.plasticbuild.ripple.data.SnapshotStore
import com.plasticbuild.ripple.data.BitmapRepository
import java.io.IOException
import java.util.UUID
import java.util.function.Consumer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

enum class ScreenImageSaveDestination(val id: String, val label: String, val gallery: Boolean, val snapshots: Boolean) {
    GALLERY("gallery", "Gallery", true, false),
    SNAPSHOTS("snapshots", "Snapshots", false, true),
    BOTH("both", "Both", true, true);

    companion object {
        fun fromId(id: String?): ScreenImageSaveDestination = entries.firstOrNull { it.id == id } ?: SNAPSHOTS
    }
}

object ScreenImageSavePreferences {
    const val SNAPSHOT_KEY = "snapshot_save_destination"
    const val TRANSLATED_KEY = "translated_screen_save_destination"
    const val TRANSLATED_AUTOMATIC_KEY = "translated_screen_automatic_save"
    const val COPY_TEXT_KEY = "snapshot_copy_text_automatic_save"
    internal val translatedGeneration = java.util.concurrent.atomic.AtomicLong()
    internal val copyTextGeneration = java.util.concurrent.atomic.AtomicLong()
    @JvmStatic fun copyTextAutomatic(context: Context): Boolean = try {
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).getBoolean(COPY_TEXT_KEY, false)
    } catch (_: ClassCastException) { false }
    @JvmStatic fun setCopyTextAutomatic(context: Context, value: Boolean) {
        if (!value) copyTextGeneration.incrementAndGet()
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putBoolean(COPY_TEXT_KEY, value).apply()
    }
    @JvmStatic fun translatedAutomatic(context: Context): Boolean = try {
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).getBoolean(TRANSLATED_AUTOMATIC_KEY, false)
    } catch (_: ClassCastException) { false }
    @JvmStatic fun setTranslatedAutomatic(context: Context, value: Boolean) {
        if (!value) translatedGeneration.incrementAndGet()
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putBoolean(TRANSLATED_AUTOMATIC_KEY, value).apply()
    }
    private fun read(context: Context, key: String) = ScreenImageSaveDestination.fromId(try {
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).getString(key, null)
    } catch (_: ClassCastException) { null })
    @JvmStatic fun snapshotDestination(context: Context) = read(context, SNAPSHOT_KEY)
    @JvmStatic fun translatedDestination(context: Context) = read(context, TRANSLATED_KEY)
    @JvmStatic fun setSnapshotDestination(context: Context, value: ScreenImageSaveDestination) {
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putString(SNAPSHOT_KEY, value.id).apply()
    }
    @JvmStatic fun setTranslatedDestination(context: Context, value: ScreenImageSaveDestination) {
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putString(TRANSLATED_KEY, value.id).apply()
    }
}

data class ScreenImageSaveResult(val destination: ScreenImageSaveDestination, val gallerySaved: Boolean,
    val snapshotSaved: Boolean, val snapshotFailure: String? = null) {
    val success: Boolean get() = (!destination.gallery || gallerySaved) && (!destination.snapshots || snapshotSaved)
    fun message(): String = when {
        gallerySaved && snapshotSaved -> "Saved to Gallery and Snapshots."
        gallerySaved && destination.snapshots -> "Saved to Gallery. " +
            (snapshotFailure ?: "Snapshots could not be saved; check free space and the snapshot folder.")
        snapshotSaved && destination.gallery -> "Saved to Snapshots. Gallery could not be saved; check free space and try again."
        gallerySaved -> "Saved to Gallery."
        snapshotSaved -> "Saved to Snapshots."
        destination == ScreenImageSaveDestination.GALLERY -> "Could not save to Gallery. Check free space and try again."
        destination == ScreenImageSaveDestination.SNAPSHOTS -> snapshotFailure ?:
            "Could not save to Snapshots. Check free space and the snapshot folder, then try again."
        else -> "Could not save to Gallery. " +
            (snapshotFailure ?: "Snapshots could not be saved; check free space and the snapshot folder.")
    }
}

internal class ScreenImageSnapshotSaveException(message: String) : IOException(message)

/** Independent destinations: failure in one does not hide success in the other. */
object ScreenImageSave {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal suspend fun route(destination: ScreenImageSaveDestination, stillAccepted: () -> Boolean,
        gallery: suspend () -> Boolean, snapshots: suspend () -> Boolean): ScreenImageSaveResult {
        suspend fun attempt(selected: Boolean, save: suspend () -> Boolean): Boolean {
            if (!selected || !stillAccepted()) return false
            return try { save() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: ScreenImageSnapshotSaveException) { throw failure }
            catch (_: Exception) { false }
            catch (_: OutOfMemoryError) { false }
        }
        val gallerySaved = attempt(destination.gallery, gallery)
        var failure: String? = null
        val snapshotSaved = try { attempt(destination.snapshots, snapshots) }
        catch (error: ScreenImageSnapshotSaveException) { failure = error.message; false }
        return ScreenImageSaveResult(destination, gallerySaved, snapshotSaved, failure)
    }

    suspend fun save(context: Context, bitmap: Bitmap, destination: ScreenImageSaveDestination,
        capturedAt: Long = System.currentTimeMillis(), stillAccepted: () -> Boolean = { true }): ScreenImageSaveResult =
        withContext(Dispatchers.IO) {
            route(destination, stillAccepted,
                gallery = { saveGallery(context, bitmap, stillAccepted) },
                snapshots = { SnapshotStore.saveImage(context, bitmap, capturedAt, stillAccepted) })
        }

    /** Crop off the UI thread; the temporary image survives disposal and is released after both sinks. */
    internal suspend fun saveRegion(context: Context, capture: Bitmap, region: CaptureSaveRegion,
        destination: ScreenImageSaveDestination, capturedAt: Long = System.currentTimeMillis(),
        stillAccepted: () -> Boolean = { true }): ScreenImageSaveResult = withContext(Dispatchers.IO) {
        if (!stillAccepted()) return@withContext ScreenImageSaveResult(destination, false, false)
        var cropped: Bitmap? = null
        try {
            val selected = region.crop(capture)
            cropped = selected
            save(context, selected, destination, capturedAt, stillAccepted)
        } catch (_: IllegalArgumentException) {
            ScreenImageSaveResult(destination, false, false, "The selected area could not be saved. Select it again.")
        } catch (_: OutOfMemoryError) {
            ScreenImageSaveResult(destination, false, false, "Not enough memory to save the selected area. Try a smaller selection.")
        } finally {
            cropped?.takeIf { it !== capture }?.recycle()
        }
    }

    /** Explicit user save: survives overlay disposal and never duplicates itself when CTS closes. */
    fun saveCapture(context: Context, bitmap: Bitmap, captureOwner: Bitmap): Deferred<ScreenImageSaveResult> {
        val region = BitmapRepository.captureRegion(captureOwner)
        // Claim synchronously, before a close callback can enqueue the ordinary automatic save.
        // A failed/partial save is reported for retry; it must not trigger a second automatic write.
        BitmapRepository.suppressAutomaticSave(captureOwner)
        val app = context.applicationContext
        val destination = ScreenImageSavePreferences.snapshotDestination(app)
        return scope.async {
            if (region == null) save(app, bitmap, destination)
            else saveRegion(app, captureOwner, region, destination)
        }
    }

    /** Takes ownership of a newly rendered bitmap, never the borrowed capture. */
    @JvmStatic fun saveTranslated(context: Context, rendered: Bitmap, complete: Consumer<ScreenImageSaveResult>): Job {
        val app = context.applicationContext
        val destination = ScreenImageSavePreferences.translatedDestination(app)
        return scope.launch {
            val result = try { save(app, rendered, destination) }
            finally { rendered.recycle() }
            withContext(Dispatchers.Main) { complete.accept(result) }
        }
    }

    /** Completed visible translation, accepted on close. Owns/recycles its rendered bitmap. */
    @JvmStatic fun saveTranslatedAutomatically(context: Context, rendered: Bitmap): Job {
        val app = context.applicationContext
        val destination = ScreenImageSavePreferences.translatedDestination(app)
        val generation = ScreenImageSavePreferences.translatedGeneration.get()
        return scope.launch {
            try { save(app, rendered, destination, stillAccepted = {
                ScreenImageSavePreferences.translatedAutomatic(app) && !GhostPreferences.keepOn(app) &&
                    ScreenImageSavePreferences.translatedGeneration.get() == generation &&
                    ScreenImageSavePreferences.translatedDestination(app) == destination
            }) } finally { rendered.recycle() }
        }
    }

    private fun saveGallery(context: Context, bitmap: Bitmap, stillAccepted: () -> Boolean): Boolean {
        if (bitmap.isRecycled || !stillAccepted()) return false
        val resolver = context.contentResolver
        var uri: Uri? = null
        var published = false
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "RippleSelection_${System.currentTimeMillis()}_${UUID.randomUUID()}.png")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Ripple")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            resolver.openOutputStream(uri)?.use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("Image encoding failed")
                output.flush()
            } ?: throw IOException("Gallery output is unavailable")
            if (!stillAccepted()) return false
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, done, null, null) != 1) throw IOException("Gallery image could not be published")
            published = true
            return true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return false }
        catch (_: OutOfMemoryError) { return false }
        finally { if (!published) uri?.let { runCatching { resolver.delete(it, null, null) } } }
    }
}
