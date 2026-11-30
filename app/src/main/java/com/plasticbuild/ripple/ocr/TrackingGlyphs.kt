package com.plasticbuild.ripple.ocr

import android.graphics.Bitmap
import android.graphics.Rect

/** Compare a doubtful character with repeated digits printed in the same row and font. */
internal object TrackingGlyphs {
    private const val WIDTH = 16
    private const val HEIGHT = 24

    private fun luminance(pixel: Int) =
        (77 * ((pixel ushr 16) and 255) + 150 * ((pixel ushr 8) and 255) + 29 * (pixel and 255)) ushr 8

    /** Segment the deskewed row, using OCR boxes to bound and verify the glyph positions. */
    fun separateRow(image: Bitmap, boxes: List<Rect>): List<Rect>? {
        val row = Rect()
        boxes.forEach { row.union(it) }
        if (!row.intersect(0, 0, image.width, image.height) || row.height() < 8) return null
        row.inset(-3, 0)
        if (!row.intersect(0, 0, image.width, image.height)) return null
        val width = row.width()
        val height = row.height()
        val pixels = IntArray(width * height)
        image.getPixels(pixels, 0, width, row.left, row.top, width, height)
        val values = IntArray(pixels.size) { luminance(pixels[it]) }
        val sorted = values.sortedArray()
        val dark = sorted[sorted.size / 10]
        val light = sorted[sorted.size * 8 / 10]
        if (light - dark < 60) return null
        val threshold = (dark + light) / 2
        val spans = mutableListOf<Rect>()
        var start = -1
        for (x in 0..width) {
            val ink = x < width && (0 until height).count { values[it * width + x] <= threshold } >= 2
            if (ink && start < 0) start = x
            if (!ink && start >= 0) {
                if (x - start >= 4) spans += Rect(row.left + start, row.top, row.left + x, row.bottom)
                start = -1
            }
        }
        if (spans.size != boxes.size || spans.indices.any { i ->
                val center = spans[i].exactCenterX()
                center < boxes[i].left || center >= boxes[i].right
            }) return null
        return spans
    }

    fun mask(image: Bitmap, bounds: Rect): BooleanArray? {
        val box = Rect(bounds)
        if (!box.intersect(0, 0, image.width, image.height) || box.width() < 4 || box.height() < 8 ||
            box.width() > 256 || box.height() > 256) return null
        val width = box.width()
        val height = box.height()
        val pixels = IntArray(width * height)
        image.getPixels(pixels, 0, width, box.left, box.top, width, height)
        val lightness = IntArray(pixels.size) { luminance(pixels[it]) }
        val dark = lightness.min()
        val light = lightness.max()
        if (light - dark < 60) return null
        val threshold = (light + dark) / 2
        var left = width
        var right = -1
        var top = height
        var bottom = -1
        for (y in 0 until height) for (x in 0 until width) {
            if (lightness[y * width + x] > threshold) continue
            left = minOf(left, x)
            right = maxOf(right, x)
            top = minOf(top, y)
            bottom = maxOf(bottom, y)
        }
        if (right - left < 3 || bottom - top < 7) return null
        return BooleanArray(WIDTH * HEIGHT) { index ->
            val x = left + ((index % WIDTH + .5f) * (right - left + 1) / WIDTH).toInt()
            val y = top + ((index / WIDTH + .5f) * (bottom - top + 1) / HEIGHT).toInt()
            lightness[y * width + x] <= threshold
        }
    }

    fun looksLikeRepeatedFive(doubtful: BooleanArray, fives: List<BooleanArray>, otherDigits: List<BooleanArray>): Boolean {
        if (fives.size < 2 || otherDigits.isEmpty()) return false
        val support = fives.map { similarity(doubtful, it) }.sortedDescending()[1]
        val competing = otherDigits.maxOf { similarity(doubtful, it) }
        return support >= .82f && support - competing >= .09f
    }

    private fun similarity(a: BooleanArray, b: BooleanArray): Float {
        var best = 0f
        for (dx in -1..1) for (dy in -1..1) {
            var common = 0
            var either = 0
            for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
                val left = a[y * WIDTH + x]
                val bx = x + dx
                val by = y + dy
                val right = bx in 0 until WIDTH && by in 0 until HEIGHT && b[by * WIDTH + bx]
                if (left || right) either++
                if (left && right) common++
            }
            if (either > 0) best = maxOf(best, common.toFloat() / either)
        }
        return best
    }
}
