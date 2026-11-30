package com.plasticbuild.ripple

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal data class DocumentToolPackEntry(val path: String, val bytes: Long, val sha256: String)
internal data class DocumentToolPackSpec(val bytes: Long, val sha256: String, val entries: List<DocumentToolPackEntry>) {
    companion object {
        const val MAX_ZIP_BYTES = 600L * 1024 * 1024
        const val MAX_EXPANDED_BYTES = 512L * 1024 * 1024
        val THIN = setOf("offline-pdf/assistant-pdf-tools.json", "offline-pdf/conversion/catalog.json", "offline-pdf/ripple-shared-assets.json")
        fun safePath(path: String): Boolean = path.startsWith(OfflinePdfAssets.ROOT) &&
            path.matches(Regex("[A-Za-z0-9/._@+\\-]+")) &&
            path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
        fun parse(json: JSONObject): DocumentToolPackSpec {
            require(json.keys().asSequence().toSet() == setOf("schema", "zipBytes", "zipSha256", "entries"))
            require(json.getInt("schema") == 1)
            val bytes = json.getLong("zipBytes")
            val sha = json.getString("zipSha256")
            require(bytes in 1..MAX_ZIP_BYTES && sha.matches(Regex("[a-f0-9]{64}")))
            val rows = json.getJSONArray("entries")
            require(rows.length() in 1..2500)
            var total = 0L
            val entries = (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                require(row.keys().asSequence().toSet() == setOf("path", "bytes", "sha256"))
                val entry = DocumentToolPackEntry(row.getString("path"), row.getLong("bytes"), row.getString("sha256"))
                require(safePath(entry.path) && entry.path !in THIN && entry.bytes in 0..128L * 1024 * 1024 &&
                    entry.sha256.matches(Regex("[a-f0-9]{64}")))
                total = Math.addExact(total, entry.bytes)
                require(total <= MAX_EXPANDED_BYTES)
                entry
            }
            require(entries.map { it.path }.distinct().size == entries.size)
            require(entries.map { it.path } == entries.map { it.path }.sorted())
            return DocumentToolPackSpec(bytes, sha, entries)
        }
    }
}

