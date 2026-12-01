package com.plasticbuild.ripple

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.Base64

/** Bounded transient buffers only: no cache, file creation, payload transformation, or ownership transfer. */
internal object ChatStorageStreams {
    const val BUFFER_BYTES = 16 * 1024
    private const val CHARACTERS = 8 * 1024
    private val PDF_PREFIX = "%PDF-".toByteArray(Charsets.US_ASCII)

    /** Same legacy ASCII filename digest, including encoder replacement/surrogate semantics. */
    fun encodedImageDigest(value: String, checkCurrent: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256")
        OutputStreamWriter(DigestSink(digest), Charsets.US_ASCII).use { writer ->
            var offset = 0
            while (offset < value.length) {
                checkCurrent()
                val count = minOf(CHARACTERS, value.length - offset)
                writer.write(value, offset, count)
                offset += count
            }
            checkCurrent()
        }
        return hex(digest.digest())
    }

    /** Hash exactly the canonical NO_WRAP, padded base64 name without materializing its String. */
    fun savedImageDigest(input: InputStream, expectedBytes: Int, checkCurrent: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Base64.getEncoder().wrap(DigestSink(digest)).use { encoded ->
            copyExact(input, encoded, expectedBytes, checkCurrent = checkCurrent)
        }
        return hex(digest.digest())
    }

    /** Used for verification, not hydration; PDF validation keeps the original signature check. */
    fun rawDigest(input: InputStream, expectedBytes: Int, pdf: Boolean = false,
        checkCurrent: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256")
        copyExact(input, DigestSink(digest), expectedBytes, if (pdf) PDF_PREFIX else null, checkCurrent)
        return hex(digest.digest())
    }

    /** One final-sized read buffer replaces growable-stream plus toByteArray copies. Caller owns input. */
    fun readExact(input: InputStream, expectedBytes: Int, checkCurrent: () -> Unit = {}): ByteArray {
        require(expectedBytes >= 0)
        checkCurrent()
        val result = ByteArray(expectedBytes)
        var offset = 0
        while (offset < result.size) {
            checkCurrent()
            val count = input.read(result, offset, minOf(BUFFER_BYTES, result.size - offset))
            if (count < 0) throw IOException("A saved attachment changed or is incomplete.")
            if (count == 0) {
                val next = input.read()
                if (next < 0) throw IOException("A saved attachment changed or is incomplete.")
                result[offset++] = next.toByte()
            } else offset += count
        }
        checkCurrent()
        if (input.read() != -1) throw IOException("A saved attachment changed or is incomplete.")
        checkCurrent()
        return result
    }

    /** Container factories keep the final array private even if a borrowed stream retains read buffers. */
    internal fun readPrivateExact(input: InputStream, expectedBytes: Int, checkCurrent: () -> Unit = {}): ByteArray {
        require(expectedBytes >= 0)
        checkCurrent()
        val result = ByteArray(expectedBytes)
        val scratch = ByteArray(minOf(BUFFER_BYTES, expectedBytes))
        try {
            var offset = 0
            while (offset < result.size) {
                checkCurrent()
                val count = input.read(scratch, 0, minOf(scratch.size, result.size - offset))
                if (count < 0) throw IOException("A saved attachment changed or is incomplete.")
                if (count == 0) {
                    val next = input.read()
                    if (next < 0) throw IOException("A saved attachment changed or is incomplete.")
                    result[offset++] = next.toByte()
                } else {
                    scratch.copyInto(result, offset, 0, count)
                    offset += count
                }
            }
            checkCurrent()
            if (input.read() != -1) throw IOException("A saved attachment changed or is incomplete.")
            checkCurrent()
            return result
        } finally { scratch.fill(0) }
    }

    private fun copyExact(input: InputStream, output: OutputStream, expectedBytes: Int,
        prefix: ByteArray? = null, checkCurrent: () -> Unit) {
        require(expectedBytes >= 0)
        if (prefix != null && expectedBytes < prefix.size) throw IOException("A saved PDF could not be verified.")
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0
        while (true) {
            checkCurrent()
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), expectedBytes.toLong() - total + 1L).toInt())
            if (count < 0) break
            val size = if (count == 0) {
                val next = input.read()
                if (next < 0) break
                buffer[0] = next.toByte(); 1
            } else count
            if (size > expectedBytes - total) throw IOException("A saved attachment changed or is incomplete.")
            if (prefix != null) for (i in 0 until minOf(size, (prefix.size - total).coerceAtLeast(0))) {
                if (buffer[i] != prefix[total + i]) throw IOException("A saved PDF could not be verified.")
            }
            output.write(buffer, 0, size)
            total += size
        }
        checkCurrent()
        if (total != expectedBytes) throw IOException("A saved attachment changed or is incomplete.")
    }

    private class DigestSink(private val digest: MessageDigest) : OutputStream() {
        override fun write(value: Int) { digest.update(value.toByte()) }
        override fun write(bytes: ByteArray, offset: Int, count: Int) { digest.update(bytes, offset, count) }
    }
    private fun hex(bytes: ByteArray): String = buildString(64) {
        val digits = "0123456789abcdef"
        for (byte in bytes) { append(digits[(byte.toInt() ushr 4) and 15]); append(digits[byte.toInt() and 15]) }
    }
}
