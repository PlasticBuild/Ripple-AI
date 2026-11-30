package com.plasticbuild.ripple.ui.theme

import org.junit.Assert.*
import org.junit.Test

class OpticalNavigationGeometryTest {
    private fun shape(p: Float, press: Float = 0f, motion: Boolean = true, optical: Boolean = true) =
        OpticalLensGeometry.calculate(360f, 64f, 1f, p, 1, press, motion, optical)

    @Test fun endpointsAlignToThreeEqualTouchColumns() {
        assertEquals(60f, shape(0f).centerX, .001f)
        assertEquals(180f, shape(1f).centerX, .001f)
        assertEquals(300f, shape(2f).centerX, .001f)
    }

    @Test fun oneLensMovesContinuouslyAndOnlyStretchesDuringTravel() {
        val resting = shape(0f)
        val moving = shape(.5f)
        assertEquals(120f, moving.centerX, .001f)
        assertTrue(moving.width > resting.width)
        assertTrue(moving.height < resting.height)
        assertEquals(resting.width, shape(1f).width, .001f)
        assertTrue(kotlin.math.abs(shape(.501f).centerX - shape(.5f).centerX) < .2f)
    }

    @Test fun pressingCompressesTheSameBodyAndTightensItsShadow() {
        val released = shape(1f)
        val pressed = shape(1f, 1f)
        assertEquals(released.centerX, pressed.centerX, .001f)
        assertTrue(pressed.width < released.width)
        assertTrue(pressed.height < released.height)
        assertTrue(pressed.shadowRadius < released.shadowRadius)
        assertTrue(pressed.shadowDrop < released.shadowDrop)
    }

    @Test fun disabledMotionStillFollowsFingerWithoutTravelOrPressMorph() {
        for (optical in listOf(true, false)) {
            val moving = shape(.3f, 1f, motion = false, optical = optical)
            val settled = shape(1f, motion = false, optical = optical)
            assertEquals(96f, moving.centerX, .001f)
            assertEquals(settled.width, moving.width, .001f)
            assertEquals(settled.height, moving.height, .001f)
            assertEquals(0f, moving.travel, .001f)
            assertEquals(0f, moving.press, .001f)
        }
    }

    @Test fun disabledMotionUsesSelectedPageOnlyForInvalidPosition() {
        assertEquals(shape(1f, motion = false), shape(Float.NaN, 1f, motion = false))
        assertEquals(shape(1f, motion = false), shape(Float.POSITIVE_INFINITY, motion = false))
    }

    @Test fun mineralSlidesWithoutOpticalStretchOrPressDeformation() {
        val moving = shape(.5f, 1f, optical = false)
        val still = shape(1f, optical = false)
        assertEquals(still.width, moving.width, .001f)
        assertEquals(still.height, moving.height, .001f)
        assertEquals(0f, moving.travel, .001f)
        assertEquals(0f, moving.press, .001f)
    }

    @Test fun invalidPagerValuesStayInsideTheRail() {
        assertEquals(shape(1f), shape(Float.NaN))
        assertEquals(shape(1f), shape(Float.POSITIVE_INFINITY))
        assertEquals(shape(0f), shape(-20f))
        assertEquals(shape(2f), shape(20f))
    }

    @Test fun geometryRemainsBoundedAcrossCompactAndLargeFontHeights() {
        for (width in listOf(144f, 240f, 420f)) for (height in listOf(48f, 72f, 140f)) {
            for (step in 0..20) {
                val shape = OpticalLensGeometry.calculate(width, height, 1f, step / 10f, 1, .8f, true)
                assertTrue(shape.left >= 0f && shape.right <= width)
                assertTrue(shape.top >= 0f && shape.bottom <= height)
                assertTrue(shape.radius > 0f && shape.radius <= minOf(shape.width, shape.height) / 2f + .001f)
            }
        }
    }
}
