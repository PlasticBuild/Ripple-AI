package com.plasticbuild.ripple

import android.graphics.Rect

/** Keeps accepted tokens unchanged; a selected area never becomes a second OCR input. */
internal object CaptureInspection {
    data class Selection(val words: List<OcrWord>, val edgeWords: Int)
    fun select(words: List<OcrWord>, area: Rect): Selection {
        var edges = 0
        val accepted = words.filter { word ->
            val b = word.bounds()
            val include = b.width() > 0 && b.height() > 0 &&
                b.centerX() >= area.left && b.centerX() < area.right &&
                b.centerY() >= area.top && b.centerY() < area.bottom
            if (include && (b.left < area.left || b.right > area.right || b.top < area.top || b.bottom > area.bottom)) edges++
            include
        }
        return Selection(accepted, edges)
    }
}
