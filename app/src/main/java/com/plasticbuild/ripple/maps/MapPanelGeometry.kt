/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import kotlin.math.roundToInt

/** Pixel bounds only; this never changes geographic coordinates, camera state or style. */
internal data class MapPanelGeometry(val sideBySide: Boolean, val controlsWidth: Int, val controlsMaxHeight: Int) {
    companion object {
        fun forWindow(width: Int, height: Int, density: Float): MapPanelGeometry {
            require(width >= 0 && height >= 0 && density.isFinite() && density > 0f)
            val sideBySide = width / density >= 600f && width > height
            return if (sideBySide) {
                val minPanel = (240f * density).roundToInt()
                val maxPanel = minOf((360f * density).roundToInt(), width / 2)
                MapPanelGeometry(true, (width * .38f).roundToInt().coerceIn(minPanel, maxPanel), height)
            } else MapPanelGeometry(false, width, height / 2)
        }
    }
}
