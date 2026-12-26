package com.plasticbuild.ripple.data

import android.graphics.Bitmap
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Properties

internal interface SnapshotBackend {
    val identity: String
    fun list(now: Long): List<Snapshot>
    fun listDeleted(now: Long): List<Snapshot> = emptyList()
    fun writeLibraryState(snapshot: Snapshot) { throw IOException("Snapshot library changes are not supported by this store.") }
    fun find(id: String, now: Long): Snapshot?
    fun hasFiles(id: String): Boolean
    fun save(bitmap: Bitmap, capturedAt: Long, stillAccepted: () -> Boolean = { true }): Snapshot?
    fun openImage(id: String, thumbnail: Boolean = false): InputStream
    /** Existing IDs must match exactly; never overwrite a conflicting capture. */
    fun importSnapshot(snapshot: Snapshot, original: () -> InputStream, thumbnail: () -> InputStream): Boolean
    fun readAnalysis(snapshot: Snapshot): ByteArray?
    fun writeAnalysis(snapshot: Snapshot, bytes: ByteArray)
    /** Share one listing per search or progress batch. For cached gallery rows,
     * pass activeAt to revalidate the stored record and retention before reading. */
    fun analysisReader(activeAt: Long? = null): (Snapshot) -> ByteArray? = { snapshot ->
        if (activeAt == null || find(snapshot.id, activeAt) == snapshot) readAnalysis(snapshot) else null
    }
    fun setPinned(id: String, pinned: Boolean)
    fun delete(id: String)
    fun deleteAll()
    fun cleanup(now: Long)
}

internal class SnapshotLocationException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal object SnapshotMetadata {
    val idPattern = Regex("[0-9]{1,19}_[a-f0-9]{32}")
    fun encode(snapshot: Snapshot): ByteArray = ByteArrayOutputStream().use { output ->
        Properties().apply {
            setProperty("version", "1"); setProperty("id", snapshot.id)
            setProperty("capturedAt", snapshot.capturedAt.toString())
            setProperty("width", snapshot.width.toString()); setProperty("height", snapshot.height.toString())
            setProperty("sizeBytes", snapshot.sizeBytes.toString())
        }.store(output, null)
        output.toByteArray()
    }
    fun decode(name: String, bytes: ByteArray): Snapshot? = try {
        if (bytes.size > 4096) null else {
            val values = Properties().apply { ByteArrayInputStream(bytes).use(::load) }
            val id = values.getProperty("id") ?: ""
            val time = values.getProperty("capturedAt").toLong()
            val width = values.getProperty("width").toInt()
            val height = values.getProperty("height").toInt()
            val size = values.getProperty("sizeBytes").toLong()
            if (values.getProperty("version") != "1" || !idPattern.matches(id) || name != "$id.meta" ||
                time <= 0L || width !in 1..32768 || height !in 1..32768 || size <= 0L || id.substringBefore('_').toLong() != time) null
            else Snapshot(id, time, width, height, size)
        }
    } catch (_: Exception) { null }
    fun ownedFile(name: String): Boolean {
        if (SnapshotLibraryState.snapshotId(name) != null) return true
        if (SnapshotAnalysisCache.snapshotId(name) != null) return true
        val id = when {
            name.endsWith(".thumb.jpg") -> name.removeSuffix(".thumb.jpg")
            name.endsWith(".jpg") -> name.removeSuffix(".jpg")
            name.endsWith(".meta") -> name.removeSuffix(".meta")
            name.endsWith(".pin") -> name.removeSuffix(".pin")
            name.endsWith(".pending") -> return ownedFile(name.removeSuffix(".pending"))
            else -> return false
        }
        return idPattern.matches(id)
    }
}

/** Document providers can return a broken stream. Never spin under the gallery lock. */
internal fun InputStream.readSnapshotChunk(buffer: ByteArray, offset: Int = 0): Int {
    require(offset in buffer.indices)
    val count = read(buffer, offset, buffer.size - offset)
    if (count == 0) throw IOException("Snapshot stream made no progress.")
    return count
}

internal data class SnapshotDigest(val bytes: Long, val sha256: List<Byte>)
internal fun copySnapshotBytes(input: InputStream, output: OutputStream?, maxBytes: Long = SnapshotStore.MAX_STORAGE_BYTES): SnapshotDigest {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val size = input.readSnapshotChunk(buffer)
        if (size < 0) break
        total += size
        if (total > maxBytes) throw GalleryFullException()
        output?.write(buffer, 0, size)
        digest.update(buffer, 0, size)
    }
    return SnapshotDigest(total, digest.digest().toList())
}

/** Copies are verified by each backend before its metadata commit. Source data stays untouched. */
internal fun copySnapshotHistory(source: SnapshotBackend, target: SnapshotBackend, snapshots: List<Snapshot>) {
    if (source.identity == target.identity) return
    snapshots.forEach { snapshot ->
        target.importSnapshot(snapshot, { source.openImage(snapshot.id) }, { source.openImage(snapshot.id, true) })
        source.readAnalysis(snapshot)?.let { target.writeAnalysis(snapshot, it) }
    }
}
