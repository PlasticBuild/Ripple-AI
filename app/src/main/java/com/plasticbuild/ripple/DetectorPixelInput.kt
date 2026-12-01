package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Same filtered white-backed resize and RGB bytes, with one row of temporary pixels. */
internal object DetectorPixelInput {
    fun fromBitmap(source: Bitmap, inputSize: Int): ByteBuffer {
        val scaled = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(scaled).apply {
                drawColor(Color.WHITE)
                drawBitmap(source, null, Rect(0, 0, inputSize, inputSize), Paint(Paint.FILTER_BITMAP_FLAG))
            }
            rgb(inputSize, inputSize) { y, row -> scaled.getPixels(row, 0, inputSize, 0, y, inputSize, 1) }
        } finally { scaled.recycle() }
    }

    internal fun rgb(width: Int, height: Int, readRow: (Int, IntArray) -> Unit): ByteBuffer {
        require(width > 0 && height > 0 && width.toLong() * height <= Int.MAX_VALUE / 3)
        val input = ByteBuffer.allocateDirect(width * height * 3).order(ByteOrder.nativeOrder())
        val row = IntArray(width)
        for (y in 0 until height) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            readRow(y, row)
            for (pixel in row) input.put((pixel shr 16).toByte()).put((pixel shr 8).toByte()).put(pixel.toByte())
        }
        return input.apply { rewind() }
    }
}
