package com.plasticbuild.ripple.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

/** Cached diffuse vector strokes. The inner line remains readable throughout breathing. */
internal class SelectionOutlinePainter(density: Float) {
    private val widths = floatArrayOf(14f, 8f, 3f)
    private val opacity = floatArrayOf(.10f, .22f, .82f)
    private val strokes = Array(widths.size) { Stroke(widths[it] * density, cap = StrokeCap.Round, join = StrokeJoin.Round) }

    fun path(scope: DrawScope, path: Path, accent: Color, strength: Float) = with(scope) {
        for (index in strokes.indices) drawPath(path, accent.copy(alpha = accent.alpha * opacity[index] * strength), style = strokes[index])
    }

    fun rectangle(scope: DrawScope, topLeft: Offset, size: Size, accent: Color, strength: Float) = with(scope) {
        for (index in strokes.indices) drawRect(accent.copy(alpha = accent.alpha * opacity[index] * strength), topLeft, size, style = strokes[index])
    }
}
