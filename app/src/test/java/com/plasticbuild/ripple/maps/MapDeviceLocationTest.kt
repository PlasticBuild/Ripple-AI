package com.plasticbuild.ripple.maps

import org.junit.Assert.*
import org.junit.Test

class MapDeviceLocationTest {
    @Test fun picksOnlyEnabledForegroundProviders() {
        assertNull(MapDeviceLocation.chooseProvider(emptyList()))
        assertNull(MapDeviceLocation.chooseProvider(listOf("passive")))
        assertEquals("gps", MapDeviceLocation.chooseProvider(listOf("gps")))
        assertEquals("network", MapDeviceLocation.chooseProvider(listOf("gps", "network")))
        assertEquals("fused", MapDeviceLocation.chooseProvider(listOf("gps", "fused", "network")))
    }

    @Test fun invalidFixNeverMovesTheMap() {
        assertTrue(MapDeviceLocation.valid(41.0, 29.0))
        assertTrue(MapDeviceLocation.valid(0.0, 0.0))
        assertFalse(MapDeviceLocation.valid(Double.NaN, 1.0))
        assertFalse(MapDeviceLocation.valid(1.0, Double.POSITIVE_INFINITY))
        assertFalse(MapDeviceLocation.valid(90.1, 0.0))
        assertFalse(MapDeviceLocation.valid(0.0, -180.1))
    }
}
