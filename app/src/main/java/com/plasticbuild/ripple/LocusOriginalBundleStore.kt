package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.FileLock
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** One install attempt owns one child job and connection. An old cancel cannot cancel a new attempt. */
internal class LocusInstallOwner(val requestId: Long) {
    init { require(requestId > 0L) }
    private val gate = Any()
    private var used = false
    private var cancelled = false
    private var committed = false
    private var job: Job? = null
    private var connection: HttpURLConnection? = null
    internal fun claim(child: Job) = synchronized(gate) {
        check(!used) { "Use a new owner for each install attempt." }
        used = true
        checkActive()
        job = child
    }
    internal fun checkActive() = synchronized(gate) {
        if (cancelled) throw CancellationException("LOCUS installation cancelled.")
    }
    internal fun connection(next: HttpURLConnection?) = synchronized(gate) {
        if (cancelled && next != null) { next.disconnect(); checkActive() }
        connection = next
    }
    internal fun finish() = synchronized(gate) { connection = null; job = null }
    /** Explicit cancellation and the rename have one ordering point; a published pack is never rolled back. */
    internal fun commit(publish: () -> Unit) = synchronized(gate) {
        checkActive()
        publish()
        committed = true
    }
    fun cancel() = synchronized(gate) {
        if (committed) return@synchronized
        cancelled = true
        job?.cancel(CancellationException("LOCUS installation cancelled."))
        connection?.disconnect()
        connection = null
    }
}

/**
 * Immutable versioned originals for the LOCUS overlay backend. The lock is OUTSIDE the installed
 * directory so rename/delete can never replace a lock inode held by another process.
 * No model bytes enter the APK. Caller supplies app-private noBackupFilesDir/locus-original.
 */
