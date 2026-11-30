package com.plasticbuild.ripple

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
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

@RunWith(AndroidJUnit4::class)
class ChatTopFadeInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    @Test fun cachedMaskFadesOnlyTheTopWithoutChangingLayoutOrSemantics() {
        compose.setContent { MaterialTheme {
            Box(Modifier.size(100.dp, 200.dp).background(Color.Black).testTag("fade-raster")) {
                Box(Modifier.fillMaxSize().chatTopFade(80).background(Color.Red).testTag("messages"))
            }
        } }
        val parent = compose.onNodeWithTag("fade-raster").fetchSemanticsNode().boundsInRoot
        val child = compose.onNodeWithTag("messages").assertExists().fetchSemanticsNode().boundsInRoot
        assertEquals(parent, child)
        val pixels = compose.onNodeWithTag("fade-raster").captureToImage().toPixelMap()
        val x = pixels.width / 2
        assertTrue(pixels[x, 1].red < .05f)
        assertTrue(pixels[x, pixels.height / 2].red > .95f)
    }
    @Test fun zeroExtentHasNoMaskAndKeepsTheWholeTranscriptVisible() {
        compose.setContent { MaterialTheme {
            Box(Modifier.size(100.dp, 200.dp).chatTopFade(0).background(Color.Red).testTag("messages"))
        } }
        val pixels = compose.onNodeWithTag("messages").captureToImage().toPixelMap()
        assertEquals(pixels[pixels.width / 2, 1], pixels[pixels.width / 2, pixels.height - 2])
        assertTrue(pixels[pixels.width / 2, 1].red > .95f)
    }
}
