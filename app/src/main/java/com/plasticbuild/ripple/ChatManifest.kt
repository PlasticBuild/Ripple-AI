package com.plasticbuild.ripple

import android.util.AtomicFile
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Lossless on-disk compression; original message and attachment metadata stay intact. */
internal object ChatManifest {
    const val MAX_BYTES = 24L * 1024 * 1024
    fun exists(file: File) = file.isFile || File(file.path + ".bak").isFile
    fun selected(folder: File): File {
        val compressed = File(folder, "chat.json.gz")
        return if (exists(compressed)) compressed else File(folder, "chat.json")
    }
    fun open(file: File): InputStream {
        val raw = AtomicFile(file).openRead()
        return try { bounded(if (file.name.endsWith(".gz")) GZIPInputStream(raw) else raw) }
        catch (failure: Throwable) { raw.close(); throw failure }
    }
    fun bounded(input: InputStream, limit: Long = MAX_BYTES): InputStream = object : FilterInputStream(input) {
        private var read = 0L
        private fun count(amount: Int): Int {
            if (amount > 0) { read += amount; if (read > limit) throw IOException("This saved chat is too large to open.") }
            return amount
        }
        override fun read(): Int = super.read().also { if (it >= 0) count(1) }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = count(`in`.read(bytes, offset, length))
        override fun skip(n: Long): Long { // Do not permit skipping around the expansion limit.
            val bytes = ByteArray(8192); var total = 0L
            while (total < n) { val amount = read(bytes, 0, minOf(bytes.size.toLong(), n - total).toInt()); if (amount < 0) break; total += amount }
            return total
        }
    }
    private class Gzip(out: OutputStream) : GZIPOutputStream(out, 8192) {
        fun release() { def.end() }
    }
    fun encoded(file: File, out: OutputStream): OutputStream =
        if (file.name.endsWith(".gz")) Gzip(out) else out
    fun finish(out: OutputStream) { if (out is GZIPOutputStream) out.finish(); out.flush() }
    // AtomicFile owns the underlying descriptor and must fsync it before closing.
    fun dispose(out: OutputStream) { (out as? Gzip)?.release() }

    /** Caller holds the chat-store lock. A verified gzip copy is durable before legacy deletion. */
    fun compress(folder: File): Long {
        val legacy = File(folder, "chat.json")
        if (!exists(legacy)) return 0
        val target = File(folder, "chat.json.gz")
        // A prior conversion may have committed before process death during old-file cleanup.
        if (exists(target)) {
            if (!digest(target).contentEquals(digest(legacy))) return 0
            val bytes = legacy.length()
            if (target.length() >= bytes) { AtomicFile(target).delete(); return 0 }
            AtomicFile(legacy).delete()
            return bytes - target.length()
        }
        val before = legacy.length()
        val atomic = AtomicFile(target)
        val out = atomic.startWrite()
        var gzip: Gzip? = null
        try {
            val stream = Gzip(out)
            gzip = stream
            open(legacy).use { it.copyTo(stream, 8192) }
            stream.finish(); stream.flush()
            atomic.finishWrite(out)
            if (!digest(target).contentEquals(digest(legacy))) throw IOException("Compressed chat verification failed.")
            if (target.length() >= before) { atomic.delete(); return 0 }
            AtomicFile(legacy).delete()
            return (before - target.length()).coerceAtLeast(0)
        } catch (failure: Throwable) {
            atomic.failWrite(out)
            atomic.delete()
            throw failure
        } finally { gzip?.let(::dispose) }
    }
    private fun digest(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        open(file).use { input -> val buffer = ByteArray(8192); while (true) {
            val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count)
        } }
        return digest.digest()
    }
}
