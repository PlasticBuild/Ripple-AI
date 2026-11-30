package com.plasticbuild.ripple

import android.graphics.Color
import androidx.core.graphics.ColorUtils

/** Shared custom tonal roles for Compose, native glass and maps; no wallpaper reads or palette cache. */
object AppearanceColors {
    @JvmStatic fun primary(seed: Int, dark: Boolean): Int = readableAccent(seed, dark)
    @JvmStatic fun secondary(seed: Int, dark: Boolean): Int = readableAccent(
        ColorUtils.blendARGB(seed, if (dark) 0xffa7b0b9.toInt() else 0xff606970.toInt(), .45f), dark)
    @JvmStatic fun tertiary(seed: Int, dark: Boolean): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(seed, hsv)
        hsv[0] = (hsv[0] + 38f) % 360f
        return readableAccent(Color.HSVToColor(hsv), dark)
    }
    @JvmStatic fun surface(seed: Int, dark: Boolean): Int = ColorUtils.blendARGB(
        if (dark) 0xff17232e.toInt() else 0xfff3faff.toInt(), seed, if (dark) .035f else .025f)
    @JvmStatic fun secondarySurface(seed: Int, dark: Boolean): Int = ColorUtils.blendARGB(
        if (dark) 0xff292d30.toInt() else 0xffebe6de.toInt(), seed, .045f)
    @JvmStatic fun outline(seed: Int, dark: Boolean): Int = ColorUtils.blendARGB(
        if (dark) 0xff606563.toInt() else 0xffb6b0a6.toInt(), primary(seed, dark), .16f)
    @JvmStatic fun onAccent(accent: Int): Int = if (ColorUtils.calculateContrast(Color.WHITE, accent) >=
        ColorUtils.calculateContrast(Color.BLACK, accent)) Color.WHITE else Color.BLACK

    private fun readableAccent(seed: Int, dark: Boolean): Int {
        val opaque = seed or 0xff000000.toInt()
        val target = if (dark) Color.WHITE else Color.BLACK
        val backing = if (dark) Color.BLACK else Color.WHITE
        val initial = if (dark) ColorUtils.blendARGB(opaque, target, .42f) else opaque
        for (step in 0..20) {
            val candidate = ColorUtils.blendARGB(initial, target, step / 20f)
            if (ColorUtils.calculateContrast(candidate, backing) >= 4.5) return candidate
        }
        return target
    }
}
