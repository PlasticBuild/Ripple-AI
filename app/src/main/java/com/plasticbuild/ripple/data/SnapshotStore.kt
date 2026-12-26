/* Original project: AKS-Labs. PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.plasticbuild.ripple.PhotoUploadPrivacy
import com.plasticbuild.ripple.CaptureSaveRegion
import com.plasticbuild.ripple.ScreenImageSave
import com.plasticbuild.ripple.ScreenImageSavePreferences
import com.plasticbuild.ripple.ScreenImageSnapshotSaveException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.lang.ref.WeakReference
import java.util.Properties
import java.util.UUID
import java.util.Locale
import org.json.JSONObject
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/** A local capture. No image bytes or recognized text are kept in the gallery index. */
data class Snapshot(
    val id: String,
    val capturedAt: Long,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
    val pinned: Boolean = false,
    val collectionName: String? = null,
    val deletedAt: Long? = null,
    val restoredAt: Long? = null,
    val libraryRevision: Long = 0,
)

/**
 * Opt-out capture history in private storage or a user-selected local hidden folder.
 * All filesystem work and image encoding/decoding run off the main thread. The repository's
 * capture bitmap is borrowed read-only and is never recycled or modified here.
 */
object SnapshotStore {
    const val RETENTION_DAYS = 30
    const val MAX_RETENTION_DAYS = 90
    val RETENTION_OPTIONS: List<Int> = (1..15).toList() + listOf(20, 30, 45, 60, 90)
    const val MAX_STORAGE_BYTES = 512L * 1024L * 1024L
    private const val MAX_SHARED_PHOTO_BYTES = 32 * 1024 * 1024
    private const val PREFS = "circle_custom"
    private const val ENABLED_KEY = "snapshot_history_enabled"
    private const val RETENTION_KEY = "snapshot_retention_days"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    // Limit retained full-screen bitmap references if captures arrive faster than disk encoding.
    private val pending = Semaphore(2)
    private val generation = AtomicLong()
    private var lastRecorded = WeakReference<Bitmap>(null)
    private val mutableEntries = MutableStateFlow<List<Snapshot>>(emptyList())
    private val mutableUndo = MutableStateFlow<List<String>>(emptyList())
    val undoableDeleted: StateFlow<List<String>> = mutableUndo.asStateFlow()
    private val mutableDeleted = MutableStateFlow<List<Snapshot>>(emptyList())
    private val mutableStatus = MutableStateFlow<String?>(null)
    private val mutableMoving = MutableStateFlow(false)
    private val mutableLocation = MutableStateFlow("Private app storage")
    val entries: StateFlow<List<Snapshot>> = mutableEntries.asStateFlow()
    val recentlyDeleted: StateFlow<List<Snapshot>> = mutableDeleted.asStateFlow()
    val status: StateFlow<String?> = mutableStatus.asStateFlow()
    val moving: StateFlow<Boolean> = mutableMoving.asStateFlow()
    val location: StateFlow<String> = mutableLocation.asStateFlow()

    @JvmStatic fun usesSelectedFolder(context: Context) = SnapshotLocations.external(context)
    @JvmStatic fun needsStorageCleanup(context: Context) = SnapshotLocations.pending(context)
    @JvmStatic fun moveToFolder(context: Context, tree: Uri): Job = moveStorage(context, tree)
    @JvmStatic fun moveToPrivateStorage(context: Context): Job = moveStorage(context, null)
    private fun moveStorage(context: Context, tree: Uri?): Job {
        val app = context.applicationContext
        return scope.launch {
            lock.withLock {
                mutableMoving.value = true
                try {
                    mutableStatus.value = SnapshotLocations.move(app, tree)
                    mutableLocation.value = SnapshotLocations.label(app)
                    publish(app, storage(app))
                } catch (failure: Exception) {
                    mutableStatus.value = failure.message ?: "Snapshot storage could not be changed. Your originals are kept."
                } finally { mutableMoving.value = false }
            }
        }
    }

