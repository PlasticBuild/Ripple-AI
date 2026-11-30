package com.plasticbuild.ripple.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ThemeStyle

@RunWith(AndroidJUnit4::class)
class OpticalNavigationInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun iconOnlyRailKeepsNamedSelectedFortyEightDpTargets() {
        var selected by mutableIntStateOf(1)
        compose.setContent { MaterialTheme { CompositionLocalProvider(LocalInterfaceTheme provides ThemeStyle.MINERAL) {
            ThemedHomeNavigation({ selected.toFloat() }, selected, false, Modifier.width(240.dp)) { selected = it }
        } } }
        for (label in listOf("History", "Chat", "Snapshots")) {
            compose.onNodeWithContentDescription(label).assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        compose.onNodeWithContentDescription("Chat").assertIsSelected()
        compose.onNodeWithContentDescription("History").performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(0, selected) }
    }

    @Test fun labelsCanGrowOnNarrowLargeFontWindowsWithoutShrinkingTargets() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f), LocalInterfaceTheme provides ThemeStyle.MINERAL) {
                MaterialTheme { ThemedHomeNavigation({ 1f }, 1, true, Modifier.width(240.dp)) {} }
            }
        }
        listOf("History", "Chat", "Snapshots").forEach {
            compose.onNodeWithContentDescription(it).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        }
        compose.onNodeWithTag("themed-home-navigation").assertHeightIsAtLeast(70.dp)
    }

    /** Direct renderer use deliberately bypasses RailPainter's old-device/OEM fallback. */
    @Test @SdkSuppress(minSdkVersion = 33)
    fun hardwareShaderCompilesAndDisplacesTheEnvironmentInsteadOfOnlyDrawingARim() {
        var refraction by mutableFloatStateOf(0f)
        val palette = RailPalette(0xff265ad0.toInt(), 0xff54bdb0.toInt(), 0xffd48fbb.toInt(),
            0xfff4f0e8.toInt(), 0xffe8e3da.toInt(), 0xffd8e2ff.toInt(), 0xff848790.toInt(),
            0xff000000.toInt(), 0xffffffff.toInt())
        compose.setContent {
            Canvas(Modifier.size(280.dp, 72.dp).testTag("shader-proof").drawWithCache {
                val renderer = OpticalRailShaders(size.width, size.height, density, palette)
                val shape = OpticalLensGeometry.calculate(size.width, size.height, density, 1f, 1, 0f, true)
                onDrawBehind {
                    drawIntoCanvas {
                        assertTrue("The actual shader path requires a hardware-backed test window", it.nativeCanvas.isHardwareAccelerated)
                        renderer.drawRail(it.nativeCanvas)
                        renderer.drawLens(it.nativeCanvas, shape, refraction)
                    }
                }
            }) {}
        }
        val flat = compose.onNodeWithTag("shader-proof").captureToImage().toPixelMap()
        compose.runOnIdle { refraction = 1f }
        val bent = compose.onNodeWithTag("shader-proof").captureToImage().toPixelMap()
        var changed = 0
        for (y in 0 until flat.height) for (x in flat.width / 3 until flat.width * 2 / 3) {
            val a = flat[x, y]; val b = bent[x, y]
            if (kotlin.math.abs(a.red - b.red) + kotlin.math.abs(a.green - b.green) + kotlin.math.abs(a.blue - b.blue) > .025f) changed++
        }
        assertTrue("Only refraction changed; the same rim/light must reveal displaced rail pixels", changed > 40)
    }
}
