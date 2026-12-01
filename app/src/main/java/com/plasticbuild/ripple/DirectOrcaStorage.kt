package com.plasticbuild.ripple

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/** Outside-candidate implementation. Invoke preparation on IO, never the main thread. */
internal class DirectOrcaStorage(
    context: Context,
    private val installedOriginal: () -> DirectOrcaPreparation.Original?,
) : DirectOrcaPreparation.Storage {
    private val trustedRoot = context.applicationContext.noBackupFilesDir.absoluteFile
    private val root = trustedRoot.canonicalFile
    private val expectedSource = File(root, "local-vision/$DIRECTORY/$MODEL")
    private val leaf = File(root, "direct-orca-prepared/${DirectOrcaPreparation.PROFILE}/${DirectOrcaPreparation.ORIGINAL.sha256}/v1-${DirectOrcaProtocol.PINS.derived.sha256}")
    private val target = File(leaf, "model.gguf")
    private val receipt = File(leaf, "receipt.json")
    private val retained = mutableListOf<Any>()
    @Volatile private var poisoned = false

    private inner open class Owned(val file: File, val raw: FileDescriptor,
                                   val descriptor: ParcelFileDescriptor) : DirectOrcaPreparation.Handle {
        val issuer = this@DirectOrcaStorage
        private var attempted = false
        private var failure: Exception? = null
        override val fd: Int get() = synchronized(this) { check(!attempted); descriptor.fd }
        override fun close() = synchronized(this) {
            if (attempted) { failure?.let { throw it }; return@synchronized }
            attempted = true
            var first: Exception? = null
            try { descriptor.close() } catch (e: Exception) { first = e }
            try { Os.close(raw) } catch (e: Exception) { if (first == null) first = e else first.addSuppressed(e) }
            failure = first
            if (first != null) {
                poisoned = true
                synchronized(retained) { retained.add(this) }
                throw first
            }
        }
    }
    private inner class Source(file: File, raw: FileDescriptor, descriptor: ParcelFileDescriptor) : Owned(file, raw, descriptor)
    private inner class Temp(file: File, raw: FileDescriptor, descriptor: ParcelFileDescriptor) : Owned(file, raw, descriptor), DirectOrcaPreparation.Pending {
        var finalPublished = false
        var receiptPublished = false
        var receiptIdentity: StructStat? = null
        var committed = false
        var receiptTemp: File? = null
    }

    private fun healthy() { if (poisoned) throw IOException("Preparation descriptor cleanup requires restart") }
    private fun pins(pins: DirectOrcaPreparation.Pins) { healthy(); require(pins == DirectOrcaProtocol.PINS) }
    private fun original(original: DirectOrcaPreparation.Original, current: () -> Unit) {
        current(); healthy()
        require(original == installedOriginal() && original.installationRevision == REVISION_KEY &&
            DirectHexagonPolicy.managedFile(trustedRoot, "local-vision/$DIRECTORY/$MODEL", original.path) == expectedSource) { "Managed Orca installation changed" }
        checkedPath(expectedSource, false)
    }
    private fun checkedPath(file: File, createDirectories: Boolean) {
        require(file.absolutePath == file.canonicalPath && file.path.startsWith(root.path + File.separator))
        require(OsConstants.S_ISDIR(Os.lstat(root.path).st_mode))
        val relative = file.relativeTo(root).invariantSeparatorsPath.split('/')
        var parent = root
        for ((i, part) in relative.withIndex()) {
            require(part.isNotEmpty() && part != "." && part != "..")
            parent = File(parent, part)
            if (i == relative.lastIndex) break
            if (!parent.exists()) {
                if (!createDirectories) throw IOException("Preparation parent is absent")
                if (!parent.mkdir()) throw IOException("Cannot create private preparation directory")
            }
            require(OsConstants.S_ISDIR(Os.lstat(parent.path).st_mode)) { "Preparation parent is not an ordinary directory" }
        }
        if (file.exists() || java.nio.file.Files.isSymbolicLink(file.toPath())) {
            val stat = Os.lstat(file.path)
            require(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L) { "Preparation path is not an ordinary file" }
        }
    }
    private fun same(a: StructStat, b: StructStat): Boolean =
        a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_size == b.st_size && a.st_mtime == b.st_mtime
    private fun fileMatches(owner: Owned, path: File = owner.file): StructStat {
        healthy(); checkedPath(path, false)
        val held = Os.fstat(owner.raw)
        require(OsConstants.S_ISREG(held.st_mode) && held.st_nlink == 1L && same(held, Os.lstat(path.path)))
        require(same(held, Os.fstat(owner.descriptor.fileDescriptor)))
        return held
    }
    private fun open(file: File, writable: Boolean, create: Boolean): Owned {
        healthy(); checkedPath(file, create)
        val flags = (if (writable) OsConstants.O_RDWR else OsConstants.O_RDONLY) or OsConstants.O_NOFOLLOW or
            OsConstants.O_CLOEXEC or (if (create) OsConstants.O_CREAT or OsConstants.O_EXCL else 0)
        val raw = Os.open(file.path, flags, 384) // 0600; no following a final symlink.
        var transferred = false
        try {
            val descriptor = ParcelFileDescriptor.dup(raw)
            val owner = if (writable) Temp(file, raw, descriptor) else Source(file, raw, descriptor)
            transferred = true
            try { fileMatches(owner); return owner }
            catch (e: Exception) { try { owner.close() } catch (close: Exception) { e.addSuppressed(close) }; throw e }
        } catch (e: Exception) {
            // If a descriptor already reached Owned, it was closed there. A dup
            // failure still owns raw; no unjournaled acquisition is permitted.
            if (!transferred) try { Os.close(raw) } catch (close: Exception) {
                poisoned = true; synchronized(retained) { retained.add(raw) }; e.addSuppressed(close)
            }
            throw e
        }
    }
    private fun hash(owner: Owned, expected: DirectOrcaPreparation.Identity, current: () -> Unit, path: File = owner.file) {
        current(); val before = fileMatches(owner, path); require(before.st_size == expected.bytes)
        val actual = hashDescriptor(owner.raw, expected.bytes, current)
        require(actual == expected.sha256 && same(before, fileMatches(owner, path))) { "Preparation file identity mismatch" }
        current()
    }
    private fun source(handle: DirectOrcaPreparation.Handle): Source =
        (handle as? DirectOrcaStorage.Source ?: throw IOException("Foreign preparation source")).also {
            require(it.issuer === this && it.file == expectedSource); fileMatches(it)
        }
    private fun temp(handle: DirectOrcaPreparation.Pending): Temp =
        (handle as? DirectOrcaStorage.Temp ?: throw IOException("Foreign preparation target")).also {
            require(it.issuer === this && it.file.parentFile == leaf && it.file.name.matches(TEMP_PATTERN))
        }
    private fun failedAcquire(owner: Owned, failure: Exception, remove: Boolean): Nothing {
        try { owner.close() } catch (close: Exception) { failure.addSuppressed(close) }
        if (remove && !poisoned) try { Os.remove(owner.file.path) } catch (removeFailure: Exception) { failure.addSuppressed(removeFailure) }
        throw failure
    }

    override fun openVerifiedOriginal(original: DirectOrcaPreparation.Original, pins: DirectOrcaPreparation.Pins,
                                      current: () -> Unit): DirectOrcaPreparation.Handle {
        pins(pins); original(original, current)
        val owner = open(expectedSource, false, false)
        try { hash(owner, pins.original, current); original(original, current); return owner }
        catch (e: Exception) { failedAcquire(owner, e, false) }
    }
    override fun verifiedCache(original: DirectOrcaPreparation.Original, source: DirectOrcaPreparation.Handle,
                               pins: DirectOrcaPreparation.Pins, current: () -> Unit): DirectOrcaPreparation.Prepared? {
        pins(pins); original(original, current); val held = source(source)
        if (!leaf.exists()) return null
        checkedPath(target, false); checkedPath(receipt, false)
        if (!target.exists() && !receipt.exists()) return null
        require(target.exists() && receipt.exists()) { "Incomplete prepared cache; clear it before retrying" }
        require(receipt.length() in 1..MAX_RECEIPT.toLong())
        val receiptOwner = open(receipt, false, false)
        try {
            val before = fileMatches(receiptOwner)
            require(before.st_size in 1..MAX_RECEIPT.toLong())
            val bytes = ByteArray(before.st_size.toInt())
            var at = 0
            while (at < bytes.size) { current(); val n = Os.pread(receiptOwner.raw, bytes, at, bytes.size - at, at.toLong()); require(n > 0); at += n }
            require(Os.pread(receiptOwner.raw, ByteArray(1), 0, 1, bytes.size.toLong()) == 0)
            require(same(before, fileMatches(receiptOwner))); validateReceipt(bytes, pins)
        } finally { receiptOwner.close() }
        hash(held, pins.original, current)
        val cached = open(target, false, false)
        try { hash(cached, pins.derived, current) } finally { cached.close() }
        original(original, current)
        return DirectOrcaPreparation.Prepared(original, target.path, pins)
    }
    /** Worker-side resolver; caller must already hold original inference/delete ownership. */
    fun verifiedPrepared(original: DirectOrcaPreparation.Original, current: () -> Unit): DirectOrcaPreparation.Prepared? {
        val source = openVerifiedOriginal(original, DirectOrcaProtocol.PINS, current)
        try { return verifiedCache(original, source, DirectOrcaProtocol.PINS, current) }
        finally { source.close() }
    }
    override fun freshPending(pins: DirectOrcaPreparation.Pins, current: () -> Unit): DirectOrcaPreparation.Pending {
        pins(pins); current(); checkedPath(target, true); checkedPath(receipt, true)
        require(!target.exists() && !receipt.exists()) { "Prepared cache already has a final path" }
        require(StatFs(leaf.path).availableBytes >= Math.addExact(pins.derived.bytes, DISK_RESERVE)) { "Not enough private model preparation space" }
        val file = File(leaf, ".pending-${UUID.randomUUID().toString().replace("-", "")}.gguf")
        val owner = open(file, true, true)
        try { current(); return owner as Temp } catch (e: Exception) { failedAcquire(owner, e, true) }
    }
    override fun verifyAndPublish(original: DirectOrcaPreparation.Original, source: DirectOrcaPreparation.Handle,
                                  pending: DirectOrcaPreparation.Pending, pins: DirectOrcaPreparation.Pins,
                                  current: () -> Unit): DirectOrcaPreparation.Prepared {
        pins(pins); original(original, current); val held = source(source); val output = temp(pending)
        require(!output.finalPublished && !output.committed)
        Os.fsync(output.raw)
        hash(held, pins.original, current); hash(output, pins.derived, current); original(original, current)
        checkedPath(target, false); checkedPath(receipt, false); require(!target.exists() && !receipt.exists())
        // Preparation and deletion exclusively own this private leaf through the
        // adapter mutex. Refuse existing final paths and publish by same-directory
        // rename: Android can deny hard links even inside an app's private store.
        // The target remains ineligible until its verified receipt is published.
        publishOwned(output.file, target, current); output.finalPublished = true
        require(same(Os.fstat(output.raw), Os.lstat(target.path)))
        fsyncDirectory()
        val tempReceipt = File(leaf, ".receipt-${UUID.randomUUID().toString().replace("-", "")}.json")
        output.receiptTemp = tempReceipt
        writeReceipt(tempReceipt, receiptBytes(pins), current)
        output.receiptIdentity = Os.lstat(tempReceipt.path)
        current(); original(original, current)
        require(same(Os.fstat(output.raw), Os.lstat(target.path)))
        publishOwned(tempReceipt, receipt, current); output.receiptPublished = true
        require(same(checkNotNull(output.receiptIdentity), Os.lstat(receipt.path)))
        output.receiptTemp = null
        fsyncDirectory(); output.committed = true
        return DirectOrcaPreparation.Prepared(original, target.path, pins)
    }
    /** Caller holds the adapter's exclusive preparation/delete ownership. */
    private fun publishOwned(from: File, to: File, current: () -> Unit) {
        current(); healthy()
        require(from.parentFile == leaf && to.parentFile == leaf && from != to)
        checkedPath(from, false); checkedPath(to, false)
        require(from.isFile && !to.exists()) { "Prepared publication path changed" }
        // No operation after rename may throw before the caller records publication.
        Os.rename(from.path, to.path)
    }
    private fun writeReceipt(file: File, bytes: ByteArray, current: () -> Unit) {
        val owner = open(file, true, true)
        try {
            var offset = 0
            while (offset < bytes.size) { current(); val n = Os.pwrite(owner.raw, bytes, offset, bytes.size - offset, offset.toLong()); require(n > 0); offset += n }
            Os.fsync(owner.raw); fileMatches(owner)
        } finally { owner.close() }
    }
    private fun fsyncDirectory() {
        // Public Android Os has no O_DIRECTORY constant. No-follow open is followed by
        // a held-descriptor directory/type+identity check before the directory sync.
        val raw = Os.open(leaf.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
        try {
            val held = Os.fstat(raw)
            require(OsConstants.S_ISDIR(held.st_mode) && same(held, Os.lstat(leaf.path)))
            Os.fsync(raw)
        } finally {
            try { Os.close(raw) } catch (e: Exception) { poisoned = true; synchronized(retained) { retained.add(raw) }; throw e }
        }
    }
    override fun discardUnpublished(pending: DirectOrcaPreparation.Pending) {
        healthy(); val output = temp(pending)
        if (output.committed) return
        if (output.receiptPublished && receipt.exists()) {
            require(same(checkNotNull(output.receiptIdentity), Os.lstat(receipt.path))); Os.remove(receipt.path)
        }
        if (output.finalPublished && target.exists()) {
            require(same(Os.fstat(output.raw), Os.lstat(target.path))); Os.remove(target.path)
        }
        if (output.file.exists()) { require(same(Os.fstat(output.raw), Os.lstat(output.file.path))); Os.remove(output.file.path) }
        output.receiptTemp?.let { checkedPath(it, false); if (it.exists()) Os.remove(it.path) }
        fsyncDirectory()
    }
    override fun deleteOnlyOrcaDerivedCache() {
        healthy(); if (!leaf.exists()) return
        checkedPath(target, false)
        val files = leaf.listFiles() ?: throw IOException("Cannot enumerate prepared cache")
        require(files.all { it.name == "model.gguf" || it.name == "receipt.json" || it.name.matches(TEMP_PATTERN) || it.name.matches(RECEIPT_TEMP_PATTERN) })
        files.forEach { checkedPath(it, false) }
        files.forEach { Os.remove(it.path) }
        fsyncDirectory()
    }

    companion object {
        private const val DIRECTORY = "text_orcamini3_7b_q5-f3c55c908ac84e3627cb41aa4a448d7a9cb16021"
        private const val MODEL = "orca_mini_v3_7b.Q5_0.gguf"
        private const val REVISION_KEY = "text_orcamini3_7b_q5:f3c55c908ac84e3627cb41aa4a448d7a9cb16021"
        private const val DISK_RESERVE = 2L * 1024 * 1024 * 1024
        private const val MAX_RECEIPT = 8192
        private val TEMP_PATTERN = Regex("\\.pending-[a-f0-9]{32}\\.gguf")
        private val RECEIPT_TEMP_PATTERN = Regex("\\.receipt-[a-f0-9]{32}\\.json")
        internal fun receiptBytes(pins: DirectOrcaPreparation.Pins): ByteArray = JSONObject().apply {
            put("schema", 1); put("profile", DirectOrcaPreparation.PROFILE); put("catalogRevision", REVISION_KEY)
            put("conversionVersion", pins.version); put("sourceBytes", pins.original.bytes); put("sourceSha256", pins.original.sha256)
            put("targetBytes", pins.derived.bytes); put("targetSha256", pins.derived.sha256)
        }.toString().toByteArray(Charsets.UTF_8)
        internal fun validateReceipt(bytes: ByteArray, pins: DirectOrcaPreparation.Pins) {
            require(bytes.size in 1..MAX_RECEIPT)
            // We write one exact private format. Exact bytes also reject duplicate
            // keys, JSON coercions/trailing values and non-UTF8 representations.
            require(bytes.contentEquals(receiptBytes(pins))) { "Prepared receipt changed" }
        }
        internal fun hashDescriptor(fd: FileDescriptor, size: Long, current: () -> Unit): String {
            require(size > 0); val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(1024 * 1024)
            var offset = 0L
            while (offset < size) {
                current(); val n = Os.pread(fd, buffer, 0, minOf(buffer.size.toLong(), size - offset).toInt(), offset)
                require(n > 0); digest.update(buffer, 0, n); offset += n
            }
            require(Os.pread(fd, ByteArray(1), 0, 1, size) == 0); current()
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}
