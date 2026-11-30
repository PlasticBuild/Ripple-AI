/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import android.content.Context
import android.graphics.Color
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import com.plasticbuild.ripple.ui.theme.rippleColorScheme
import com.plasticbuild.ripple.ThemeSupport

/** Opaque geographic roles, independent of wallpaper contrast for translucent app panels. */
internal data class RippleMapPalette(
    val dark: Boolean,
    val land: Int,
    val landuse: Int,
    val water: Int,
    val vegetation: Int,
    val road: Int,
    val majorRoad: Int,
    val casing: Int,
    val building: Int,
    val outline: Int,
    val ink: Int,
) {
    companion object {
        fun from(context: Context): RippleMapPalette {
            val dark = ThemeSupport.isDark(context)
            val colors = rippleColorScheme(context, dark)
            return from(colors, dark)
        }

        internal fun from(colors: ColorScheme, dark: Boolean): RippleMapPalette {
            val land = ColorUtils.setAlphaComponent(colors.surface.toArgb(), 255)
            val ink = if (ColorUtils.calculateContrast(Color.WHITE, land) >= ColorUtils.calculateContrast(Color.BLACK, land)) Color.WHITE else Color.BLACK
            fun mix(color: Int, amount: Float) = ColorUtils.blendARGB(land, ColorUtils.setAlphaComponent(color, 255), amount)
            val primary = colors.primary.toArgb()
            // Separate tones preserve the feature hierarchy even with low-chroma phone palettes.
            return RippleMapPalette(dark, land, mix(ink, .055f),
                mix(colors.secondary.toArgb(), if (dark) .22f else .30f),
                mix(colors.tertiary.toArgb(), if (dark) .14f else .20f),
                mix(ink, if (dark) .27f else .20f),
                ColorUtils.blendARGB(mix(ink, if (dark) .35f else .27f), primary, .14f),
                mix(ink, .075f), mix(ink, .11f), mix(ink, .34f), ink)
        }
    }
}
