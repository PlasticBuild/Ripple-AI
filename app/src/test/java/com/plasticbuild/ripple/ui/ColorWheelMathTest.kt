package com.plasticbuild.ripple.ui

import org.junit.Assert.*
import org.junit.Test

class ColorWheelMathTest {
    @Test fun existingOpaqueColorsRoundTripWithoutChangingAnyChannel() {
        val colors = intArrayOf(0xff000000.toInt(), 0xffffffff.toInt(), 0xff808080.toInt(),
            0xff2d6586.toInt(), 0xff2782c5.toInt(), 0xff008577.toInt(), 0xff507b32.toInt(),
            0xff7958ba.toInt(), 0xffb94c78.toInt(), 0xffbf6633.toInt(), 0xff997518.toInt())
        for (color in colors) assertEquals(color, WheelColor.fromArgb(color).toArgb())
        // Cover non-palette colors across all RGB channels, including sector boundaries.
        for (r in 0..255 step 17) for (g in 0..255 step 17) for (b in 0..255 step 17) {
            val color = 0xff000000.toInt() or (r shl 16) or (g shl 8) or b
            assertEquals(color, WheelColor.fromArgb(color).toArgb())
        }
    }

    @Test fun cardinalWheelPositionsMatchRenderedSweepAndClampToRim() {
        val current = WheelColor(210f, .5f, .75f)
        val right = ColorWheelMath.atPoint(110f, 10f, 10f, 10f, 100f, current)!!
        val down = ColorWheelMath.atPoint(10f, 110f, 10f, 10f, 100f, current)!!
        val left = ColorWheelMath.atPoint(-90f, 10f, 10f, 10f, 100f, current)!!
        val up = ColorWheelMath.atPoint(10f, -90f, 10f, 10f, 100f, current)!!
        assertEquals(0f, right.hue, .0001f)
        assertEquals(90f, down.hue, .0001f)
        assertEquals(180f, left.hue, .0001f)
        assertEquals(270f, up.hue, .0001f)
        assertEquals(1f, ColorWheelMath.atPoint(500f, 10f, 10f, 10f, 100f, current)!!.saturation, 0f)
        assertEquals(.75f, right.brightness, 0f)
    }

    @Test fun achromaticSelectionRetainsHueAndAllowsBrightnessToRecoverColor() {
        val current = WheelColor(210f, .75f, 0f)
        assertEquals(0xff000000.toInt(), current.toArgb())
        assertEquals(0xff205080.toInt(), current.copy(brightness = .5f).toArgb())
        val center = ColorWheelMath.atPoint(10f, 10f, 10f, 10f, 100f, current)!!
        assertEquals(210f, center.hue, 0f)
        assertEquals(0f, center.saturation, 0f)
        assertEquals(355f, current.withHue(-5f).hue, 0f)
        assertEquals(5f, current.withHue(365f).hue, 0f)
    }

    @Test fun unavailableOrNonfiniteGeometryDoesNotEmitColor() {
        val current = WheelColor(0f, 1f, 1f)
        assertNull(ColorWheelMath.atPoint(0f, 0f, 0f, 0f, 0f, current))
        assertNull(ColorWheelMath.atPoint(Float.NaN, 0f, 0f, 0f, 100f, current))
        assertNull(ColorWheelMath.atPoint(0f, 0f, Float.POSITIVE_INFINITY, 0f, 100f, current))
        assertNull(ColorWheelMath.atPoint(0f, 0f, 0f, 0f, Float.NaN, current))
    }
}
