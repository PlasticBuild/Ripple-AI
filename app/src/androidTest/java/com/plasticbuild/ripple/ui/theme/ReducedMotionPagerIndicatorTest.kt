package com.plasticbuild.ripple.ui.theme

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.LocalInterfaceAnimations
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ThemeStyle

/** Real drag through Compose Pager; no model, preference, network or history mutations. */
@RunWith(AndroidJUnit4::class)
class ReducedMotionPagerIndicatorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun backdropLayerExistsOnlyWhileMovingAndReleasesAtRest() {
        val enabled = mutableStateOf(false)
        val phase = mutableFloatStateOf(0f)
        var isolated = false
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val layer = Modifier.backgroundMotion(enabled.value, ThemeStyle.CLASSIC, 60_000L, phase)
            Box(layer.width(24.dp).height(24.dp))
            SideEffect { isolated = layer !== Modifier }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertFalse(isolated); enabled.value = true }
        compose.mainClock.advanceTimeBy(250)
        compose.runOnIdle {
            assertTrue(isolated)
            assertTrue(phase.floatValue > 0f)
            enabled.value = false
        }
        compose.mainClock.advanceTimeBy(100)
        val paused = compose.runOnIdle { assertFalse(isolated); phase.floatValue }
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertEquals(paused, phase.floatValue, 0f); enabled.value = true }
        compose.mainClock.advanceTimeBy(7_000)
        compose.runOnIdle {
            assertTrue(phase.floatValue > paused)
            assertFalse(isolated)
        }
        compose.mainClock.autoAdvance = true
    }

    @Test fun disabledDecorativeMotionStillTracksAnUnfinishedFingerDrag() {
        compose.setContent {
            MaterialTheme(darkColorScheme(surfaceContainer = Color.Black, secondaryContainer = Color.Red,
                outlineVariant = Color.Red, onSurface = Color.White, onSecondaryContainer = Color.White)) {
                CompositionLocalProvider(LocalInterfaceTheme provides ThemeStyle.MINERAL,
                    LocalInterfaceAnimations provides false) {
                    val pager = rememberPagerState(initialPage = 1, pageCount = { 3 })
                    Column(Modifier.width(300.dp)) {
                        HorizontalPager(pager, Modifier.fillMaxWidth().height(240.dp).testTag("drag-pages")) {
                            Box(Modifier.fillMaxSize())
                        }
                        ThemedHomeNavigation({ pager.currentPage + pager.currentPageOffsetFraction },
                            pager.currentPage, false, Modifier.fillMaxWidth()) { }
                    }
                }
            }
        }
        fun redCenter(): Float {
            val pixels = compose.onNodeWithTag("themed-home-navigation").captureToImage().toPixelMap()
            var sum = 0L; var count = 0
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val p = pixels[x, y]
                if (p.red > .8f && p.green < .2f && p.blue < .2f) { sum += x; count++ }
            }
            assertTrue("The selected Mineral pill must be visible", count > 100)
            return sum.toFloat() / count
        }
        val rail = compose.onNodeWithTag("themed-home-navigation")
        val width = rail.fetchSemanticsNode().size.width.toFloat()
        val start = redCenter()
        val page = compose.onNodeWithTag("drag-pages")
        val size = page.fetchSemanticsNode().size
        page.performTouchInput {
            down(Offset(size.width * .4f, size.height * .5f))
            moveBy(Offset(size.width * .10f, 0f), delayMillis = 40L)
            moveBy(Offset(size.width * .18f, 0f), delayMillis = 100L)
        }
        try {
            compose.onNodeWithContentDescription("Chat").assertIsSelected()
            assertTrue("The indicator follows the held finger before the selected page changes", redCenter() < start - width * .05f)
        } finally { page.performTouchInput { cancel() } }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Chat").assertIsSelected()
        assertEquals(start, redCenter(), 2f)
    }
}
