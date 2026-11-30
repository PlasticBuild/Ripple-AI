package com.plasticbuild.ripple.maps

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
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

/** Actual shared badge and map layout; scoped density, no renderer, network or global font setting. */
@RunWith(AndroidJUnit4::class)
class MapLoadingStatusInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun shortLandscapeLargeFontKeepsBadgeInsideMapAboveAttributionWithoutMovingMap() {
        val state = mutableStateOf(MapLoadState())
        compose.setContent { Fixture(state.value) }
        val map = compose.onNodeWithTag("map-slot").fetchSemanticsNode().boundsInRoot
        for (value in listOf(MapLoadState(), MapLoadState().styleLoaded())) {
            compose.runOnUiThread { state.value = value }
            val badge = compose.onNodeWithTag("map-loading").assertIsDisplayed().fetchSemanticsNode()
            val bounds = badge.boundsInRoot
            val attribution = compose.onNodeWithTag("native-attribution").fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.left >= map.left && bounds.right <= map.right)
            assertTrue(bounds.top >= map.top && bounds.bottom <= attribution.top)
            assertEquals("Badge must not be clipped vertically", badge.size.height.toFloat(), bounds.height, 1f)
            assertEquals("Loading state must not shift/reparent the map", map,
                compose.onNodeWithTag("map-slot").fetchSemanticsNode().boundsInRoot)
        }
        compose.runOnUiThread { state.value = state.value.rendered(true) }
        compose.onNodeWithTag("map-loading").assertDoesNotExist()
        assertEquals(map, compose.onNodeWithTag("map-slot").fetchSemanticsNode().boundsInRoot)
    }

    @Test fun rightToLeftShortWindowKeepsLargeFontStatusAwayFromAttribution() {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Fixture(MapLoadState().styleLoaded())
            }
        }
        val map = compose.onNodeWithTag("map-slot").fetchSemanticsNode().boundsInRoot
        val badge = compose.onNodeWithTag("map-loading").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val attribution = compose.onNodeWithTag("native-attribution").fetchSemanticsNode().boundsInRoot
        assertTrue(badge.left >= map.left && badge.right <= map.right)
        assertTrue(badge.bottom <= attribution.top)
    }

    @Composable private fun Fixture(state: MapLoadState) {
        CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
            MaterialTheme {
                Box(Modifier.requiredSize(640.dp, 280.dp)) {
                    RippleMapLayout(Modifier.fillMaxSize(), controls = {
                        Text("Ripple Maps", style = MaterialTheme.typography.titleLarge)
                        Text("Synthetic selected place", style = MaterialTheme.typography.titleMedium)
                        Text("Scrollable controls. ".repeat(25))
                    }, mapContent = {
                        Box(Modifier.fillMaxSize().background(Color.Gray).testTag("map-slot"))
                        // Approximate only the attribution's reserved rectangle, not SDK font metrics.
                        Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(28.dp).testTag("native-attribution"))
                        MapLoadingStatus(state, Modifier.align(Alignment.BottomStart)
                            .padding(start = 8.dp, bottom = 36.dp).testTag("map-loading"))
                    })
                }
            }
        }
    }
}
