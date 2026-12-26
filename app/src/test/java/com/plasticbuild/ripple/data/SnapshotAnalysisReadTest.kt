package com.plasticbuild.ripple.data

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class SnapshotAnalysisReadTest {
    @Test fun tinyReadsUseASmallBufferAndKeepEveryByte() {
        val bytes = "small sidecar".toByteArray()
        val stream = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                assertTrue(buffer.size <= 8192)
                return super.read(buffer, offset, minOf(1, count))
            }
        }
        assertArrayEquals(bytes, SnapshotAnalysisCache.read(stream))
        assertArrayEquals(byteArrayOf(), SnapshotAnalysisCache.read(byteArrayOf().inputStream()))
    }

    @Test fun exactLimitIsAcceptedAcrossBufferGrowth() {
        val bytes = ByteArray(512 * 1024) { (it * 31).toByte() }
        assertArrayEquals(bytes, SnapshotAnalysisCache.read(bytes.inputStream()))
    }

    @Test(expected = IOException::class)
    fun evenOneExtraZeroByteIsRejected() {
        SnapshotAnalysisCache.read(ByteArray(512 * 1024 + 1).inputStream())
    }

    private fun stalled() = object : InputStream() {
        var attempts = 0
        override fun read(): Int = error("Unexpected single-byte read")
        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            assertEquals(1, ++attempts)
            return 0
        }
    }

    @Test(expected = IOException::class)
    fun stalledStreamFailsWithoutRetryingForever() {
        SnapshotAnalysisCache.read(stalled())
    }

    @Test(expected = IOException::class)
    fun stalledCopyFailsInsteadOfBlockingGalleryAccess() {
        copySnapshotBytes(stalled(), null)
    }
}
