package com.plasticbuild.ripple

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

internal data class OfflinePdfArtifact(val id: String, val name: String, val mime: String, val size: Long,
                                      val sha256: String, internal val file: File)

/** Serialized, bounded stream receiver. It never saves to a picked destination by itself. */
internal class OfflinePdfBridge(private val directory: File, val nonce: String = UUID.randomUUID().toString()) : java.io.Closeable {
    private data class Transfer(val id: String, val name: String, val mime: String, val expected: Long,
                                val file: File, val output: FileOutputStream, val digest: MessageDigest,
                                var bytes: Long = 0, var sequence: Int = 0)
    private var transfer: Transfer? = null
    private val completed = linkedMapOf<String, OfflinePdfArtifact>()
    private var closed = false
    private var retained = 0L

    init { require(directory.isDirectory || directory.mkdirs()) { "Could not prepare the private PDF workspace." } }

    @Synchronized fun begin(owner: String, id: String, name: String, mime: String, size: Long) {
        owns(owner)
        require(transfer == null) { "Another export is still being prepared." }
        require(validId(id) && id !in completed) { "Invalid export identity." }
        require(completed.size < MAX_OUTPUT_FILES) { "Save or close the current workspace before preparing more exports." }
        require(size in 0..MAX_OUTPUT_BYTES && retained <= MAX_OUTPUT_BYTES - size) { "Workspace exports are limited to 512 MiB. Save or close the current workspace first." }
        val target = File(directory, "$id.partial")
        try {
            transfer = Transfer(id, filename(name), mime(mime), size, target, FileOutputStream(target), MessageDigest.getInstance("SHA-256"))
        } catch (failure: Throwable) { target.delete(); throw failure }
    }

    @Synchronized fun chunk(owner: String, id: String, sequence: Int, encoded: String) {
        owns(owner)
        val current = transfer ?: throw IOException("This export is no longer active.")
        require(current.id == id && current.sequence == sequence) { "Stale or out-of-order export chunk." }
        require(encoded.length <= MAX_ENCODED_CHUNK) { "The export chunk is too large." }
        val data = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { throw IOException("Invalid export data.") }
        require(data.isNotEmpty() && data.size <= CHUNK_BYTES && current.bytes <= current.expected - data.size) { "The export exceeds its declared size." }
        try {
            current.output.write(data); current.digest.update(data)
            current.bytes += data.size; current.sequence++
        } catch (failure: Throwable) { discardTransfer(); throw failure }
    }

    @Synchronized fun complete(owner: String, id: String): OfflinePdfArtifact {
        owns(owner)
        val current = transfer ?: throw IOException("This export is no longer active.")
        require(current.id == id && current.bytes == current.expected) { "The export is incomplete." }
        val target = File(directory, "$id.ready")
        try {
            // Allocate metadata before renaming; a failed allocation must not leave an unowned .ready.
            val artifact = OfflinePdfArtifact(id, current.name, current.mime, current.bytes,
                current.digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }, target)
            current.output.flush(); current.output.close()
            if (!current.file.renameTo(target)) throw IOException("Could not finish preparing this export.")
            return artifact.also {
                completed[id] = it; retained += it.size; transfer = null
            }
        } catch (failure: Throwable) { target.delete(); discardTransfer(); throw failure }
    }

    @Synchronized fun artifact(owner: String, id: String): OfflinePdfArtifact {
        owns(owner)
        return completed[id]?.takeIf { it.file.isFile && it.file.length() == it.size }
            ?: throw IOException("This prepared export is no longer available.")
    }

    @Synchronized fun discard(owner: String, id: String) {
        owns(owner)
        if (transfer?.id == id) discardTransfer()
        completed.remove(id)?.let { retained -= it.size; it.file.delete() }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true; discardTransfer()
        completed.values.forEach { it.file.delete() }; completed.clear(); retained = 0
    }

    private fun owns(owner: String) { check(!closed && owner == nonce) { "This PDF workspace has closed or been replaced." } }
    private fun discardTransfer() { transfer?.let { runCatching { it.output.close() }; it.file.delete() }; transfer = null }

    companion object {
        const val MAX_OUTPUT_BYTES = 512L * 1024 * 1024
        const val MAX_INPUT_BYTES = 128L * 1024 * 1024
        const val MAX_BATCH_BYTES = 512L * 1024 * 1024
        const val MAX_INPUT_FILES = 32
        const val MAX_OUTPUT_FILES = 32
        const val CHUNK_BYTES = 48 * 1024
        const val MAX_ENCODED_CHUNK = CHUNK_BYTES / 3 * 4
        private fun validId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
        internal fun filename(value: String): String = value.replace(Regex("[\\p{Cc}/\\\\]"), "_").trim().take(180).ifBlank { "Document" }
        internal fun mime(value: String): String = value.substringBefore(';').trim().takeIf {
            it.length <= 120 && Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+").matches(it)
        } ?: "application/octet-stream"
    }
}
