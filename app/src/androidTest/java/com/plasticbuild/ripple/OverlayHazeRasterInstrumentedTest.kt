package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Canvas shader checks, independent of capture/network/model initialization. */
@RunWith(AndroidJUnit4::class)
class OverlayHazeRasterInstrumentedTest {
    @Test fun centreStaysClearAndTheWaveReachesSidesBeforeCorners() {
        val renderer = renderer()
        val middle = paint(renderer, .65f)
        val full = paint(renderer, 1f)
        try {
            assertEquals(0, Color.alpha(middle.getPixel(120, 200)))
            assertTrue(Color.alpha(middle.getPixel(1, 200)) > 0)
            assertEquals(0, Color.alpha(middle.getPixel(120, 1)))
            assertEquals(0, Color.alpha(middle.getPixel(1, 1)))
            assertTrue(Color.alpha(full.getPixel(1, 1)) > 0)
            assertEquals(0, Color.alpha(full.getPixel(120, 200)))
        } finally { middle.recycle(); full.recycle() }
    }

    @Test fun cachedRadialShaderAdvancesWithoutLeavingEarlierPixelsBehind() {
        val renderer = renderer()
        val before = paint(renderer, .3f)
        val after = paint(renderer, .7f)
        val repeated = paint(renderer, .3f)
        try {
            assertEquals(0, Color.alpha(before.getPixel(1, 200)))
            assertTrue(Color.alpha(after.getPixel(1, 200)) > 0)
            assertEquals(before.getPixel(1, 200), repeated.getPixel(1, 200))
        } finally { before.recycle(); after.recycle(); repeated.recycle() }
    }

    @Test fun nativeAndComposeCallersShareTheSameFirstFrameMaterial() {
        val native = paint(renderer(), .65f, true)
        val compose = paint(renderer(), .65f, true)
        try {
            for (y in 0 until 400 step 7) for (x in 0 until 240 step 5)
                assertEquals(native.getPixel(x, y), compose.getPixel(x, y))
            assertEquals(0, Color.alpha(native.getPixel(120, 200)))
        } finally { native.recycle(); compose.recycle() }
    }

    @Test fun edgeColorsStayStillAndLeaveTheReadingAreaClear() {
        val renderer = renderer()
        val first = paint(renderer, 1f)
        val moved = paint(renderer, 1f, idle = .25f)
        try {
            assertNotEquals(first.getPixel(12, 1) and 0xffffff, first.getPixel(228, 1) and 0xffffff)
            for (y in 0 until 400 step 7) for (x in 0 until 240 step 5)
                assertEquals(first.getPixel(x, y), moved.getPixel(x, y))
            assertEquals(0, Color.alpha(first.getPixel(8, 200)))
            assertEquals(0, Color.alpha(first.getPixel(120, 200)))
            assertEquals(0, Color.alpha(moved.getPixel(120, 200)))
        } finally { first.recycle(); moved.recycle() }
    }

    @Test fun waveOnlyKeepsEdgesClearAndBothOffDrawNothing() {
        val wave = paint(renderer(), .4f, ripple = true, edges = false)
        val disabled = paint(renderer(), .4f, edges = false)
        try {
            assertTrue(Color.alpha(wave.getPixel(120, 276)) > 0)
            assertEquals(0, Color.alpha(wave.getPixel(1, 200)))
            assertEquals(0, Color.alpha(wave.getPixel(1, 1)))
            for (y in 0 until 400 step 7) for (x in 0 until 240 step 5)
                assertEquals(0, disabled.getPixel(x, y))
        } finally { wave.recycle(); disabled.recycle() }
    }

    @Test fun intensityChangesOnlyItsEffectAndZeroDrawsNothing() {
        val dim = paint(renderer(edge = 50), 1f)
        val normal = paint(renderer(), 1f)
        val bright = paint(renderer(edge = 200), 1f)
        val zero = paint(renderer(edge = 0, ripple = 0), .4f, ripple = true)
        val wave = paint(renderer(edge = 0, ripple = 100), .4f, ripple = true, edges = false)
        val brightWave = paint(renderer(edge = 200, ripple = 200), .4f, ripple = true, edges = false)
        try {
            val dimAlpha = Color.alpha(dim.getPixel(120, 1))
            val normalAlpha = Color.alpha(normal.getPixel(120, 1))
            assertTrue(dimAlpha in 1 until normalAlpha)
            assertTrue(Color.alpha(bright.getPixel(120, 1)) > normalAlpha)
            assertTrue(Color.alpha(brightWave.getPixel(120, 276)) > Color.alpha(wave.getPixel(120, 276)))
            for (y in 0 until 400 step 7) for (x in 0 until 240 step 5)
                assertEquals(0, zero.getPixel(x, y))
        } finally { listOf(dim, normal, bright, zero, wave, brightWave).forEach { it.recycle() } }
    }

    @Test fun legacyBreathingInputsCannotRestartAnIdleSweep() {
        val renderer = renderer()
        val first = paint(renderer, 1f)
        val exhale = paint(renderer, 1f, breath = .5f)
        val next = paint(renderer, 1f, breath = 1f)
        val still = paint(renderer(breathing = false), 1f, breath = .5f)
        try {
            for (y in 0 until 400 step 7) for (x in 0 until 240 step 5) {
                assertEquals(first.getPixel(x, y), exhale.getPixel(x, y))
                assertEquals(first.getPixel(x, y), next.getPixel(x, y))
                assertEquals(first.getPixel(x, y), still.getPixel(x, y))
            }
            assertEquals(0, Color.alpha(exhale.getPixel(120, 200)))
        } finally { listOf(first, exhale, next, still).forEach { it.recycle() } }
    }

    private fun renderer(edge: Int = 100, ripple: Int = 100, breathing: Boolean = true) =
        OverlayHazeRenderer(Color.RED, Color.GREEN, Color.BLUE, 1f, edge, ripple, breathing).apply { resize(240f, 400f) }
    private fun paint(renderer: OverlayHazeRenderer, progress: Float, ripple: Boolean = false,
        edges: Boolean = true, idle: Float = 0f, breath: Float = 0f): Bitmap =
        Bitmap.createBitmap(240, 400, Bitmap.Config.ARGB_8888).also {
            renderer.draw(Canvas(it), progress, ripple, idle, edges, breath)
        }
}