    /** Automatic capture saving only. Off/manual still permits an explicit Save. */
    @JvmStatic fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED_KEY, true)

    /** Zero means keep until the user deletes the snapshot. */
    @JvmStatic fun retentionDays(context: Context): Int = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getInt(RETENTION_KEY, RETENTION_DAYS).let { stored ->
            when { stored == 0 -> 0; stored < 0 -> RETENTION_DAYS; else -> RETENTION_OPTIONS.firstOrNull { it >= stored } ?: MAX_RETENTION_DAYS }
        }

    @JvmStatic fun setRetentionDays(context: Context, days: Int): Job {
        require(days == 0 || days in RETENTION_OPTIONS)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(RETENTION_KEY, days).apply()
        return refresh(context)
    }

    @JvmStatic fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(ENABLED_KEY, enabled).apply()
        if (!enabled) generation.incrementAndGet()
    }

    /** Call from an actual capture path, never from a UI recomposition or OCR pass. */
    @JvmStatic fun record(context: Context, bitmap: Bitmap): Job? = recordCapture(context, bitmap, null)

    /** Freeze the capture's last selected bounds before its repository/UI owner is cleared. */
    internal fun recordCapture(context: Context, bitmap: Bitmap, region: CaptureSaveRegion?,
        stillEligible: () -> Boolean = { true }): Job? {
        val app = context.applicationContext
        if (!enabled(app) || bitmap.isRecycled || !stillEligible()) return null
        synchronized(this) {
            if (lastRecorded.get() === bitmap) return null
            if (!pending.tryAcquire()) {
                mutableStatus.value = "This snapshot was not saved because the gallery is busy. Try capturing it again."
                return null
            }
            lastRecorded = WeakReference(bitmap)
        }
        val capturedAt = System.currentTimeMillis()
        val acceptedGeneration = generation.get()
        val destination = ScreenImageSavePreferences.snapshotDestination(app)
        val stillAccepted = { stillEligible() && enabled(app) && acceptedGeneration == generation.get() &&
            ScreenImageSavePreferences.snapshotDestination(app) == destination }
        return scope.launch {
            try {
                if (stillAccepted()) {
                    val result = if (region == null) ScreenImageSave.save(app, bitmap, destination, capturedAt, stillAccepted)
                        else ScreenImageSave.saveRegion(app, bitmap, region, destination, capturedAt, stillAccepted)
                    if (stillAccepted()) mutableStatus.value = result.message()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                mutableStatus.value = if (failure is SnapshotLocationException) failure.message else "This snapshot could not be saved. Check free storage and try another capture."
                reloadAfterFailure(app)
            } finally {
                pending.release()
            }
        }
    }

    /** Explicit translated Save may write Snapshots even when automatic capture history is off. */
    internal suspend fun saveImage(context: Context, bitmap: Bitmap, capturedAt: Long,
        stillAccepted: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (bitmap.isRecycled || !stillAccepted()) return@withContext false
        SnapshotCleanupJob.ensure(app)
        try {
            lock.withLock {
                if (!stillAccepted()) return@withLock false
                val disk = storage(app)
                disk.cleanup(System.currentTimeMillis())
                val saved = disk.save(bitmap, capturedAt, stillAccepted) != null
                publish(context, disk)
                saved
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Throwable) {
            val message = when (failure) {
                is GalleryFullException -> "Snapshot history has reached its 512 MB limit. Empty Recently deleted to free space for new captures; your recent history has been kept."
                is OutOfMemoryError -> "This snapshot could not be saved because memory is low. Your previous snapshots are safe."
                is SnapshotLocationException -> failure.message ?: "Reconnect the selected snapshot folder."
                is Exception -> "This snapshot could not be saved. Check free storage and try another capture."
                else -> throw failure
            }
            mutableStatus.value = message
            reloadAfterFailure(app)
            throw ScreenImageSnapshotSaveException(message)
        }
    }

    /** Refresh is cheap: only metadata is read. Thumbnails load separately as rows become visible. */
    @JvmStatic fun refresh(context: Context): Job {
        val app = context.applicationContext
        return scope.launch {
            try {
                // JobScheduler can require a Binder round trip on every resume.
                SnapshotCleanupJob.ensure(app)
                cleanup(app)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableStatus.value = if (failure is SnapshotLocationException) failure.message else "Snapshot history could not be opened. Check free storage and try again."
            }
        }
    }

    internal suspend fun cleanup(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            pruneExpiredShareCopies(context, System.currentTimeMillis())
            SnapshotDiskStore(File(context.cacheDir, "snapshot-encoding")).deleteAll()
            val warning = SnapshotLocations.recover(context)
            mutableLocation.value = SnapshotLocations.label(context)
            val disk = storage(context)
            val now = System.currentTimeMillis()
            try {
                disk.cleanup(now)
                pruneShareCache(context, disk, now)
                mutableStatus.value = warning
            } finally {
                publish(context, disk)
            }
        }
    }

    @JvmStatic fun delete(context: Context, id: String): Job {
        val app = context.applicationContext
        return scope.launch {
            try {
                lock.withLock {
                    val disk = storage(app)
                    mutableUndo.value = emptyList()
                    disk.find(id, System.currentTimeMillis())?.let { moveToTrash(app, disk, it, System.currentTimeMillis()) }
                    removeShareCopy(app, id)
                    mutableStatus.value = SnapshotLocations.warning(app)
                    publish(context, disk)
                }
            } catch (failure: Exception) {
                mutableStatus.value = if (failure is SnapshotLocationException) failure.message else "The snapshot could not be deleted. Try again."
                reloadAfterFailure(app)
            }
        }
    }

    /** Bulk deletion protects pins unless a separate confirmation explicitly includes them. */
    @JvmStatic fun deleteSelected(context: Context, ids: Collection<String>, includePinned: Boolean = false): Job {
        val app = context.applicationContext
        // Freeze the user's selection before the asynchronous operation starts.
        val requested = ids.toSet()
        return scope.launch {
            try { lock.withLock {
                val disk = storage(app)
                val now = System.currentTimeMillis()
                val selected = disk.list(now).filter { it.id in requested && (includePinned || !it.pinned) }
                mutableUndo.value = emptyList()
                for (snapshot in selected) {
                    moveToTrash(app, disk, snapshot, now)
                    removeShareCopy(app, snapshot.id)
                }
                mutableStatus.value = SnapshotLocations.warning(app)
                publish(context, disk)
            } } catch (failure: Exception) {
                mutableStatus.value = failure.message ?: "Some selected snapshots could not be deleted. Try again."
                reloadAfterFailure(app)
            }
        }
    }

    @JvmStatic fun deleteAll(context: Context): Job {
        val app = context.applicationContext
        // An earlier queued capture must not reappear after the user clears history.
        generation.incrementAndGet()
        return scope.launch {
            try {
                lock.withLock {
                    val disk = storage(app)
                    disk.deleteAll()
                    File(app.cacheDir, "snapshot-share").listFiles()?.forEach { file ->
                        if (file.isFile && !file.delete()) throw IOException("Cannot remove shared snapshot copy")
                    }
                    mutableStatus.value = SnapshotLocations.warning(app)
                    publish(context, disk)
                }
            } catch (failure: Exception) {
                mutableStatus.value = if (failure is SnapshotLocationException) failure.message else "Some snapshots could not be deleted. Try again."
                reloadAfterFailure(app)
            }
        }
    }

    @JvmStatic fun setPinned(context: Context, id: String, pinned: Boolean): Job {
        val app = context.applicationContext
        return scope.launch {
            try { lock.withLock {
                val disk = storage(app)
                if (disk.find(id, System.currentTimeMillis()) == null) throw IOException("This snapshot is no longer available.")
                disk.setPinned(id, pinned)
                // Unpinning an old capture makes its normal retention policy apply immediately.
                disk.cleanup(System.currentTimeMillis())
                pruneShareCache(app, disk, System.currentTimeMillis())
                mutableStatus.value = SnapshotLocations.warning(app)
                publish(context, disk)
            } } catch (failure: Exception) {
                mutableStatus.value = failure.message ?: "The snapshot pin could not be changed. Try again."
                reloadAfterFailure(app)
            }
        }
    }

    /** Applies one explicit pin choice with one index refresh, including normal unpin retention. */
    @JvmStatic fun setPinnedBatch(context: Context, ids: Collection<String>, pinned: Boolean): Job {
        val app = context.applicationContext
        val requested = ids.toSet()
        return scope.launch {
            try { lock.withLock {
                val disk = storage(app)
                val now = System.currentTimeMillis()
                // Resolve every target first, so a stale selection cannot partly change valid pins.
                val selected = requested.map { id -> disk.find(id, now)
                    ?: throw IOException("A selected snapshot is no longer available. Select the photos again.") }
                selected.forEach { disk.setPinned(it.id, pinned) }
                disk.cleanup(now)
                pruneShareCache(app, disk, now)
                mutableStatus.value = SnapshotLocations.warning(app)
                publish(context, disk)
            } } catch (failure: Exception) {
                mutableStatus.value = failure.message ?: "The selected snapshot pins could not be changed. Try again."
                reloadAfterFailure(app)
            }
        }
    }

    /** User-facing clear keeps pinned captures; explicit individual deletion still removes them. */
    @JvmStatic fun clearUnpinned(context: Context): Job {
        val app = context.applicationContext
        generation.incrementAndGet()
        return scope.launch {
            try { lock.withLock {
                val disk = storage(app)
                val now = System.currentTimeMillis()
                disk.cleanup(now)
                mutableUndo.value = emptyList()
                disk.list(now).filterNot { it.pinned }.forEach { snapshot ->
                    moveToTrash(app, disk, snapshot, now); removeShareCopy(app, snapshot.id)
                }
                pruneShareCache(app, disk, now)
                mutableStatus.value = SnapshotLocations.warning(app)
                publish(context, disk)
            } } catch (failure: Exception) {
                mutableStatus.value = failure.message ?: "Some unpinned snapshots could not be deleted. Try again."
                reloadAfterFailure(app)
            }
        }
    }

    private fun moveToTrash(context: Context, disk: SnapshotBackend, snapshot: Snapshot, now: Long) {
        if (RecentlyDeletedSettings.days(context) == 0) disk.delete(snapshot.id)
        else {
            disk.writeLibraryState(snapshot.copy(deletedAt = now, libraryRevision = snapshot.libraryRevision + 1))
            mutableUndo.value = (mutableUndo.value + snapshot.id).distinct().takeLast(100)
        }
    }

    /** Explicit user action on persisted ordinary captures; never accepts a transient/Ghost bitmap. */
    suspend fun setCollection(context: Context, ids: Collection<String>, name: String?) = libraryAction(context) { disk, now ->
        val normalized = SnapshotLibraryState.collectionName(name)
        val selected = ids.distinct().map { disk.find(it, now) ?: throw IOException("A selected capture is no longer available.") }
        selected.forEach { disk.writeLibraryState(it.copy(collectionName = normalized, libraryRevision = it.libraryRevision + 1)) }
    }

    suspend fun restore(context: Context, ids: Collection<String>) = libraryAction(context) { disk, now ->
        val requested = ids.toSet()
        val selected = disk.listDeleted(now).filter { it.id in requested }
        selected.forEach { disk.writeLibraryState(it.copy(deletedAt = null, restoredAt = now, libraryRevision = it.libraryRevision + 1)) }
        mutableUndo.value = mutableUndo.value - selected.map { it.id }.toSet()
    }

    suspend fun deletePermanently(context: Context, ids: Collection<String>) = libraryAction(context) { disk, now ->
        val requested = ids.toSet()
        // Resolve against trash again under the same lock. A restored/active capture cannot be erased by a stale dialog.
        val selected = disk.listDeleted(now).filter { it.id in requested }
        selected.forEach { disk.delete(it.id); removeShareCopy(context, it.id) }
        mutableUndo.value = mutableUndo.value - selected.map { it.id }.toSet()
    }

    private suspend fun libraryAction(context: Context, action: (SnapshotBackend, Long) -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            currentCoroutineContext().ensureActive()
            val disk = storage(context.applicationContext)
            try { action(disk, System.currentTimeMillis()); mutableStatus.value = SnapshotLocations.warning(context) }
            finally { publish(context, disk) }
        }
    }

    /** Search only existing local analysis. Never starts OCR, image decoding, AI or a network call. */
    suspend fun search(context: Context, query: String): List<Snapshot> = withContext(Dispatchers.IO) {
        val terms = query.take(512).lowercase(Locale.ROOT).trim().split(Regex("\\s+")).filter { it.isNotBlank() }.distinct()
        val job = currentCoroutineContext()
        lock.withLock {
            job.ensureActive()
            val disk = storage(context.applicationContext)
            val snapshots = disk.list(System.currentTimeMillis())
            if (terms.isEmpty()) return@withLock snapshots
            val read = disk.analysisReader()
            val results = ArrayList<Snapshot>()
            for (snapshot in snapshots) {
                job.ensureActive()
                val bytes = read(snapshot) ?: continue
                val text = analysisSearchText(bytes)
                job.ensureActive()
                if (terms.all(text::contains)) results += snapshot
            }
            results
        }
    }

    internal fun analysisSearchText(bytes: ByteArray): String = try {
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        buildString {
            if (!json.isNull("description")) append(json.optString("description", ""))
            append('\n')
            val blocks = json.optJSONArray("blocks")
            if (blocks != null) for (i in 0 until minOf(blocks.length(), 400)) {
                val block = blocks.optJSONObject(i) ?: continue
                append(block.optString("text", "")); append('\n')
                if (!block.isNull("translatedText")) append(block.optString("translatedText", ""))
                append('\n')
                val tag = block.optString("sourceLanguage", "")
                if (tag.matches(Regex("[A-Za-z]{2,3}(-[A-Za-z]{2,4})?"))) {
                    val locale = Locale.forLanguageTag(tag)
                    append(tag); append(' '); append(locale.getDisplayLanguage(Locale.ENGLISH)); append(' ')
                    append(locale.displayLanguage); append('\n')
                }
            }
        }.lowercase(Locale.ROOT)
    } catch (_: Exception) { "" }

    suspend fun loadThumbnail(context: Context, id: String): Bitmap? =
        load(context.applicationContext, id, thumbnail = true, maxDimension = 384)

    /** Caller owns the returned bitmap. Use a bounded size for previews, not full-resolution grids. */
    suspend fun loadImage(context: Context, id: String, maxDimension: Int = 2560): Bitmap? =
        load(context.applicationContext, id, thumbnail = false, maxDimension = maxDimension.coerceIn(128, 8192))

    /** Versioned analysis JSON, local only. The analysis engine owns its result schema. */
    suspend fun loadAnalysis(context: Context, id: String): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            val disk = storage(context.applicationContext)
            val snapshot = disk.find(id, System.currentTimeMillis()) ?: return@withLock null
            disk.readAnalysis(snapshot)?.toString(Charsets.UTF_8)
        }
    }

    // Bound lock duration and temporary data. Give capture, delete and pin operations
    // a chance to run between reads on slow document providers.
    internal const val ANALYSIS_BATCH = 8
    internal suspend fun loadAnalysisBatch(context: Context, batch: List<Snapshot>): List<ByteArray?> =
        withContext(Dispatchers.IO) {
            lock.withLock { readAnalysisBatch(storage(context.applicationContext), batch, System.currentTimeMillis()) }
        }

    internal suspend fun readAnalysisBatch(disk: SnapshotBackend, batch: List<Snapshot>, now: Long): List<ByteArray?> {
        require(batch.size <= ANALYSIS_BATCH)
        if (batch.isEmpty()) return emptyList()
        val job = currentCoroutineContext()
        job.ensureActive()
        val read = disk.analysisReader(now)
        return batch.map {
            job.ensureActive()
            try { read(it) }
            catch (failure: SnapshotLocationException) { throw failure }
            catch (_: IOException) { null } // Unreadable metadata must never authorize a sidecar read.
        }
    }

    /** Rejects deleted/expired captures so finishing background work cannot resurrect history. */
    suspend fun saveAnalysis(context: Context, id: String, json: String) = withContext(Dispatchers.IO) {
        if (json.length > SnapshotAnalysisCache.MAX_BYTES) throw IOException("Snapshot analysis exceeds 512 KB.")
        val bytes = json.toByteArray(Charsets.UTF_8)
        lock.withLock {
            val disk = storage(context.applicationContext)
            val snapshot = disk.find(id, System.currentTimeMillis()) ?: throw IOException("This snapshot has expired or was deleted.")
            SnapshotAnalysisCache.validate(snapshot, bytes)
            disk.writeAnalysis(snapshot, bytes)
        }
    }

    /** Explicit user share/attachment only. Grant this content URI temporary read access. */
    suspend fun exportForShare(context: Context, id: String): Uri? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        try {
            lock.withLock {
                val disk = storage(app)
                val now = System.currentTimeMillis()
                val snapshot = disk.find(id, now) ?: return@withLock null
                val cache = File(app.cacheDir, "snapshot-share")
                if (!cache.isDirectory && !cache.mkdirs()) throw IOException("Cannot prepare attachment")
                pruneShareCache(app, disk, now)
                val target = File(cache, sharedPhotoName(snapshot.id))
                val pendingFile = File(cache, sharedPhotoName(snapshot.id) + ".pending")
                try {
                    disk.openImage(snapshot.id).use { source ->
                        val sanitized = PhotoUploadPrivacy.sanitizeEncoded(readSharedPhoto(source))
                        currentCoroutineContext().ensureActive()
                        FileOutputStream(pendingFile).use { output -> output.write(sanitized); output.fd.sync() }
                    }
                    if (target.exists() && !target.delete()) throw IOException("Cannot update attachment")
                    if (!pendingFile.renameTo(target)) throw IOException("Cannot commit attachment")
                    FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", target)
                } finally {
                    pendingFile.delete()
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: OutOfMemoryError) {
            mutableStatus.value = "Not enough memory to prepare this photo. Your saved snapshot is unchanged."
            null
        }
        catch (failure: Exception) {
            if (failure is SnapshotLocationException) mutableStatus.value = failure.message
            android.util.Log.w("CircleSnapshots", "Could not prepare snapshot attachment", failure)
            null
        }
    }

    private suspend fun load(context: Context, id: String, thumbnail: Boolean, maxDimension: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            try {
                lock.withLock {
                val disk = storage(context)
                val metadata = disk.find(id, System.currentTimeMillis()) ?: return@withLock null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                disk.openImage(metadata.id, thumbnail).use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withLock null
                val options = BitmapFactory.Options().apply { inSampleSize = 1 }
                // Android samples in powers of two. Always bound the longest decoded edge.
                while (max(bounds.outWidth, bounds.outHeight) / options.inSampleSize > maxDimension) {
                    options.inSampleSize *= 2
                }
                disk.openImage(metadata.id, thumbnail).use { BitmapFactory.decodeStream(it, null, options) }
                }
            } catch (_: OutOfMemoryError) { null }
            catch (failure: Exception) { if (failure is SnapshotLocationException) mutableStatus.value = failure.message; null }
        }

    internal suspend fun <T> withBackupStorage(context: Context, action: (SnapshotBackend) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { action(storage(context.applicationContext)) }
    }
    internal suspend fun refreshAfterBackup(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock { publish(context, storage(context.applicationContext)) }
    }
    private fun storage(context: Context): SnapshotBackend = SnapshotLocations.current(context)

    // Snapshot IDs start with capturedAt. Only the random suffix belongs in an external URI.
    private fun sharedPhotoName(id: String) = "image-${id.substringAfter('_')}.jpg"

    private suspend fun readSharedPhoto(source: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = source.readSnapshotChunk(buffer)
            if (read < 0) break
            if (read > MAX_SHARED_PHOTO_BYTES - output.size()) throw IOException("This photo is too large to share.")
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun pruneShareCache(context: Context, disk: SnapshotBackend, now: Long) {
        // Query a document-provider gallery once, not once for each shared image.
        val currentNames by lazy { disk.list(now).mapTo(HashSet()) { sharedPhotoName(it.id) } }
        File(context.cacheDir, "snapshot-share").listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val expired = file.lastModified() <= now - 24L * 60L * 60L * 1000L
            val orphan = file.name.endsWith(".jpg") && file.name !in currentNames
            if ((expired || orphan) && !file.delete()) throw IOException("Cannot remove expired shared copy")
        }
    }

    private fun pruneExpiredShareCopies(context: Context, now: Long) {
        File(context.cacheDir, "snapshot-share").listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() <= now - 24L * 60L * 60L * 1000L && !file.delete())
                throw IOException("Cannot remove expired shared copy")
        }
    }

    private fun removeShareCopy(context: Context, id: String) {
        // The disk operation above already validated the identifier.
        val cache = File(context.cacheDir, "snapshot-share")
        // Remove previous timestamp-bearing exports too, without changing saved image files.
        listOf(sharedPhotoName(id), "$id.jpg").forEach { name ->
            val copy = File(cache, name)
            if (copy.exists() && !copy.delete()) throw IOException("Cannot remove shared snapshot copy")
        }
    }

    private fun publish(context: Context, disk: SnapshotBackend) {
        val now = System.currentTimeMillis()
        mutableEntries.value = disk.list(now)
        // Run inside the library lock so a late empty refresh cannot cancel a new save.
        com.plasticbuild.ripple.SnapshotAnalysisEngine.libraryChanged(context, mutableEntries.value.isNotEmpty())
        mutableDeleted.value = disk.listDeleted(now)
        mutableUndo.value = mutableUndo.value.filter { id -> mutableDeleted.value.any { it.id == id } }
    }

    private suspend fun reloadAfterFailure(context: Context) {
        runCatching { lock.withLock { publish(context, storage(context)) } }
    }
}

