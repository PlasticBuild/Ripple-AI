package com.plasticbuild.ripple.ui

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CapturedStatusBarProtectionInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun protectionIsOpaqueAndLeavesScreenshotPixelsAndCoordinatesUntouched() {
        val screenshot = fixture()
        val original = screenshot.pixels()
        var dark by mutableStateOf(false)
        val lightSurface = Color(0xffeee7dc)
        val darkSurface = Color(0xff18232f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                val scheme = if (dark) darkColorScheme(surface = darkSurface.copy(alpha = .35f))
                    else lightColorScheme(surface = lightSurface.copy(alpha = .35f))
                MaterialTheme(colorScheme = scheme) {
                    Box(Modifier.size(WIDTH.dp, HEIGHT.dp).testTag(CAPTURE)) {
                        Image(screenshot.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                        CapturedStatusBarProtection(Modifier.matchParentSize().zIndex(20f), WindowInsets(top = 24))
                    }
                }
            }
        }
        assertPixels(screenshot, 24, lightSurface)
        compose.runOnIdle { dark = true }
        assertPixels(screenshot, 24, darkSurface)
        assertEquals(WIDTH, screenshot.width)
        assertEquals(HEIGHT, screenshot.height)
        assertArrayEquals("Rendering must never edit the OCR/crop source", original, screenshot.pixels())
    }

    @Test fun protectionAlsoCoversTheCopyTextAndroidViewAboveTheScreenshot() {
        val screenshot = fixture()
        val original = screenshot.pixels()
        val surface = Color(0xff14202a)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                MaterialTheme(colorScheme = darkColorScheme(surface = surface)) {
                    Box(Modifier.size(WIDTH.dp, HEIGHT.dp).testTag(CAPTURE)) {
                        // CaptureScreen's Copy Text view draws the screenshot again
                        // at z=10; the protection must be a higher outer sibling.
                        Box(Modifier.fillMaxSize()) {
                            AndroidView(factory = { context -> object : View(context) {
                                override fun onDraw(canvas: android.graphics.Canvas) {
                                    canvas.drawBitmap(screenshot, 0f, 0f, null)
                                }
                            } }, modifier = Modifier.fillMaxSize().zIndex(10f))
                        }
                        CapturedStatusBarProtection(Modifier.matchParentSize().zIndex(20f), WindowInsets(top = 24))
                    }
                }
            }
        }
        assertPixels(screenshot, 24, surface)
        assertArrayEquals(original, screenshot.pixels())
    }

    @Test fun visibleInsetChangesOnlyTheCoveredStripAndHiddenBarsCoverNothing() {
        val screenshot = fixture()
        var top by mutableIntStateOf(24)
        val surface = Color(0xffe1e9ef)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                MaterialTheme(colorScheme = lightColorScheme(surface = surface)) {
                    Box(Modifier.size(WIDTH.dp, HEIGHT.dp).testTag(CAPTURE)) {
                        Image(screenshot.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                        // Non-status-bar insets must never produce a bottom mask.
                        CapturedStatusBarProtection(Modifier.matchParentSize().zIndex(20f), WindowInsets(top = top, bottom = 32))
                    }
                }
            }
        }
        assertPixels(screenshot, 24, surface)
        compose.runOnIdle { top = 48 }
        assertPixels(screenshot, 48, surface)
        compose.runOnIdle { top = 0 }
        assertPixels(screenshot, 0, surface)
    }

    private fun assertPixels(source: Bitmap, inset: Int, surface: Color) {
        val rendered = compose.onNodeWithTag(CAPTURE).captureToImage().toPixelMap()
        assertEquals(WIDTH, rendered.width)
        assertEquals(HEIGHT, rendered.height)
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
            val expected = if (y < inset) surface.toArgb() else source.getPixel(x, y)
            assertEquals("Pixel ($x,$y), visible status-bar inset $inset", expected, rendered[x, y].toArgb())
        }
    }

    private fun fixture(): Bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888).apply {
        // Synthetic frozen clock-like marks and a unique coordinate pattern below.
        setPixels(IntArray(WIDTH * HEIGHT) { i ->
            val x = i % WIDTH; val y = i / WIDTH
            if (y < 24) if ((x / 3 + y / 3) % 2 == 0) 0xffffffff.toInt() else 0xff000000.toInt()
            else android.graphics.Color.rgb(x, y, (x + y) % 256)
        }, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
        density = Bitmap.DENSITY_NONE
    }

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    companion object {
        private const val WIDTH = 128
        private const val HEIGHT = 192
        private const val CAPTURE = "captured-screen"
    }
}
