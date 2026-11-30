package com.plasticbuild.ripple.maps

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class MapCoordinateDisplayTest {
    @Test fun binaryFractionArtifactIsRenderedAsExactlySixDecimals() {
        assertEquals("38.544906, -121.740516", MapCoordinateDisplay.format(38.544906499999996, -121.7405155))
        assertEquals("0.000000, 180.000000", MapCoordinateDisplay.format(0.0, 180.0))
    }

    @Test fun coordinateDecimalSeparatorDoesNotDependOnPhoneLocale() {
        val original = Locale.getDefault()
        try {
            for (locale in listOf(Locale.GERMANY, Locale.FRANCE, Locale.forLanguageTag("tr"), Locale.forLanguageTag("ar"))) {
                Locale.setDefault(locale)
                assertEquals("41.123457, 29.987654", MapCoordinateDisplay.format(41.123456789, 29.987654321))
            }
        } finally { Locale.setDefault(original) }
    }
}
