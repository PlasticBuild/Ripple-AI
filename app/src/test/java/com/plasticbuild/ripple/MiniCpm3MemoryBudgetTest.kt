package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class MiniCpm3MemoryBudgetTest {
    @Test fun expandedMlaKvAndEagerScratchAreIncludedInManualEstimate() {
        assertEquals(1_587_200L, MiniCpm3MemoryBudget.kvBytesPerToken)
        assertEquals(1_625_292_800L, MiniCpm3MemoryBudget.kvBytes)
        assertEquals(167_772_160L, MiniCpm3MemoryBudget.attentionScratchBytes)
        assertEquals(6114L, MiniCpm3MemoryBudget.minimumMiB)
        assertEquals(1024L, MiniCpm3MemoryBudget.contextTokens)
    }

    @Test fun miniAdmissionRequiresKnownFullBudgetAndNeverAcceptsPhotosThermalOrLowMemory() {
        val profile = OptionalTextModelCatalog.profiles.single { it.id == "text_minicpm3_4b_q4" }
        val required = MiniCpm3MemoryBudget.minimumMiB * 1024L * 1024L
        fun resources(bytes: Long?) = LocalDeviceResources(bytes, false, true, 100, false, 0, true)
        assertEquals(MiniCpm3MemoryBudget.minimumMiB, profile.minimumMemoryMiB)
        assertFalse(LocalTextModelAdmission.accepts(profile, LocalModelTask.CHAT, resources(null)))
        assertFalse(LocalTextModelAdmission.accepts(profile, LocalModelTask.CHAT, resources(required - 1)))
        assertTrue(LocalTextModelAdmission.accepts(profile, LocalModelTask.CHAT, resources(required)))
        assertFalse(LocalTextModelAdmission.accepts(profile, LocalModelTask.VISION, resources(Long.MAX_VALUE)))
        assertFalse(LocalTextModelAdmission.accepts(profile, LocalModelTask.CHAT, resources(Long.MAX_VALUE).copy(lowMemory = true)))
        assertFalse(LocalTextModelAdmission.accepts(profile, LocalModelTask.CHAT, resources(Long.MAX_VALUE).copy(thermalStatus = 3)))
        assertFalse(profile.automaticEligible)
        assertFalse(profile.supportsImages)
    }
}
