package com.plasticbuild.ripple

/** Exact five-point sharpen for a caller-owned, unpublished getPixels buffer.
 *
 * Mutates and returns the same array. The caller must own it exclusively and
 * discard it if cancellation/failure throws; never pass a shared snapshot or
 * publish it before this function returns. No Bitmap or native storage is used.
 */
internal object SharpenImageKernel {
    private const val MAX_SIDE = 4096
    private const val MAX_PIXELS = 4_194_304
    internal const val CHECK_ROWS = 16

    fun applyOwned(pixels: IntArray, width: Int, height: Int, checkActive: () -> Unit): IntArray {
        require(width in 1..MAX_SIDE && height in 1..MAX_SIDE &&
            width.toLong() * height <= MAX_PIXELS && pixels.size.toLong() == width.toLong() * height)
        checkActive() // Before allocating scratch or mutating the private buffer.
        val previousRow = IntArray(width)
        for (y in 0 until height) {
            if (y > 0 && y % CHECK_ROWS == 0) checkActive()
            val row = y * width
            var left = pixels[row]
            for (x in 0 until width) {
                val index = row + x
                val center = pixels[index]
                val up = if (y == 0) center else previousRow[x]
                val down = if (y + 1 == height) center else pixels[index + width]
                val right = if (x + 1 == width) center else pixels[index + 1]
                val r = (5 * ((center ushr 16) and 255) - ((left ushr 16) and 255) -
                    ((right ushr 16) and 255) - ((up ushr 16) and 255) - ((down ushr 16) and 255)).coerceIn(0, 255)
                val g = (5 * ((center ushr 8) and 255) - ((left ushr 8) and 255) -
                    ((right ushr 8) and 255) - ((up ushr 8) and 255) - ((down ushr 8) and 255)).coerceIn(0, 255)
                val b = (5 * (center and 255) - (left and 255) - (right and 255) -
                    (up and 255) - (down and 255)).coerceIn(0, 255)
                // Save original neighbors before overwriting this one. Hidden
                // RGB at alpha zero intentionally keeps the old convolution's semantics.
                previousRow[x] = center
                pixels[index] = (center and 0xff000000.toInt()) or (r shl 16) or (g shl 8) or b
                left = center
            }
        }
        checkActive() // Even cancellation during the final band cannot publish a result.
        return pixels
    }
}