internal class GalleryFullException : IOException("Gallery storage limit reached")

/** Metadata is committed last, so an interrupted write can never expose a partial image. */
internal class SnapshotDiskStore(
    private val directory: File,
    private val maxBytes: Long = SnapshotStore.MAX_STORAGE_BYTES,
    private val retentionDays: Int = SnapshotStore.RETENTION_DAYS,
    // Keep metadata IO distinct from parsing; injectable only for deterministic storage-fault tests.
    private val openMetadata: (File) -> InputStream = { it.inputStream() },
    private val trashDays: Int = RecentlyDeletedSettings.DEFAULT_DAYS,
) : SnapshotBackend {
    init { require(retentionDays in 0..SnapshotStore.MAX_RETENTION_DAYS) }
    override val identity: String get() = directory.canonicalPath
    companion object {
        const val RETENTION_MS = SnapshotStore.RETENTION_DAYS * 24L * 60L * 60L * 1000L
        private const val ORPHAN_GRACE_MS = 60L * 60L * 1000L
        private val ID = Regex("[0-9]{1,19}_[a-f0-9]{32}")
    }

    fun imageFile(id: String, thumbnail: Boolean = false): File {
        require(ID.matches(id)) { "Invalid snapshot identifier" }
        return File(directory, if (thumbnail) "$id.thumb.jpg" else "$id.jpg")
    }

    private fun metadataFile(id: String): File {
        require(ID.matches(id)) { "Invalid snapshot identifier" }
        return File(directory, "$id.meta")
    }

    override fun list(now: Long): List<Snapshot> = directory.listFiles()
        ?.asSequence()?.filter { it.name.endsWith(".meta") }
        ?.mapNotNull { readMetadata(it) }
        ?.filter { it.deletedAt == null && isCurrent(it, now) && imageFile(it.id).isFile && imageFile(it.id, true).isFile }
        ?.sortedWith(compareByDescending<Snapshot> { it.pinned }.thenByDescending { it.capturedAt })?.toList() ?: emptyList()

    override fun find(id: String, now: Long): Snapshot? {
        if (!ID.matches(id)) return null
        return readMetadata(metadataFile(id))?.takeIf { it.deletedAt == null && isCurrent(it, now) }
    }

    override fun hasFiles(id: String): Boolean = metadataFile(id).exists() || imageFile(id).exists() || imageFile(id, true).exists() ||
        File(directory, "$id.pin").exists() ||
        directory.listFiles()?.any { SnapshotAnalysisCache.snapshotId(it.name) == id || SnapshotLibraryState.snapshotId(it.name) == id } == true

    private fun isCurrent(snapshot: Snapshot, now: Long) = SnapshotLibraryState.retained(snapshot, now, retentionDays, trashDays)

    override fun listDeleted(now: Long): List<Snapshot> = directory.listFiles()?.filter { it.name.endsWith(".meta") }
        ?.mapNotNull(::readMetadata)?.filter { it.deletedAt != null && isCurrent(it, now) && imageFile(it.id).isFile && imageFile(it.id, true).isFile }
        ?.sortedByDescending { it.deletedAt }.orEmpty()

    override fun writeLibraryState(snapshot: Snapshot) {
        if (!metadataFile(snapshot.id).isFile) throw IOException("This snapshot was deleted.")
        val bytes = SnapshotLibraryState.encode(snapshot)
        val target = File(directory, SnapshotLibraryState.name(snapshot, bytes))
        val old = directory.listFiles()?.filter { SnapshotLibraryState.snapshotId(it.name) == snapshot.id && !it.name.endsWith(".pending") }.orEmpty()
        val pending = File(target.path + ".pending")
        try {
            if (target.exists()) {
                SnapshotLibraryState.decode(snapshot.captureRecord(), target.name, target.readBytes())
            } else {
            FileOutputStream(pending).use { it.write(bytes); it.fd.sync() }
            SnapshotLibraryState.decode(snapshot.captureRecord(), target.name, pending.readBytes())
            if (!pending.renameTo(target)) throw IOException("Could not save snapshot library state.")
            }
        } finally { pending.delete() }
        old.filter { it != target }.forEach { if (!it.delete() && it.exists()) throw IOException("Could not remove old snapshot library state.") }
    }

    override fun save(bitmap: Bitmap, capturedAt: Long, stillAccepted: () -> Boolean): Snapshot? {
        if (bitmap.isRecycled || !stillAccepted()) return null
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create gallery")
        val currentBytes = directory.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
        if (currentBytes >= maxBytes) throw GalleryFullException()
        val id = "${capturedAt}_${UUID.randomUUID().toString().replace("-", "")}"
        val image = imageFile(id)
        val thumbnail = imageFile(id, true)
        val metadata = metadataFile(id)
        val pendingImage = File(directory, "$id.jpg.pending")
        val pendingThumbnail = File(directory, "$id.thumb.jpg.pending")
        val pendingMetadata = File(directory, "$id.meta.pending")
        var softwareCopy: Bitmap? = null
        var thumb: Bitmap? = null
        var committed = false
        try {
            // Hardware bitmaps cannot be compressed; only this private copy may be recycled.
            val source = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also { softwareCopy = it }
                    ?: throw IOException("Cannot read captured image")
            } else bitmap
            encode(source, pendingImage, 94)
            val ratio = minOf(1.0, 384.0 / max(source.width, source.height))
            val scaled = Bitmap.createScaledBitmap(source,
                max(1, (source.width * ratio).roundToInt()),
                max(1, (source.height * ratio).roundToInt()), true)
            thumb = scaled
            encode(scaled, pendingThumbnail, 86)
            val byteCount = pendingImage.length() + pendingThumbnail.length()
            val snapshot = Snapshot(id, capturedAt, source.width, source.height, byteCount)
            writeMetadata(pendingMetadata, snapshot)
            if (currentBytes + byteCount + pendingMetadata.length() > maxBytes) throw GalleryFullException()
            if (!stillAccepted()) return null
            if (!pendingImage.renameTo(image) || !pendingThumbnail.renameTo(thumbnail)
                || !pendingMetadata.renameTo(metadata)) throw IOException("Cannot commit gallery capture")
            committed = true
            return snapshot
        } finally {
            if (thumb !== bitmap && thumb !== softwareCopy) thumb?.recycle()
            softwareCopy?.recycle()
            pendingImage.delete()
            pendingThumbnail.delete()
            pendingMetadata.delete()
            if (!committed) {
                image.delete()
                thumbnail.delete()
                metadata.delete()
            }
        }
    }

    override fun openImage(id: String, thumbnail: Boolean): InputStream = imageFile(id, thumbnail).inputStream()

    override fun setPinned(id: String, pinned: Boolean) {
        require(ID.matches(id))
        if (!metadataFile(id).isFile) throw IOException("This snapshot was deleted.")
        // Independent pin metadata leaves the immutable capture record untouched.
        val marker = File(directory, "$id.pin")
        if (pinned && !marker.isFile) {
            val pending = File(directory, "$id.pin.pending")
            try {
                FileOutputStream(pending).use { it.fd.sync() }
                if (!pending.renameTo(marker)) throw IOException("Could not pin snapshot.")
            } finally { pending.delete() }
        } else if (!pinned && marker.exists() && !marker.delete()) throw IOException("Could not unpin snapshot.")
    }

    override fun readAnalysis(snapshot: Snapshot): ByteArray? = readAnalysis(snapshot, directory.listFiles()?.toList().orEmpty())
    override fun analysisReader(activeAt: Long?): (Snapshot) -> ByteArray? {
        val listing = directory.listFiles().orEmpty()
        val files = listing.filter { SnapshotAnalysisCache.snapshotId(it.name) != null }
            .groupBy { SnapshotAnalysisCache.snapshotId(it.name) }
        val states = if (activeAt == null) emptyMap() else listing.filter {
            !it.name.endsWith(".pending") && SnapshotLibraryState.snapshotId(it.name) != null
        }.groupBy { SnapshotLibraryState.snapshotId(it.name) }
        return read@{ snapshot ->
            val candidates = files[snapshot.id] ?: return@read null
            if (activeAt != null && (snapshot.deletedAt != null || !isCurrent(snapshot, activeAt) ||
                    readMetadata(metadataFile(snapshot.id), states[snapshot.id].orEmpty()) != snapshot)) return@read null
            readAnalysis(snapshot, candidates)
        }
    }
    private fun readAnalysis(snapshot: Snapshot, files: Collection<File>): ByteArray? = files.asSequence()
        .filter { it.isFile && !it.name.endsWith(".pending") && SnapshotAnalysisCache.snapshotId(it.name) == snapshot.id }
        .mapNotNull { file ->
            try { val bytes = file.inputStream().use(SnapshotAnalysisCache::read)
                SnapshotAnalysisCache.verified(snapshot, file.name, bytes)?.let { it to bytes }
            } catch (_: IOException) { null }
        }.maxByOrNull { it.first }?.second

    override fun writeAnalysis(snapshot: Snapshot, bytes: ByteArray) {
        if (readMetadata(metadataFile(snapshot.id)) != snapshot) throw IOException("This snapshot was deleted or changed.")
        val completedAt = SnapshotAnalysisCache.validate(snapshot, bytes)
        val previous = readAnalysis(snapshot)
        if (previous != null && SnapshotAnalysisCache.validate(snapshot, previous) > completedAt) return
        val target = File(directory, SnapshotAnalysisCache.name(snapshot.id, bytes))
        val old = directory.listFiles()?.filter { it.isFile && SnapshotAnalysisCache.snapshotId(it.name) == snapshot.id }.orEmpty()
        if (target.exists()) {
            if (!target.inputStream().use(SnapshotAnalysisCache::read).contentEquals(bytes)) throw IOException("Conflicting snapshot analysis file.")
        } else {
            val used = directory.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
            if (used + bytes.size > maxBytes) throw GalleryFullException()
            val pending = File(target.path + ".pending")
            try {
                FileOutputStream(pending).use { it.write(bytes); it.fd.sync() }
                if (!pending.inputStream().use(SnapshotAnalysisCache::read).contentEquals(bytes)) throw IOException("Snapshot analysis verification failed.")
                if (!pending.renameTo(target)) throw IOException("Could not save snapshot analysis.")
            } finally { pending.delete() }
        }
        old.filter { it != target }.forEach { if (!it.delete() && it.exists()) throw IOException("Could not clean up older snapshot analysis.") }
    }

    override fun importSnapshot(snapshot: Snapshot, original: () -> InputStream, thumbnail: () -> InputStream): Boolean {
        require(ID.matches(snapshot.id))
        val old = readMetadata(metadataFile(snapshot.id))
        if (old != null) {
            if (old.captureRecord().copy(pinned = snapshot.pinned) != snapshot.captureRecord() || original().use { copySnapshotBytes(it, null) } != openImage(snapshot.id).use { copySnapshotBytes(it, null) } ||
                thumbnail().use { copySnapshotBytes(it, null) } != openImage(snapshot.id, true).use { copySnapshotBytes(it, null) })
                throw IOException("A different snapshot already uses this identifier in the chosen folder.")
            setPinned(snapshot.id, snapshot.pinned)
            if (snapshot.libraryRevision > 0) writeLibraryState(snapshot)
            return false
        }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create gallery")
        val image = imageFile(snapshot.id); val thumb = imageFile(snapshot.id, true); val meta = metadataFile(snapshot.id)
        if (image.exists() || thumb.exists() || meta.exists() || File(directory, "${snapshot.id}.pin").exists()) throw IOException("An incomplete snapshot already exists in the chosen folder. Refresh it and try again.")
        val parts = listOf(File(image.path + ".pending"), File(thumb.path + ".pending"), File(meta.path + ".pending"))
        val currentBytes = directory.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
        if (currentBytes + snapshot.sizeBytes + 4096L > maxBytes) throw GalleryFullException()
        var committed = false
        try {
            fun copy(source: () -> InputStream, file: File): SnapshotDigest {
                val written = source().use { input -> FileOutputStream(file).use { output -> copySnapshotBytes(input, output).also { output.fd.sync() } } }
                if (written != file.inputStream().use { copySnapshotBytes(it, null) }) throw IOException("Snapshot verification failed during the move.")
                return written
            }
            val a = copy(original, parts[0]); val b = copy(thumbnail, parts[1])
            if (a.bytes + b.bytes != snapshot.sizeBytes) throw IOException("The snapshot size changed during the move.")
            writeMetadata(parts[2], snapshot)
            if (!parts[0].renameTo(image) || !parts[1].renameTo(thumb) || !parts[2].renameTo(meta)) throw IOException("Cannot finish moving the snapshot")
            if (snapshot.pinned) setPinned(snapshot.id, true)
            if (snapshot.libraryRevision > 0) writeLibraryState(snapshot)
            committed = true
            return true
        } finally {
            parts.forEach { it.delete() }
            if (!committed) listOf(meta, image, thumb, File(directory, "${snapshot.id}.pin")).forEach { it.delete() }
        }
    }

    private fun encode(bitmap: Bitmap, file: File, quality: Int) {
        FileOutputStream(file).use {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it)) throw IOException("Image encoding failed")
            it.fd.sync()
        }
    }

    private fun writeMetadata(file: File, snapshot: Snapshot) {
        val properties = Properties().apply {
            setProperty("version", "1")
            setProperty("id", snapshot.id)
            setProperty("capturedAt", snapshot.capturedAt.toString())
            setProperty("width", snapshot.width.toString())
            setProperty("height", snapshot.height.toString())
            setProperty("sizeBytes", snapshot.sizeBytes.toString())
        }
        FileOutputStream(file).use { properties.store(it, null); it.fd.sync() }
    }

    private fun readMetadata(file: File, indexedStates: List<File>? = null): Snapshot? = try {
        if (!file.isFile || file.length() > 4096) null else {
            val values = Properties().apply { openMetadata(file).use(::load) }
            val id = values.getProperty("id") ?: ""
            if (values.getProperty("version") != "1" || !ID.matches(id) || file.name != "$id.meta") null else {
                val time = values.getProperty("capturedAt").toLong()
                val width = values.getProperty("width").toInt()
                val height = values.getProperty("height").toInt()
                val bytes = values.getProperty("sizeBytes").toLong()
                if (time <= 0L || width !in 1..32768 || height !in 1..32768 || bytes <= 0L
                    || id.substringBefore('_').toLong() != time) null
                else {
                    val record = Snapshot(id, time, width, height, bytes, pinned = File(directory, "$id.pin").isFile)
                    val states = indexedStates ?: directory.listFiles()?.filter { SnapshotLibraryState.snapshotId(it.name) == id && !it.name.endsWith(".pending") }.orEmpty()
                    SnapshotLibraryState.current(record, states.map { state ->
                        if (state.length() > SnapshotLibraryState.MAX_BYTES) throw IOException("Snapshot library state is too large.")
                        state.name to state.readBytes()
                    })
                }
            }
        }
    } catch (failure: IOException) {
        // An unreadable index is not proof of corruption: cleanup must preserve its capture.
        throw failure
    } catch (failure: SecurityException) {
        throw failure
    } catch (_: Exception) { null }

    override fun delete(id: String) {
        val metadata = metadataFile(id)
        // Remove the index entry first; partially deleted images are never offered for viewing.
        val files = listOf(metadata, imageFile(id), imageFile(id, true), File(directory, "$id.pin")) +
            directory.listFiles()?.filter { SnapshotAnalysisCache.snapshotId(it.name) == id || SnapshotLibraryState.snapshotId(it.name) == id }.orEmpty()
        var failed = false
        files.forEach { if (it.exists() && !it.delete()) failed = true }
        if (failed) throw IOException("Cannot remove snapshot")
    }

    override fun deleteAll() {
        var failed = false
        directory.listFiles()?.forEach { file ->
            // The store creates only files. Never recursively follow unexpected directories.
            if (file.isFile && !file.delete()) failed = true
        }
        if (failed) throw IOException("Cannot clear snapshot history")
    }

    override fun cleanup(now: Long) {
        val files = directory.listFiles() ?: return
        val validIds = HashSet<String>()
        files.filter { it.name.endsWith(".meta") }.forEach { file ->
            val snapshot = readMetadata(file)
            if (snapshot != null && isCurrent(snapshot, now)
                && imageFile(snapshot.id).isFile && imageFile(snapshot.id, true).isFile) {
                validIds += snapshot.id
            } else if (snapshot != null) {
                delete(snapshot.id)
            } else {
                file.delete()
            }
        }
        files.forEach { file ->
            val name = file.name
            val id = when {
                SnapshotLibraryState.snapshotId(name) != null -> SnapshotLibraryState.snapshotId(name)
                SnapshotAnalysisCache.snapshotId(name) != null -> SnapshotAnalysisCache.snapshotId(name)
                name.endsWith(".thumb.jpg") -> name.removeSuffix(".thumb.jpg")
                name.endsWith(".jpg") -> name.removeSuffix(".jpg")
                name.endsWith(".pin") -> name.removeSuffix(".pin")
                else -> null
            }
            if (file.isFile && file.lastModified() <= now - ORPHAN_GRACE_MS
                && (name.endsWith(".pending") || (id != null && id !in validIds))) {
                file.delete()
            }
        }
    }
}
