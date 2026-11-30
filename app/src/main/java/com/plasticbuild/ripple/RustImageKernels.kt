package com.plasticbuild.ripple

import android.graphics.Bitmap
import androidx.annotation.Keep
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Per-call seam for cancellation/fallback tests. No global override or owner. */
internal interface ImageKernelBoundary {
    val available: Boolean
    fun medianRows(input: IntArray, width: Int, height: Int, start: Int, rows: Int, output: IntArray): Boolean
    fun whiteRgb(input: IntArray, count: Int, output: ByteArray, offset: Int): Boolean
}

@Keep
internal object RustImageNative : ImageKernelBoundary {
    override val available: Boolean get() = RustCoreNative.available
    external override fun medianRows(input: IntArray, width: Int, height: Int, start: Int, rows: Int, output: IntArray): Boolean
    external override fun whiteRgb(input: IntArray, count: Int, output: ByteArray, offset: Int): Boolean
}

internal object RustImageKernels {
    const val MEDIAN_ROWS = 16
    const val RGB_ROWS = 32
    private const val MAX_SIDE = 4096
    private const val MAX_PIXELS = 4_194_304

    suspend fun median(input: IntArray, width: Int, height: Int,
        fallback: suspend () -> IntArray, native: ImageKernelBoundary = RustImageNative): IntArray {
        require(width in 1..MAX_SIDE && height in 1..MAX_SIDE &&
            width.toLong() * height <= MAX_PIXELS && input.size.toLong() == width.toLong() * height)
        currentCoroutineContext().ensureActive()
        if (!native.available) return fallback()
        val output = IntArray(input.size)
        try {
            for (y in 0 until height step MEDIAN_ROWS) {
                currentCoroutineContext().ensureActive()
                check(native.medianRows(input, width, height, y, minOf(MEDIAN_ROWS, height - y), output)) {
                    "Image kernel rejected its bounded input."
                }
            }
        } catch (_: LinkageError) { return fallback() } // Older/missing JNI: original Kotlin algorithm.
        currentCoroutineContext().ensureActive()
        return output // A canceled or failed partial result never leaves this function.
    }

    suspend fun whiteRgb(bitmap: Bitmap, native: ImageKernelBoundary = RustImageNative): ByteArray {
        require(bitmap.width in 1..MAX_SIDE && bitmap.height in 1..MAX_SIDE &&
            bitmap.width.toLong() * bitmap.height <= MAX_PIXELS)
        val rgb = ByteArray(bitmap.width * bitmap.height * 3)
        val rows = IntArray(bitmap.width * minOf(RGB_ROWS, bitmap.height))
        for (y in 0 until bitmap.height step RGB_ROWS) {
            currentCoroutineContext().ensureActive()
            val count = minOf(RGB_ROWS, bitmap.height - y)
            // getPixels supplies unpremultiplied ARGB integers; raw bitmap locking
            // would change transparent-image semantics and is deliberately avoided.
            bitmap.getPixels(rows, 0, bitmap.width, 0, y, bitmap.width, count)
            packWhiteRgb(rows, bitmap.width * count, rgb, y * bitmap.width * 3, native)
        }
        currentCoroutineContext().ensureActive()
        return rgb
    }

    internal fun packWhiteRgb(input: IntArray, count: Int, output: ByteArray, offset: Int,
        native: ImageKernelBoundary = RustImageNative) {
        require(input.size in 1..MAX_SIDE * RGB_ROWS && count in 1..input.size && output.size <= MAX_PIXELS * 3 && offset >= 0 &&
            offset.toLong() + count.toLong() * 3 <= output.size)
        if (native.available) try {
            check(native.whiteRgb(input, count, output, offset)) { "Image kernel rejected its bounded input." }
            return
        } catch (_: LinkageError) { /* Retain the exact original Kotlin packing when JNI is absent. */ }
        var next = offset
        for (i in 0 until count) {
            val pixel = input[i]; val alpha = pixel ushr 24
            output[next++] = ((((pixel ushr 16) and 255) * alpha + 255 * (255 - alpha)) / 255).toByte()
            output[next++] = ((((pixel ushr 8) and 255) * alpha + 255 * (255 - alpha)) / 255).toByte()
            output[next++] = (((pixel and 255) * alpha + 255 * (255 - alpha)) / 255).toByte()
        }
    }
}
