/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import java.util.Locale

/** Human-readable coordinates only; never use this rounded text to update a pin or intent. */
internal object MapCoordinateDisplay {
    fun format(latitude: Double, longitude: Double): String =
        String.format(Locale.ROOT, "%.6f, %.6f", latitude, longitude)
}
