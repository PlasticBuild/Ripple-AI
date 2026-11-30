package com.plasticbuild.ripple

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID

internal data class OfflinePdfInput(val id: String, val name: String, val mime: String, val size: Long,
                                   internal val file: File)

/** Original file bytes are transient. A rejected batch never publishes a partial document. */
internal class OfflinePdfInputs(private val directory: File, private val owner: String,
                                private val maxFileBytes: Long = OfflinePdfBridge.MAX_INPUT_BYTES,
                                private val maxTotalBytes: Long = OfflinePdfBridge.MAX_BATCH_BYTES,
                                private val maxFiles: Int = OfflinePdfBridge.MAX_INPUT_FILES) : Closeable {
    data class Source(val name: String, val mime: String, val declaredSize: Long? = null,
                      val open: () -> InputStream)
    private val ready = linkedMapOf<String, OfflinePdfInput>()
    private val pending = linkedSetOf<File>()
    private val streams = linkedSetOf<Closeable>()
    private var closed = false
    private var importing = false
    private var retained = 0L

    init {
        require(maxFileBytes in 1..OfflinePdfBridge.MAX_INPUT_BYTES &&
            maxTotalBytes in 1..OfflinePdfBridge.MAX_BATCH_BYTES && maxFiles in 1..OfflinePdfBridge.MAX_INPUT_FILES)
        require(directory.isDirectory || directory.mkdirs()) { "Could not prepare the private input workspace." }
    }

    /** [accept] must still match the captured picker receipt; it is checked during and after IO. */
    fun copy(owner: String, sources: List<Source>, accept: () -> Boolean): List<OfflinePdfInput> {
        val available = synchronized(this) {
            owns(owner); check(!importing) { "Another file selection is still being prepared." }
            require(sources.isNotEmpty() && sources.size <= maxFiles - ready.size) { "Select at most $maxFiles files in this workspace." }
            sources.forEach { source -> require(source.declaredSize == null || source.declaredSize in 0..maxFileBytes) { "A selected file exceeds the workspace limit." } }
            check(accept()) { "This file selection has been replaced." }
            importing = true
            maxTotalBytes - retained
        }
        val batch = mutableListOf<OfflinePdfInput>()
        val created = mutableListOf<File>()
        var batchBytes = 0L
        try {
            for (source in sources) {
                checkCurrent(owner, accept)
                val id = UUID.randomUUID().toString()
                val partial = File(directory, "$id.partial")
                synchronized(this) { owns(owner); check(accept()); pending.add(partial) }
                created.add(partial)
                var bytes = 0L
                source.open().use { input ->
                    var output: FileOutputStream? = null
                    try {
                        // A provider can return after close. Never recreate a file in that case.
                        val sink = synchronized(this) {
                            owns(owner); check(accept())
                            streams.add(input)
                            FileOutputStream(partial).also { streams.add(it) }
                        }
                        output = sink
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            checkCurrent(owner, accept)
                            var count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) {
                                val single = input.read()
                                if (single < 0) break
                                buffer[0] = single.toByte(); count = 1
                            }
                            require(bytes <= maxFileBytes - count && batchBytes <= available - count) { "The selected files exceed the workspace limit." }
                            sink.write(buffer, 0, count)
                            bytes += count; batchBytes += count
                        }
                    } finally {
                        runCatching { output?.close() }
                        synchronized(this) { streams.remove(input); output?.let { streams.remove(it) } }
                    }
                }
                checkCurrent(owner, accept)
                val target = File(directory, "$id.input")
                synchronized(this) {
                    owns(owner); check(accept())
                    if (!partial.renameTo(target)) throw IOException("Could not prepare the selected file.")
                    pending.remove(partial); pending.add(target)
                    created.add(target)
                }
                batch.add(OfflinePdfInput(id, OfflinePdfBridge.filename(source.name), OfflinePdfBridge.mime(source.mime), bytes, target))
            }
            synchronized(this) {
                owns(owner); check(accept()) { "This file selection has been replaced." }
                batch.forEach { ready[it.id] = it; pending.remove(it.file) }
                retained += batchBytes
            }
            return batch.toList()
        } catch (failure: Throwable) {
            synchronized(this) { created.forEach { pending.remove(it); it.delete() } }
            throw failure
        } finally { synchronized(this) { importing = false } }
    }

    @Synchronized fun input(owner: String, id: String): OfflinePdfInput {
        owns(owner)
        return ready[id]?.takeIf { it.file.isFile && it.file.length() == it.size }
            ?: throw IOException("This input is no longer available.")
    }

    override fun close() {
        val owned = synchronized(this) {
            if (closed) return
            closed = true
            val result = streams.toList() to (pending.toList() + ready.values.map { it.file })
            streams.clear(); pending.clear(); ready.clear(); retained = 0L
            result
        }
        // Closing an active provider FD interrupts a blocked read; final IO cleanup retries deletion.
        owned.first.forEach { runCatching { it.close() } }
        owned.second.forEach { it.delete() }
    }

    private fun checkCurrent(owner: String, accept: () -> Boolean) = synchronized(this) {
        owns(owner); check(accept()) { "This file selection has been replaced." }
    }
    private fun owns(value: String) { check(!closed && value == owner) { "This PDF workspace has closed or been replaced." } }
}
