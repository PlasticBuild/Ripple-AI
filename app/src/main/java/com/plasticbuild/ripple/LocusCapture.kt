package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.os.SharedMemory
import android.system.OsConstants
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/** A sealed private RGB capture. No cache file, public URI, or provider upload is created. */
internal class LocusCapture private constructor(
    val memory: SharedMemory, val generation: Long, val width: Int, val height: Int,
    val sha256: String,
) : Closeable {
    override fun close() = memory.close()
    companion object {
        private val generations = AtomicLong()
        suspend fun from(bitmap: Bitmap): LocusCapture {
            check(!bitmap.isRecycled)
            val width = bitmap.width; val height = bitmap.height
            val bytes = width.toLong() * height * 3L
            LocusProtocol.validateInput(width, height, bytes, "capture")
            val memory = SharedMemory.create("ripple-locus-rgb", bytes.toInt())
            try {
                val map = memory.mapReadWrite()
                val digest = MessageDigest.getInstance("SHA-256")
                try {
                    val row = IntArray(width); val rgb = ByteArray(width * 3)
                    for (y in 0 until height) {
                        currentCoroutineContext().ensureActive()
                        bitmap.getPixels(row, 0, width, 0, y, width, 1)
                        for (x in row.indices) {
                            val argb = row[x]; val i = x * 3
                            rgb[i] = (argb ushr 16).toByte(); rgb[i + 1] = (argb ushr 8).toByte(); rgb[i + 2] = argb.toByte()
                        }
                        map.put(rgb); digest.update(rgb)
                    }
                } finally { SharedMemory.unmap(map) }
                check(memory.setProtect(OsConstants.PROT_READ)) { "Could not seal this capture." }
                return LocusCapture(memory, generations.incrementAndGet(), width, height,
                    digest.digest().joinToString("") { "%02x".format(it) })
            } catch (failure: Throwable) { memory.close(); throw failure }
        }
    }
}
