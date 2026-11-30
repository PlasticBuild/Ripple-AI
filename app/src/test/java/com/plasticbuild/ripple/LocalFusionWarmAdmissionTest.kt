package com.plasticbuild.ripple

import android.os.PowerManager
import org.junit.Assert.*
import org.junit.Test

class LocalFusionWarmAdmissionTest {
    private val mib = 1024L * 1024L
    private val installed = setOf("qwen35_2b_q4", "max_quality", "ultra_quality")
    private fun resources(bytes: Long? = 3000L * mib, thermal: Int = 0) = LocalDeviceResources(
        bytes, false, true, 100, false, thermal, true)

    @Test fun exact4bChatReuseRetainsRuntimeAndProjectorReserveWithoutCreditingEither() {
        val profile = LocalModelCatalog.maxQuality
        val cold = 5600L * mib
        val expected = cold - profile.files.first().size
        assertTrue(expected > 1024L * mib)
        assertEquals(cold, LocalFusionPolicy.requiredBytes(profile.id, LocalModelTask.CHAT))
        assertEquals(expected, LocalFusionPolicy.requiredBytes(profile.id, LocalModelTask.CHAT, profile.id))
        assertNull(LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, resources(), profile.id))
        assertEquals(profile.id, LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, resources(), profile.id,
            verifiedResidentProfileId = profile.id)?.profileId)
        assertTrue(expected > cold - profile.totalBytes)
    }

    @Test fun theWarmReserveBoundaryIsExactAndItsRefusalNamesTheActualReserve() {
        val profile = LocalModelCatalog.maxQuality
        val reserve = requireNotNull(LocalFusionPolicy.requiredBytes(profile.id, LocalModelTask.CHAT, profile.id))
        assertEquals(profile.id, LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, resources(reserve), profile.id,
            verifiedResidentProfileId = profile.id)?.profileId)
        assertNull(LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, resources(reserve - 1), profile.id,
            verifiedResidentProfileId = profile.id))
        val rejection = LocalFusionPolicy.rejection(installed, resources(reserve - 1), LocalModelTask.CHAT, profile.id)
        assertEquals(reserve, rejection.requiredBytes)
        assertTrue(rejection.sameModelWarm)
        assertTrue(rejection.message().contains("same-model warm requirement"))
    }

    @Test fun otherModelsUnknownIdentitiesAndEveryNonChatTaskKeepTheirOriginalColdBudgets() {
        for (task in LocalModelTask.entries.filter { it != LocalModelTask.CHAT }) {
            assertEquals((if (task == LocalModelTask.VISION) 10240L else 5600L) * mib,
                LocalFusionPolicy.requiredBytes("max_quality", task, "max_quality"))
            assertNull(LocalFusionPolicy.choose(installed, task, resources(), "max_quality",
                verifiedResidentProfileId = "max_quality"))
        }
        assertEquals(5600L * mib, LocalFusionPolicy.requiredBytes("max_quality", LocalModelTask.CHAT, "high_quality"))
        assertNull(LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, resources(), "max_quality",
            verifiedResidentProfileId = "unrecognized"))
        assertNull(LocalFusionPolicy.requiredBytes("unrecognized", LocalModelTask.CHAT, "unrecognized"))
    }

    @Test fun warmReuseCannotOverrideSevereHeatCriticalRamOrUnknownRamForLargePacks() {
        for (state in listOf(resources(6000L * mib, PowerManager.THERMAL_STATUS_SEVERE), resources(511L * mib), resources(null))) {
            assertNull(LocalFusionPolicy.choose(installed, LocalModelTask.CHAT, state, "max_quality",
                verifiedResidentProfileId = "max_quality"))
        }
    }

    @Test fun theWarmReserveNeverExceedsTheColdBudgetForTheSmallestPack() {
        val profile = LocalModelCatalog.quality
        val cold = 1600L * mib
        val warm = cold - profile.files.first().size
        assertTrue(warm in 1024L * mib..cold)
        assertEquals(cold, LocalFusionPolicy.requiredBytes("quality", LocalModelTask.CHAT))
        assertEquals(warm, LocalFusionPolicy.requiredBytes("quality", LocalModelTask.CHAT, "quality"))
        assertEquals("quality", LocalFusionPolicy.choose(setOf("quality"), LocalModelTask.CHAT, resources(warm),
            verifiedResidentProfileId = "quality")?.profileId)
    }
}
