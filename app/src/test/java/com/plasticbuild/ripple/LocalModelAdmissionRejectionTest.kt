package com.plasticbuild.ripple

import android.os.PowerManager
import org.junit.Assert.*
import org.junit.Test

class LocalModelAdmissionRejectionTest {
    private val mib = 1024L * 1024L
    private fun resources(availableMiB: Long? = 900, thermal: Int = 0) = LocalDeviceResources(
        availableMiB?.times(mib), false, true, 100, false, thermal, true)

    @Test fun memoryErrorUsesTheSmallestActuallyInstalledColdRequirement() {
        val installed = setOf("qwen35_2b_q4", "max_quality")
        val state = resources(3900)
        assertNull(LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, state))
        val rejection = LocalFusionPolicy.rejection(installed, state)
        assertEquals(LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY, rejection.reason)
        assertEquals(4000L * mib, rejection.requiredBytes)
        assertEquals(3900L * mib, rejection.availableBytes)
        assertEquals(2, rejection.installedPacks)
        assertTrue(rejection.message().contains("available 3900 MiB; smallest cold-load requirement 4000 MiB"))
        assertFalse(rejection.message().contains("cool"))
        assertFalse(rejection.message().contains("qwen35_2b_q4"))
    }

    @Test fun heatIsClaimedOnlyForTheSameSevereThermalSnapshot() {
        val installed = setOf("quality")
        val hot = resources(6000, PowerManager.THERMAL_STATUS_SEVERE)
        assertNull(LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, hot))
        val rejection = LocalFusionPolicy.rejection(installed, hot)
        assertEquals(LocalModelAdmissionRejection.Reason.SEVERE_HEAT, rejection.reason)
        assertEquals(PowerManager.THERMAL_STATUS_SEVERE, rejection.thermalStatus)
        assertTrue(rejection.message().contains("thermal status 3"))
    }

    @Test fun unknownRamAndAbsentEligiblePacksAreNotCalledInsufficientMemory() {
        val state = resources(null)
        assertNull(LocalFusionPolicy.choose(setOf("max_quality"), LocalModelTask.CHAT, state))
        assertEquals(LocalModelAdmissionRejection.Reason.UNKNOWN_MEMORY,
            LocalFusionPolicy.rejection(setOf("max_quality"), state).reason)
        assertEquals(LocalModelAdmissionRejection.Reason.NO_ELIGIBLE_PACKS,
            LocalFusionPolicy.rejection(setOf("unrecognized"), resources()).reason)
    }
}
