package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import androidx.compose.runtime.mutableLongStateOf
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot

/** Real raster checks for the material shared by held and interactive controls. */
@RunWith(AndroidJUnit4::class)
class CaptureChromeMaterialInstrumentedTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefix = "capture-material-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val context = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return app.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { app.deleteSharedPreferences(prefix + it) } }

    @Test fun glassIsTranslucentOnItsFirstPaintAndKeepsItsAlphaWhileMoving() {
        AppearancePreferences.setOledBlack(context, false)
        AppearancePreferences.setMaterialYou(context, false)
        for (dark in listOf(false, true)) for (style in listOf(ThemeStyle.CLASSIC, ThemeStyle.PRISMATIC)) {
            AppearancePreferences.setMode(context, if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT)
            InterfaceTheme.set(context, style)
            val material = CaptureChromeDrawable(context, 24f)
            material.setBounds(0, 0, 240, 84)
            val reference = paint(material, 0)
            try {
                val alpha = Color.alpha(reference.getPixel(120, 42))
                assertTrue("$style/$dark must keep its light tint on its first frame: $alpha", alpha in 35..110)
                assertEquals("Rounded control corners stay clear", 0, Color.alpha(reference.getPixel(0, 0)))
                for (offset in listOf(4, 21, 48)) {
                    val moved = paint(material, offset)
                    try {
                        for (y in 3 until 81 step 7) for (x in 3 until 237 step 11)
                            assertEquals("Moving the control must not change its material", reference.getPixel(x, y), moved.getPixel(x, y + offset))
                    } finally { moved.recycle() }
                }
                assertEquals(255, material.alpha)
            } finally { reference.recycle() }
        }
    }

    @Test fun matteAndBlackChoicesKeepTheUnderlyingScreenVisibleWithoutMutatingPreferences() {
        for (style in ThemeStyle.entries) for (black in listOf(false, true)) {
            AppearancePreferences.setMode(context, AppearanceMode.DARK)
            AppearancePreferences.setOledBlack(context, black)
            InterfaceTheme.set(context, style)
            val before = context.getSharedPreferences("circle_custom", 0).all.toMap()
            val material = CaptureChromeDrawable(context, 24f)
            material.setBounds(0, 0, 240, 84)
            val first = paint(material, 0)
            val last = paint(material, 20)
            try {
                assertEquals(first.getPixel(120, 42), last.getPixel(120, 62))
                assertTrue("$style/$black overlay remains translucent", Color.alpha(first.getPixel(120, 42)) in 35..110)
                assertEquals(before, context.getSharedPreferences("circle_custom", 0).all)
            } finally { first.recycle(); last.recycle() }
        }
    }

    @Test fun prismaticReflectionsFollowTheWavePerPixelWhileTheBodyAndBaseOutlineStayVisible() {
        AppearancePreferences.setMode(context, AppearanceMode.DARK)
        AppearancePreferences.setMaterialYou(context, false)
        InterfaceTheme.set(context, ThemeStyle.PRISMATIC)
        val material = CaptureChromeDrawable(context, 24f).apply { setBounds(0, 0, 240, 84) }
        val quiet = paintWave(material, 0f)
        val beforeHit = paintWave(material, 150f)
        val partial = paintWave(material, 320f)
        val complete = paintWave(material, 1_000f)
        val normal = paint(material, 0)
        try {
            // In dark mode the body is at most 30% opaque, regardless of palette.
            // Exceeding that coverage at the straight edge proves the base rim was drawn.
            val edgePixels = kotlin.math.ceil(context.resources.displayMetrics.density * 2f).toInt()
                .coerceIn(1, quiet.width)
            val quietEdgeAlpha = (0 until edgePixels).maxOf { Color.alpha(quiet.getPixel(it, 42)) }
            var reachedReflections = 0
            var waitingReflections = 0
            var reachedPixels = 0
            var unreachedPixels = 0
            var reachedMismatches = 0
            var reachedAlphaMismatches = 0
            var reachedOutsideAlphaQuantum = 0
            var reachedOutsideRgbQuantum = 0
            var unreachedMismatches = 0
            var maxAlphaDelta = 0
            var maxRedDelta = 0
            var maxGreenDelta = 0
            var maxBlueDelta = 0
            var firstReachedMismatch: JSONObject? = null
            var firstAlphaMismatch: JSONObject? = null
            var firstUnreachedMismatch: JSONObject? = null
            // API36's full-image scan found two reached-pixel differences:
            // all ARGB deltas <= 1, including one coverage/alpha step. Bound
            // every channel; retain exact quiet, pre-hit and completed checks.
            val rgbQuantum = 1
            val alphaQuantum = 1
            for (y in 0 until 84) for (x in 0 until 240) {
                val distance = hypot(x + .5f + 200f, y + .5f - 42f)
                if (distance < 318f) {
                    reachedPixels++
                    val expected = normal.getPixel(x, y)
                    val actual = partial.getPixel(x, y)
                    val alphaDelta = abs(Color.alpha(expected) - Color.alpha(actual))
                    val redDelta = abs(Color.red(expected) - Color.red(actual))
                    val greenDelta = abs(Color.green(expected) - Color.green(actual))
                    val blueDelta = abs(Color.blue(expected) - Color.blue(actual))
                    maxAlphaDelta = maxOf(maxAlphaDelta, alphaDelta)
                    maxRedDelta = maxOf(maxRedDelta, redDelta)
                    maxGreenDelta = maxOf(maxGreenDelta, greenDelta)
                    maxBlueDelta = maxOf(maxBlueDelta, blueDelta)
                    if (alphaDelta != 0) {
                        reachedAlphaMismatches++
                        if (firstAlphaMismatch == null) firstAlphaMismatch = pixelMismatch(x, y, expected, actual)
                    }
                    if (alphaDelta > alphaQuantum) reachedOutsideAlphaQuantum++
                    if (maxOf(redDelta, greenDelta, blueDelta) > rgbQuantum) reachedOutsideRgbQuantum++
                    if (expected != actual) {
                        reachedMismatches++
                        if (firstReachedMismatch == null) firstReachedMismatch = pixelMismatch(x, y, expected, actual)
                    }
                    if (actual != quiet.getPixel(x, y)) reachedReflections++
                } else if (distance > 322f) {
                    unreachedPixels++
                    val expected = quiet.getPixel(x, y)
                    val actual = partial.getPixel(x, y)
                    if (expected != actual) {
                        unreachedMismatches++
                        if (firstUnreachedMismatch == null) firstUnreachedMismatch = pixelMismatch(x, y, expected, actual)
                    }
                    if (normal.getPixel(x, y) != quiet.getPixel(x, y)) waitingReflections++
                }
            }
            val diagnostics = JSONObject().put("schema", 1).put("rgbQuantum", rgbQuantum)
                .put("alphaQuantum", alphaQuantum)
                .put("reachedPixels", reachedPixels).put("unreachedPixels", unreachedPixels)
                .put("reachedMismatches", reachedMismatches).put("reachedAlphaMismatches", reachedAlphaMismatches)
                .put("reachedOutsideAlphaQuantum", reachedOutsideAlphaQuantum)
                .put("reachedOutsideRgbQuantum", reachedOutsideRgbQuantum).put("unreachedMismatches", unreachedMismatches)
                .put("maxAlphaDelta", maxAlphaDelta).put("maxRedDelta", maxRedDelta)
                .put("maxGreenDelta", maxGreenDelta).put("maxBlueDelta", maxBlueDelta)
                .put("reachedReflections", reachedReflections).put("waitingReflections", waitingReflections)
                .put("quietBodyAlpha", Color.alpha(quiet.getPixel(120, 42))).put("quietEdgeAlpha", quietEdgeAlpha)
                .put("firstReachedMismatch", firstReachedMismatch ?: JSONObject.NULL)
                .put("firstAlphaMismatch", firstAlphaMismatch ?: JSONObject.NULL)
                .put("firstUnreachedMismatch", firstUnreachedMismatch ?: JSONObject.NULL)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putString("captureChromeWaveRaster", diagnostics.toString())
            })
            assertBitmapEquals("No reflections before the wave reaches the control", quiet, beforeHit)
            assertBitmapEquals("A completed wave restores the normal material", normal, complete)
            assertTrue("The translucent body remains visible before first contact",
                Color.alpha(quiet.getPixel(120, 42)) in 35..110)
            assertTrue("The quiet outline adds coverage beyond the maximum body tint", quietEdgeAlpha > 77)
            assertEquals("Reached alpha may differ by at most one coverage step: $diagnostics", 0, reachedOutsideAlphaQuantum)
            assertEquals("Reached RGB channels may differ by at most one quantization step: $diagnostics", 0, reachedOutsideRgbQuantum)
            assertEquals("Every unreached pixel must keep exactly the quiet material: $diagnostics", 0, unreachedMismatches)
            assertTrue("The test must cross a visible portion of the decorative rim", reachedReflections > 0)
            assertTrue("A different portion of the rim must still await the wave", waitingReflections > 0)
        } finally { quiet.recycle(); beforeHit.recycle(); partial.recycle(); complete.recycle(); normal.recycle() }
    }

    @Test fun sharedEntranceClockAndImmediateFallbacksNeverReplayTheChromeReveal() {
        val now = mutableLongStateOf(1_000L)
        val options = OverlayHazeState().options(false)
        val session = CaptureEffectSession(1_000L)
        val frame = CaptureEffectFrame(options, true, session, 1_000L, now)
        assertEquals(0f, frame.chromeRadius(240f, 84f), 0f)
        now.longValue = 1_000L + options.durationMillis / 2
        val handover = CaptureEffectFrame(options, true, session, now.longValue, now)
        assertEquals(.5f, frame.progress, 0f)
        assertEquals("Held and interactive controls share the same absolute wave",
            frame.chromeRadius(240f, 84f), handover.chromeRadius(240f, 84f), 0f)
        now.longValue = 1_000L + options.durationMillis
        val freshNow = mutableLongStateOf(1_000L)
        val futureNow = mutableLongStateOf(1_000L)
        val future = CaptureEffectFrame(options, true, CaptureEffectSession(5_000L), 1_000L, futureNow)
        assertEquals(Float.POSITIVE_INFINITY, future.chromeRadius(240f, 84f), 0f)
        // If future admission were re-evaluated, this would incorrectly start a partial wave.
        futureNow.longValue = 5_100L
        val fallbacks = listOf(
            "finished" to frame,
            "restored finished" to CaptureEffectFrame(options, true, session, now.longValue, now),
            "no ripple" to CaptureEffectFrame(options.copy(ripple = false), true, session, 1_000L, freshNow),
            "reduced motion" to CaptureEffectFrame(options, false, session, 1_000L, freshNow),
            "missing session" to CaptureEffectFrame(options, true, null, 1_000L, freshNow),
            "invalid session" to CaptureEffectFrame(options, true, CaptureEffectSession(0L), 1_000L, freshNow),
            "future session never admitted later" to future,
            "zero CTS intensity" to CaptureEffectFrame(OverlayHazeState(rippleIntensity = 0).options(false), true, session, 1_000L, freshNow),
            "zero assistant intensity" to CaptureEffectFrame(OverlayHazeState(rippleIntensity = 0).options(true), true, session, 1_000L, freshNow))
        AppearancePreferences.setMode(context, AppearanceMode.DARK)
        InterfaceTheme.set(context, ThemeStyle.PRISMATIC)
        val material = CaptureChromeDrawable(context, 24f).apply { setBounds(0, 0, 240, 84) }
        val normal = paint(material, 0)
        try {
            fallbacks.forEach { (name, fallback) ->
                val radius = fallback.chromeRadius(240f, 84f)
                assertEquals("$name must show the normal chrome immediately", Float.POSITIVE_INFINITY, radius, 0f)
                val rendered = paintWave(material, radius)
                try { assertBitmapEquals(name, normal, rendered) } finally { rendered.recycle() }
            }
        } finally { normal.recycle() }
    }

    private fun paintWave(material: CaptureChromeDrawable, radius: Float): Bitmap =
        Bitmap.createBitmap(240, 140, Bitmap.Config.ARGB_8888).also {
            material.draw(Canvas(it), -200f, 42f, radius)
        }

    private fun pixelMismatch(x: Int, y: Int, expected: Int, actual: Int) = JSONObject()
        .put("x", x).put("y", y)
        .put("expectedArgb", Integer.toHexString(expected).padStart(8, '0'))
        .put("actualArgb", Integer.toHexString(actual).padStart(8, '0'))

    private fun assertBitmapEquals(message: String, expected: Bitmap, actual: Bitmap) {
        val first = IntArray(expected.width * expected.height)
        val second = IntArray(actual.width * actual.height)
        expected.getPixels(first, 0, expected.width, 0, 0, expected.width, expected.height)
        actual.getPixels(second, 0, actual.width, 0, 0, actual.width, actual.height)
        assertArrayEquals(message, first, second)
    }

    private fun paint(material: CaptureChromeDrawable, offset: Int): Bitmap =
        Bitmap.createBitmap(240, 140, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply { translate(0f, offset.toFloat()); material.draw(this) }
        }
}
