package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class SearchLocalPreloadPolicyTest {
    private val healthy = LocalDeviceResources(3L * 1024 * 1024 * 1024, false, false, 80, false, 0, true)
    @Test fun preparationRequiresKnownHeadroomAndActiveUse() {
        assertTrue(SearchLocalPreloadPolicy.permits(healthy))
        assertFalse(SearchLocalPreloadPolicy.permits(healthy.copy(availableBytes = null)))
        assertFalse(SearchLocalPreloadPolicy.permits(healthy.copy(availableBytes = 1024L * 1024 * 1024)))
        assertFalse(SearchLocalPreloadPolicy.permits(healthy.copy(lowMemory = true)))
        assertFalse(SearchLocalPreloadPolicy.permits(healthy.copy(interactive = false)))
    }
    @Test fun heatPowerSavingAndLowBatterySkipOptionalInference() {
        assertFalse(SearchLocalPreloadPolicy.permits(healthy.copy(thermalStatus = 2)))
        assertFalse(SearchLocalPreloadPolicy.permits(healthy.copy(powerSave = true)))
        assertFalse(SearchLocalPreloadPolicy.permits(healthy.copy(batteryPercent = 20)))
        assertFalse(SearchLocalPreloadPolicy.permits(healthy.copy(batteryPercent = null)))
        assertTrue(SearchLocalPreloadPolicy.permits(healthy.copy(batteryPercent = 10, charging = true)))
    }
}
