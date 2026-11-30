package com.plasticbuild.ripple.maps

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** Layout-only synthetic slots. No map Activity, map renderer, style request, picker or network. */
@RunWith(AndroidJUnit4::class)
class RippleMapLayoutInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun landscapeLargeTextActionsScrollBesideAnUnmovingFullHeightMap() {
        compose.setContent { Fixture(800, 320, 2f) }
        val root = compose.onNodeWithTag("fixture").fetchSemanticsNode().boundsInRoot
        val map = compose.onNodeWithTag("map-slot").fetchSemanticsNode().boundsInRoot
        assertEquals(root.top, map.top, 1f)
        assertEquals(root.bottom, map.bottom, 1f)
        assertTrue(map.width >= root.width / 2)
        for (label in listOf("Directions in Maps", "Use in chat")) {
            val action = compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
            val node = action.fetchSemanticsNode()
            val bounds = node.boundsInRoot
            assertTrue(bounds.left >= root.left && bounds.right <= map.left + 1f)
            assertTrue("Entire action must be visible after scrolling", bounds.height >= node.size.height - 1f)
            assertEquals(map, compose.onNodeWithTag("map-slot").fetchSemanticsNode().boundsInRoot)
        }
    }

    @Test fun portraitLargeTextKeepsMapBelowScrollableControls() {
        compose.setContent { Fixture(360, 640, 2f) }
        val root = compose.onNodeWithTag("fixture").fetchSemanticsNode().boundsInRoot
        val map = compose.onNodeWithTag("map-slot").fetchSemanticsNode().boundsInRoot
        assertEquals(root.left, map.left, 1f)
        assertEquals(root.right, map.right, 1f)
        assertEquals(root.bottom, map.bottom, 1f)
        assertTrue(map.height >= root.height / 2)
        val action = compose.onNodeWithText("Use in chat").performScrollTo().assertIsDisplayed().fetchSemanticsNode()
        assertTrue(action.boundsInRoot.bottom <= map.top + 1f)
        assertTrue(action.boundsInRoot.height >= action.size.height - 1f)
    }

    @Test fun windowReflowRetainsTheSameMapCompositionSlot() {
        val landscape = mutableStateOf(false)
        val entered = AtomicInteger()
        val disposed = AtomicInteger()
        compose.setContent {
            Fixture(if (landscape.value) 800 else 360, if (landscape.value) 320 else 640, 1f,
                onMapEnter = { entered.incrementAndGet() }, onMapDispose = { disposed.incrementAndGet() })
        }
        compose.waitForIdle()
        assertEquals(1, entered.get())
        compose.runOnUiThread { landscape.value = true }
        compose.waitForIdle()
        assertEquals(1, entered.get())
        assertEquals(0, disposed.get())
        val root = compose.onNodeWithTag("fixture").fetchSemanticsNode().boundsInRoot
        val map = compose.onNodeWithTag("map-slot").fetchSemanticsNode().boundsInRoot
        assertEquals(root.top, map.top, 1f)
        assertTrue(map.left > root.left)
    }

    @Test fun landscapeSidebarRespectsRightToLeftPlacement() {
        compose.setContent { CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { Fixture(800, 320, 1f) } }
        val root = compose.onNodeWithTag("fixture").fetchSemanticsNode().boundsInRoot
        val map = compose.onNodeWithTag("map-slot").fetchSemanticsNode().boundsInRoot
        assertEquals(root.left, map.left, 1f)
        val action = compose.onNodeWithText("Directions in Maps").performScrollTo().fetchSemanticsNode().boundsInRoot
        assertTrue(action.left >= map.right - 1f)
    }

    @Composable private fun Fixture(width: Int, height: Int, fontScale: Float,
                                    onMapEnter: () -> Unit = {}, onMapDispose: () -> Unit = {}) {
        CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
            MaterialTheme {
                Box(Modifier.requiredSize(width.dp, height.dp).testTag("fixture")) {
                    RippleMapLayout(Modifier.fillMaxSize(), controls = {
                        Text("Ripple Maps", Modifier.padding(12.dp), style = MaterialTheme.typography.titleLarge)
                        OutlinedTextField("Synthetic address", {}, Modifier.fillMaxWidth(), singleLine = true)
                        Text("A synthetic selected place", Modifier.padding(12.dp), style = MaterialTheme.typography.titleMedium)
                        Button(onClick = {}) { Text("Directions in Maps") }
                        OutlinedButton(onClick = {}) { Text("Use in chat") }
                        Text("Synthetic disclosure text. ".repeat(30), Modifier.padding(12.dp))
                    }, mapContent = {
                        DisposableEffect(Unit) { onMapEnter(); onDispose(onMapDispose) }
                        Box(Modifier.fillMaxSize().background(Color.Gray).testTag("map-slot")) { Text("Synthetic map") }
                    })
                }
            }
        }
    }
}