internal class LocusOriginalBundleStore(
    folder: File,
    private val plan: LocusOriginalModelPlan = LocusOriginalModelPlan.LOCUS_2B,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private val root = folder.canonicalFile
    private val committed get() = child(root, plan.identity)
    private val pending get() = child(root, ".pending-${plan.identity}")
    private val lockFile get() = child(root, ".${plan.identity}.lock")
    val totalBytes: Long get() = plan.totalBytes

    // readers == 0 means an exclusive writer. All lock-file opens are serialized by this registry.
    // Closing a second descriptor can release process-scoped locks on some supported platforms.
    private class HeldLock(val file: RandomAccessFile, val lock: FileLock, var readers: Int)
    companion object {
        private val locks = mutableMapOf<String, HeldLock>()
        private const val RESERVE = 64L * 1024L * 1024L
    }

    data class NativeDescriptor(val format: String, val manifestSha256: String, val directory: File)

    class Lease internal constructor(private val folder: File, private val plan: LocusOriginalModelPlan,
        private val release: Closeable) : Closeable {
        private val closed = AtomicBoolean(false)
        /** Never pass a fixture or a merged-file identity to the native overlay route. */
        fun nativeDescriptor(): NativeDescriptor {
            check(!closed.get() && plan.production) { "No production LOCUS bundle lease is active." }
            return NativeDescriptor("RippleLocusOriginalOverlay-v1", plan.identity, folder)
        }
        override fun close() { if (closed.compareAndSet(false, true)) release.close() }
    }

    private fun child(parent: File, name: String): File = File(parent, name).also {
        if (it.canonicalFile != it.absoluteFile) throw IOException("LOCUS storage contains a redirected path.")
    }
    private fun prepareRoot() {
        if (!root.isDirectory && !root.mkdirs()) throw IOException("Could not prepare LOCUS storage.")
    }
    private fun group(dir: File, name: String) = child(dir, name)
    private fun storage(dir: File, name: String) = LocalModelStorage(group(dir, name),
        plan.entries.filter { it.group == name }.map { it.storageFile() },
        "${plan.identity}:$name", RESERVE, openConnection)

    /** UI hint only. Loading always calls acquireLease and verifies all bytes under its read lock. */
    fun installed(): Boolean = try {
        inventory(committed, complete = true)
        markerMatches(committed) && plan.groups.all { storage(committed, it).installed() }
    } catch (_: IOException) { false }

    fun downloaded(): Long = try {
        if (installed()) totalBytes else {
            inventory(pending, complete = false)
            plan.groups.sumOf { storage(pending, it).downloaded() }
        }
    } catch (_: IOException) { 0L }

    /** Acquire on Dispatchers.IO, then keep until native session unload/join completes, not per call. */
    suspend fun acquireLease(): Lease {
        currentCoroutineContext().ensureActive()
        prepareRoot()
        val key = lockFile.path
        synchronized(locks) {
            val held = locks[key]
            if (held != null) {
                if (held.readers == 0) throw IOException("LOCUS installation is being changed.")
                held.readers++
            } else {
                val file = RandomAccessFile(lockFile, "rw")
                val lock = try { file.channel.tryLock(0, Long.MAX_VALUE, true) } catch (_: Exception) { null }
                if (lock == null) { file.close(); throw IOException("LOCUS installation is being changed.") }
                locks[key] = HeldLock(file, lock, 1)
            }
        }
        val closed = AtomicBoolean(false)
        val release = Closeable {
            if (closed.compareAndSet(false, true)) synchronized(locks) {
                val held = requireNotNull(locks[key])
                if (--held.readers == 0) {
                    locks.remove(key)
                    try { held.lock.release() } finally { held.file.close() }
                }
            }
        }
        try {
            verify(committed)
            currentCoroutineContext().ensureActive()
            return Lease(committed, plan, release)
        } catch (failure: Throwable) { release.close(); throw failure }
    }

    private suspend fun <T> exclusive(block: suspend () -> T): T {
        prepareRoot()
        val key = lockFile.path
        val held = synchronized(locks) {
            if (locks.containsKey(key)) throw IOException("LOCUS is in use. Unload it before changing its files.")
            val file = RandomAccessFile(lockFile, "rw")
            val lock = try { file.channel.tryLock() } catch (_: Exception) { null }
            if (lock == null) { file.close(); throw IOException("LOCUS is in use. Unload it before changing its files.") }
            HeldLock(file, lock, 0).also { locks[key] = it }
        }
        try { return block() } finally {
            synchronized(locks) {
                check(locks.remove(key) === held)
                try { held.lock.release() } finally { held.file.close() }
            }
        }
    }

    suspend fun install(owner: LocusInstallOwner,
        progress: (LocalModelPhase, Long, Long) -> Unit = { _, _, _ -> }) = withContext(Dispatchers.IO) {
        coroutineScope {
            owner.claim(currentCoroutineContext().job)
            try {
                exclusive {
                    owner.checkActive()
                    if (committed.exists()) {
                        // Never repair a mapped identity in place. Corruption requires explicit removal.
                        verify(committed)
                        return@exclusive
                    }
                    inventory(pending, complete = false)
                    if (!pending.isDirectory && !pending.mkdirs()) throw IOException("Could not stage LOCUS files.")
                    val remaining = totalBytes - plan.groups.sumOf { storage(pending, it).downloaded() }
                    if (pending.usableSpace < remaining + RESERVE) throw IOException("Free enough storage for LOCUS and 64 MiB extra.")
                    plan.groups.forEach { name ->
                        owner.checkActive()
                        // A resumed group's marker is only a size hint; force its existing files through SHA verification.
                        val oldMarker = child(group(pending, name), "installed.txt")
                        if (oldMarker.exists() && !oldMarker.delete()) throw IOException("Could not resume LOCUS verification.")
                        storage(pending, name).install(owner::connection) { phase, _ ->
                            owner.checkActive()
                            progress(phase, plan.groups.sumOf { storage(pending, it).downloaded() }, totalBytes)
                        }
                    }
                    owner.checkActive()
                    currentCoroutineContext().ensureActive()
                    val marker = child(pending, "manifest.json")
                    FileOutputStream(marker).use { output ->
                        output.write(plan.manifest.toByteArray(Charsets.UTF_8)); output.fd.sync()
                    }
                    progress(LocalModelPhase.VERIFYING, totalBytes, totalBytes)
                    verify(pending)
                    val execution = currentCoroutineContext()
                    owner.commit {
                        execution.ensureActive()
                        if (committed.exists() || !pending.renameTo(committed)) throw IOException("Could not commit the LOCUS installation.")
                    }
                    // Same filesystem, one directory rename; no runtime can acquire the lock mid-commit.
                }
            } finally { owner.finish() }
        }
    }

    private fun markerMatches(dir: File): Boolean {
        val marker = child(dir, "manifest.json")
        val expected = plan.manifest.toByteArray(Charsets.UTF_8)
        return marker.isFile && marker.length() == expected.size.toLong() && marker.readBytes().contentEquals(expected)
    }

    /** Full SHA includes all small configs/tokenizer metadata: no unbounded JSON parsing is needed here. */
    private suspend fun verify(dir: File) {
        inventory(dir, complete = true)
        if (!markerMatches(dir) || !plan.groups.all { storage(dir, it).installed() }) throw IOException("LOCUS is not fully installed.")
        val buffer = ByteArray(256 * 1024)
        for (entry in plan.entries) {
            currentCoroutineContext().ensureActive()
            val file = child(group(dir, entry.group), entry.name)
            if (!file.isFile || file.length() != entry.bytes) throw IOException("LOCUS file size does not match the pinned model.")
            val hash = MessageDigest.getInstance("SHA-256")
            var count = 0L
            file.inputStream().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    count += read
                    if (count > entry.bytes) throw IOException("LOCUS file changed during verification.")
                    hash.update(buffer, 0, read)
                }
            }
            if (count != entry.bytes || LocusOriginalModelPlan.hex(hash.digest()) != entry.sha256)
                throw IOException("LOCUS file integrity check failed. Remove it and download it again.")
        }
    }

    /** Only a fixed, bounded two-level layout is accepted. Unknown/symlinked entries are never deleted. */
    private fun inventory(dir: File, complete: Boolean) {
        if (!dir.exists()) { if (complete) throw IOException("LOCUS is not installed.") else return }
        if (!dir.isDirectory) throw IOException("Invalid LOCUS directory.")
        fun names(parent: File, maximum: Int): Set<String> {
            val result = mutableSetOf<String>()
            try {
                Files.newDirectoryStream(parent.toPath()).use { stream ->
                    for (path in stream) {
                        val name = path.fileName.toString()
                        child(parent, name)
                        result += name
                        if (result.size > maximum) throw IOException("Unexpected LOCUS bundle contents.")
                    }
                }
            } catch (failure: DirectoryIteratorException) {
                throw (failure.cause ?: IOException("Cannot inspect LOCUS storage.", failure))
            }
            return result
        }
        val rootNames = names(dir, plan.groups.size + 1)
        val allowedRoot = plan.groups.toSet() + "manifest.json"
        if (!allowedRoot.containsAll(rootNames) || (complete && rootNames != allowedRoot)) throw IOException("Unexpected LOCUS bundle contents.")
        if ("manifest.json" in rootNames && !child(dir, "manifest.json").isFile) throw IOException("Invalid LOCUS manifest.")
        for (name in plan.groups) {
            val folder = group(dir, name)
            if (!folder.exists()) { if (complete) throw IOException("Incomplete LOCUS bundle.") else continue }
            if (!folder.isDirectory) throw IOException("Invalid LOCUS file group.")
            val expected = plan.entries.filter { it.group == name }.map { it.name }.toSet() + "installed.txt"
            val allowed = if (complete) expected else expected + plan.entries.filter { it.group == name }.map { it.name + ".part" } +
                setOf("installed.txt.new", "installed.txt.bak")
            val actual = names(folder, allowed.size)
            if (!allowed.containsAll(actual) || (complete && actual != expected) || actual.any { !child(folder, it).isFile })
                throw IOException("Unexpected LOCUS group contents.")
        }
    }

    /** Refuses every active read lease, including the separate inference process. No recursive delete. */
    suspend fun remove() = withContext(Dispatchers.IO) {
        exclusive {
            inventory(committed, complete = false)
            inventory(pending, complete = false)
            for (dir in listOf(committed, pending)) {
                if (!dir.exists()) continue
                currentCoroutineContext().ensureActive()
                val marker = child(dir, "manifest.json")
                if (marker.exists() && !marker.delete()) throw IOException("Could not remove LOCUS manifest.")
                for (name in plan.groups) {
                    val folder = group(dir, name)
                    if (!folder.exists()) continue
                    storage(dir, name).delete()
                    if (!folder.delete()) throw IOException("Could not remove LOCUS file group.")
                }
                if (!dir.delete()) throw IOException("Could not remove LOCUS bundle directory.")
            }
        }
    }
}