/** The archive is never extracted. A process-shared file lock protects workspaces and every open stream. */
internal class DocumentToolPackStore(folder: File, private val spec: DocumentToolPackSpec,
    private val busy: () -> Boolean = { false }, private val freeBytes: (() -> Long)? = null) {
    private val root = folder.canonicalFile
    private val archive get() = child("pack.zip")
    private val marker get() = child("installed.txt")
    private val partial get() = child("import.partial")
    private fun child(name: String): File = File(root, name).also {
        if (it.canonicalFile != it.absoluteFile) throw IOException("The document pack storage is unavailable.")
    }
    private val markerText get() = "${spec.sha256}\n${spec.bytes}"
    fun installed(): Boolean = archive.isFile && archive.length() == spec.bytes && marker.isFile &&
        marker.length() <= 128 && runCatching { marker.readText(Charsets.US_ASCII) == markerText }.getOrDefault(false)
    fun storedBytes(): Long = listOf(archive, partial, marker).sumOf { if (it.isFile) it.length() else 0L }

    private class Readers(val file: RandomAccessFile, val lock: FileLock, var count: Int)
    companion object {
        private val readers = mutableMapOf<String, Readers>()
        const val STORAGE_RESERVE = 64L * 1024 * 1024
    }
    /** Whole-workspace lease also covers gaps between individual browser asset requests. */
    fun lease(): Closeable = synchronized(readers) {
        if (!installed()) throw IOException(DocumentToolPack.INSTALL_MESSAGE)
        val key = root.path
        val current = readers[key]
        if (current != null) current.count++ else {
            val file = RandomAccessFile(child("pack.lock"), "rw")
            val lock = try { file.channel.tryLock(0, Long.MAX_VALUE, true) } catch (_: Exception) { null }
            if (lock == null) { file.close(); throw IOException("The document pack is being changed. Try again after it finishes.") }
            if (!installed()) { lock.release(); file.close(); throw IOException(DocumentToolPack.INSTALL_MESSAGE) }
            readers[key] = Readers(file, lock, 1)
        }
        val closed = AtomicBoolean(false)
        Closeable {
            if (closed.compareAndSet(false, true)) synchronized(readers) {
                val held = requireNotNull(readers[key])
                if (--held.count == 0) {
                    readers.remove(key)
                    try { held.lock.release() } finally { held.file.close() }
                }
            }
        }
    }
    fun open(path: String): InputStream {
        if (!DocumentToolPackSpec.safePath(path) || spec.entries.none { it.path == path }) throw IOException("Unknown document pack asset.")
        val lease = lease()
        var zip: ZipFile? = null
        try {
            zip = ZipFile(archive)
            val entry = zip.getEntry(path) ?: throw IOException("The document pack is incomplete.")
            val stream = zip.getInputStream(entry)
            val ownedZip = requireNotNull(zip)
            return object : FilterInputStream(stream) {
                private val closed = AtomicBoolean(false)
                override fun close() {
                    if (closed.compareAndSet(false, true)) try { super.close() }
                    finally { try { ownedZip.close() } finally { lease.close() } }
                }
            }
        } catch (failure: Throwable) { try { zip?.close() } finally { lease.close() }; throw failure }
    }
    private fun <T> exclusive(block: () -> T): T {
        if (busy()) throw IOException("Close document tools and wait for processing to finish first.")
        check(root.isDirectory || root.mkdirs()) { "Document pack storage could not be prepared." }
        RandomAccessFile(child("pack.lock"), "rw").use { file ->
            val lock = try { file.channel.tryLock() } catch (_: Exception) { null }
                ?: throw IOException("Close document tools and wait for open files to finish first.")
            lock.use {
                if (busy()) throw IOException("Close document tools and wait for processing to finish first.")
                return block()
            }
        }
    }
    /** Full archive hash plus exact central-directory inventory; no untrusted paths are extracted. */
    internal fun verify(file: File) {
        if (file.length() != spec.bytes) throw IOException("Choose the matching Ripple document tool pack ZIP.")
        ZipFile(file).use { zip ->
            val expected = spec.entries.associateBy { it.path }
            val seen = mutableSetOf<String>()
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val row = expected[entry.name] ?: throw IOException("This document pack contains an unexpected entry.")
                if (entry.isDirectory || !seen.add(entry.name) || entry.size != row.bytes ||
                    entry.method !in setOf(ZipEntry.STORED, ZipEntry.DEFLATED)) throw IOException("This document pack is incomplete or unsupported.")
            }
            if (seen != expected.keys) throw IOException("This document pack is incomplete.")
        }
    }
    suspend fun install(open: () -> InputStream, progress: (Long, Long) -> Unit = { _, _ -> }) = withContext(Dispatchers.IO) {
        val execution = currentCoroutineContext()
        exclusive {
            execution.ensureActive()
            if ((freeBytes?.invoke() ?: root.usableSpace) < spec.bytes + STORAGE_RESERVE)
                throw IOException("Free enough space for the document pack plus 64 MiB, then try again.")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                var reported = 0L
                open().use { input -> partial.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        execution.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total = Math.addExact(total, count.toLong())
                        if (total > spec.bytes) throw IOException("Choose the matching Ripple document tool pack ZIP.")
                        output.write(buffer, 0, count); digest.update(buffer, 0, count)
                        if (total == spec.bytes || total - reported >= 4L * 1024 * 1024) {
                            progress(total, spec.bytes); reported = total
                        }
                    }
                } }
                execution.ensureActive()
                val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                if (total != spec.bytes || actual != spec.sha256) throw IOException("The document pack could not be verified. Choose the matching ZIP supplied with this build.")
                verify(partial)
                execution.ensureActive()
                Files.move(partial.toPath(), archive.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                val next = child("installed.new")
                next.writeText(markerText, Charsets.US_ASCII)
                Files.move(next.toPath(), marker.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                check(installed())
            } finally { partial.delete(); child("installed.new").delete() }
        }
    }
    fun remove() = exclusive {
        for (file in listOf(marker, archive, partial, child("installed.new"))) {
            if (file.exists() && !file.delete()) throw IOException("The document pack could not be completely removed. Try again.")
        }
    }
}

