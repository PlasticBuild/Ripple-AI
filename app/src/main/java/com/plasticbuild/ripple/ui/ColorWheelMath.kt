package com.plasticbuild.ripple.ui

import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Opaque HSV colors; independent of display density, Android state and preferences. */
internal data class WheelColor(val hue: Float, val saturation: Float, val brightness: Float) {
    init {
        require(hue.isFinite() && hue >= 0f && hue < 360f)
        require(saturation.isFinite() && saturation in 0f..1f)
        require(brightness.isFinite() && brightness in 0f..1f)
    }

    fun toArgb(): Int {
        val chroma = brightness * saturation
        val sector = hue / 60f
        val second = chroma * (1f - kotlin.math.abs(sector % 2f - 1f))
        val (red, green, blue) = when (sector.toInt()) {
            0 -> Triple(chroma, second, 0f)
            1 -> Triple(second, chroma, 0f)
            2 -> Triple(0f, chroma, second)
            3 -> Triple(0f, second, chroma)
            4 -> Triple(second, 0f, chroma)
            else -> Triple(chroma, 0f, second)
        }
        val minimum = brightness - chroma
        fun channel(value: Float) = ((value + minimum) * 255f).roundToInt().coerceIn(0, 255)
        return (0xff000000.toInt() or (channel(red) shl 16) or (channel(green) shl 8) or channel(blue))
    }

    fun withHue(value: Float) = copy(hue = ((value % 360f) + 360f) % 360f)

    companion object {
        fun fromArgb(color: Int): WheelColor {
            val red = ((color ushr 16) and 255) / 255f
            val green = ((color ushr 8) and 255) / 255f
            val blue = (color and 255) / 255f
            val maximum = maxOf(red, green, blue)
            val minimum = minOf(red, green, blue)
            val chroma = maximum - minimum
            val sector = when {
                chroma == 0f -> 0f
                maximum == red -> (green - blue) / chroma
                maximum == green -> (blue - red) / chroma + 2f
                else -> (red - green) / chroma + 4f
            }
            return WheelColor(((sector * 60f) + 360f) % 360f,
                if (maximum == 0f) 0f else chroma / maximum, maximum)
        }
    }
}

internal object ColorWheelMath {
    /** Right = red, down = yellow/green; dragging beyond the rim clamps saturation. */
    fun atPoint(x: Float, y: Float, centerX: Float, centerY: Float, radius: Float,
        current: WheelColor): WheelColor? {
        if (!x.isFinite() || !y.isFinite() || !centerX.isFinite() || !centerY.isFinite() ||
            !radius.isFinite() || radius <= 0f) return null
        val dx = x - centerX
        val dy = y - centerY
        val distance = hypot(dx, dy)
        if (!distance.isFinite()) return null
        val hue = if (distance == 0f) current.hue else
            ((Math.toDegrees(atan2(dy, dx).toDouble()).toFloat() + 360f) % 360f)
        return current.copy(hue = hue, saturation = (distance / radius).coerceIn(0f, 1f))
    }
}
