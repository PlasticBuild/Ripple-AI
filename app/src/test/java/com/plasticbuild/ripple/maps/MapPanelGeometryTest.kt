package com.plasticbuild.ripple.maps

import org.junit.Assert.*
import org.junit.Test

class MapPanelGeometryTest {
    @Test fun shortWideWindowKeepsFullMapHeightAndAReadableBoundedSidebar() {
        val plan = MapPanelGeometry.forWindow(800, 320, 1f)
        assertTrue(plan.sideBySide)
        assertTrue(plan.controlsWidth in 240..360)
        assertTrue(800 - plan.controlsWidth >= 400)
        assertEquals(320, plan.controlsMaxHeight)
    }

    @Test fun portraitAndNarrowSplitWindowReserveAtLeastHalfHeightForMap() {
        for ((width, height) in listOf(360 to 640, 500 to 300, 300 to 220)) {
            val plan = MapPanelGeometry.forWindow(width, height, 1f)
            assertFalse(plan.sideBySide)
            assertEquals(width, plan.controlsWidth)
            assertEquals(height / 2, plan.controlsMaxHeight)
        }
    }

    @Test fun breakpointUsesDpAndNotRawPixels() {
        assertFalse(MapPanelGeometry.forWindow(1080, 900, 3f).sideBySide)
        val landscape = MapPanelGeometry.forWindow(2400, 900, 3f)
        assertTrue(landscape.sideBySide)
        assertTrue(landscape.controlsWidth in 720..1080)
        assertEquals(900, landscape.controlsMaxHeight)
        assertFalse(MapPanelGeometry.forWindow(599, 300, 1f).sideBySide)
        assertTrue(MapPanelGeometry.forWindow(600, 300, 1f).sideBySide)
    }

    @Test fun expandedWidthsRemainBoundedAndMapKeepsAtLeastHalfWidth() {
        for (density in listOf(1f, 2f, 3f)) for (widthDp in listOf(600, 840, 1200, 1800)) {
            val width = (widthDp * density).toInt()
            val plan = MapPanelGeometry.forWindow(width, (300 * density).toInt(), density)
            assertTrue(plan.sideBySide)
            assertTrue(plan.controlsWidth <= width / 2)
            assertTrue(plan.controlsWidth <= (360 * density).toInt())
        }
    }
}