/** Cancellation revokes the chosen provider descriptor as well as the coroutine's next-copy fence. */
/** An installed pack is never re-read; a bundle installs once through the same verified pipeline as a manual import. */
internal suspend fun prepareStore(store: DocumentToolPackStore, bundled: (() -> InputStream)?,
    progress: (Long, Long) -> Unit = { _, _ -> }): Boolean {
    if (store.installed()) return true
    if (bundled == null) return false
    runCatching { store.install(bundled, progress) }
    return store.installed()
}

internal class DocumentToolPackImport {
    val signal = CancellationSignal()
    private val stream = AtomicReference<InputStream?>()
    private val canceled = AtomicBoolean(false)
    fun attach(input: InputStream): InputStream {
        check(stream.compareAndSet(null, input))
        if (canceled.get()) { input.close(); throw java.util.concurrent.CancellationException() }
        return input
    }
    fun cancel() { canceled.set(true); signal.cancel(); runCatching { stream.getAndSet(null)?.close() } }
    fun finished() { stream.set(null) }
}

internal object DocumentToolPack {
    const val INSTALL_MESSAGE = "Install the optional Document tool pack in Developer settings to use local PDF and file conversion tools. Your files have not changed or been uploaded."
    const val BUNDLED_ASSET = "document-tools-pack.zip"
    private var cached: DocumentToolPackSpec? = null
    @Volatile private var bundledCached: Boolean? = null
    @Synchronized private fun spec(context: Context): DocumentToolPackSpec = cached ?: context.assets.open("document-tools-pack.json").use {
        val bytes = it.readBytes()
        require(bytes.size <= 1024 * 1024)
        DocumentToolPackSpec.parse(JSONObject(String(bytes, Charsets.UTF_8)))
    }.also { cached = it }
    private fun store(context: Context) = DocumentToolPackStore(File(context.noBackupFilesDir, "document-tools"), spec(context),
        busy = { AssistantPdfJobs.hasActiveJob() || GeckoDocumentRuntime.ownership.occupied })
    fun installed(context: Context): Boolean = CoreTestFeatures.documents && runCatching { store(context).installed() }.getOrDefault(false)
    /** Builds that carry the pack as an APK asset never need the manual import; presence is cached per process. */
    fun bundled(context: Context): Boolean = bundledCached ?: run {
        val present = runCatching { context.assets.open(BUNDLED_ASSET).use { } }.isSuccess
        // A packaged asset cannot appear or disappear within a process lifetime; cache only a positive.
        if (present) bundledCached = true
        present
    }
    /** Ready to answer document requests: either installed already, or bundled so the first request sets the pack up. */
    fun usable(context: Context): Boolean = installed(context) || bundled(context)
    fun storedBytes(context: Context): Long = store(context).storedBytes()
    fun expectedBytes(context: Context): Long = spec(context).bytes
    /** Installed packs win; a bundled pack sets itself up once; anything else still needs the manual import. */
    suspend fun prepare(context: Context, progress: (Long, Long) -> Unit = { _, _ -> }): Boolean {
        if (!CoreTestFeatures.documents) return false
        val openBundle: (() -> InputStream)? = if (bundled(context)) ({ context.assets.open(BUNDLED_ASSET) }) else null
        return prepareStore(store(context), openBundle, progress)
    }
    fun lease(context: Context): Closeable {
        check(CoreTestFeatures.documents) { "Document tools are disabled in this core test build." }
        return store(context).lease()
    }
    fun open(context: Context, path: String): InputStream =
        if (!path.startsWith(OfflinePdfAssets.ROOT) || path in DocumentToolPackSpec.THIN)
            context.assets.open(path, android.content.res.AssetManager.ACCESS_STREAMING)
        else store(context).open(path)
    suspend fun install(context: Context, uri: Uri, control: DocumentToolPackImport, progress: (Long, Long) -> Unit) {
        check(CoreTestFeatures.documents) { "Document tools are disabled in this core test build." }
        require(uri.scheme == "content") { "Choose the local document pack with the system file picker." }
        try { store(context).install({
            val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r", control.signal)
                ?: throw IOException("The selected ZIP could not be opened.")
            try { control.attach(descriptor.createInputStream()) }
            catch (failure: Throwable) { descriptor.close(); throw failure }
        }, progress) } finally { control.finished() }
    }
    suspend fun remove(context: Context) = withContext(Dispatchers.IO) { store(context).remove() }
}
