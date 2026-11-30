package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.ui.SelectionOutlinePainter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Android software raster oracles, independent of app preferences and model/network work. */
@RunWith(AndroidJUnit4::class)
class Build58MotionRasterInstrumentedTest {
    private fun haze(phase: Float, enabled: Boolean = true, intensity: Int = 100): Bitmap {
        val bitmap = Bitmap.createBitmap(320, 640, Bitmap.Config.ARGB_8888)
        val renderer = OverlayHazeRenderer(AndroidColor.WHITE, AndroidColor.WHITE, AndroidColor.WHITE,
            1f, edgeIntensity = intensity, rippleIntensity = 0, edgeBreathing = enabled)
        renderer.resize(320f, 640f)
        renderer.draw(Canvas(bitmap), breathPhase = phase)
        return bitmap
    }

    @Test fun edgeLightingIsStaticAcrossFormerBreathingPhases() {
        val first = haze(.25f)
        val second = haze(.75f)
        try {
            for (y in 0 until first.height step 7) for (x in 0 until first.width step 5)
                assertEquals(first.getPixel(x, y), second.getPixel(x, y))
            assertEquals(0, AndroidColor.alpha(first.getPixel(160, 8)))
        } finally { first.recycle(); second.recycle() }
    }

    @Test fun breathingOffIsPhaseInvariantAndZeroIntensityDrawsNothing() {
        val first = haze(.25f, enabled = false)
        val second = haze(.75f, enabled = false)
        val zero = haze(.25f, intensity = 0)
        try {
            val a = IntArray(first.width * first.height)
            val b = IntArray(a.size)
            val blank = IntArray(a.size)
            first.getPixels(a, 0, first.width, 0, 0, first.width, first.height)
            second.getPixels(b, 0, second.width, 0, 0, second.width, second.height)
            zero.getPixels(blank, 0, zero.width, 0, 0, zero.width, zero.height)
            assertArrayEquals(a, b)
            assertTrue(blank.all { it == 0 })
        } finally { first.recycle(); second.recycle(); zero.recycle() }
    }

    @Test fun selectionHasADiffuseHaloAndKeepsAVisibleCoreWhileBreathing() {
        fun render(strength: Float): Bitmap {
            val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888)
            val path = Path().apply { moveTo(40f, 80f); lineTo(280f, 80f) }
            val painter = SelectionOutlinePainter(1f)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, ComposeCanvas(bitmap.asImageBitmap()), Size(320f, 160f)) {
                painter.path(this, path, Color.White, strength)
            }
            return bitmap
        }
        val bright = render(OverlayHazeGeometry.breathingStrength(0f))
        val dim = render(OverlayHazeGeometry.breathingStrength(.5f))
        try {
            assertTrue(AndroidColor.alpha(bright.getPixel(160, 85)) > 0) // beyond the 3px core
            assertTrue(AndroidColor.alpha(bright.getPixel(160, 80)) > AndroidColor.alpha(bright.getPixel(160, 85)))
            assertTrue(AndroidColor.alpha(dim.getPixel(160, 80)) > 100)
            assertTrue(AndroidColor.alpha(dim.getPixel(160, 80)) < AndroidColor.alpha(bright.getPixel(160, 80)))
        } finally { bright.recycle(); dim.recycle() }
    }
}
