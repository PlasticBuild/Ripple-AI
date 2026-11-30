package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LocalWarmMemoryAdmissionTest {
    private val text get() = LocalModelCatalog.qwen35Text
    private val mib = 1024L * 1024L
    private fun resources(bytes: Long? = 3000L * mib, low: Boolean = false, thermal: Int = 0) =
        LocalDeviceResources(bytes, low, true, 100, false, thermal, true)

    @Test fun coldTextPacksKeepTheirWholeEstimateWithoutAResidentWitness() {
        for (profile in LocalModelCatalog.profiles.filter { !it.supportsImages }) {
            val minimum = requireNotNull(profile.minimumMemoryMiB) * mib
            assertFalse(LocalTextModelAdmission.evaluate(profile, LocalModelTask.CHAT, resources(minimum - 1)).accepted)
            assertTrue(LocalTextModelAdmission.evaluate(profile, LocalModelTask.CHAT, resources(minimum)).accepted)
            assertFalse(LocalTextModelAdmission.evaluate(profile, LocalModelTask.CHAT, resources(minimum)).sameModel)
        }
    }

    @Test fun exactWarmQwenStillNeedsItsEstimatedWorkspaceAndFreeMemoryFloor() {
        val reserve = 5600L * mib - 3443763168L
        val allowed = LocalTextModelAdmission.evaluate(text, LocalModelTask.CHAT, resources(reserve), true)
        assertTrue(allowed.accepted); assertTrue(allowed.sameModel)
        assertEquals(reserve, allowed.requiredBytes)
        assertFalse(LocalTextModelAdmission.evaluate(text, LocalModelTask.CHAT, resources(reserve - 1), true).accepted)
        assertFalse(LocalTextModelAdmission.evaluate(text, LocalModelTask.CHAT, resources(512L * mib - 1), true).accepted)
        assertFalse(LocalTextModelAdmission.evaluate(text, LocalModelTask.CHAT, resources(reserve), false).accepted)
        for (profile in LocalModelCatalog.profiles.filter { !it.supportsImages }) {
            assertTrue(requireNotNull(LocalTextModelAdmission.evaluate(profile, LocalModelTask.CHAT,
                resources(Long.MAX_VALUE), true).requiredBytes) >= 512L * mib)
        }
    }

    @Test fun arbitraryProfileFileSizesCannotClaimCatalogResidencyCredit() {
        val spoof = LocalModelProfile(text.id, text.title, "", "", text.revision, text.directoryName,
            listOf(LocalModelFile("fake.gguf", Long.MAX_VALUE, "", "https://example.invalid/fake")), text.modelName,
            minimumMemoryMiB = 5600, supportsImages = false, automaticEligible = false)
        val decision = LocalTextModelAdmission.evaluate(spoof, LocalModelTask.CHAT, resources(), true)
        assertFalse(decision.accepted); assertFalse(decision.sameModel)
        assertEquals(5600L * mib, decision.requiredBytes)
    }

    @Test fun warmWeightsCannotBypassHeatPressurePhotosOrUnknownMemory() {
        fun decision(task: LocalModelTask = LocalModelTask.CHAT, available: Long? = 6000L * mib,
            low: Boolean = false, thermal: Int = 0) = LocalTextModelAdmission.evaluate(text, task, resources(available, low, thermal), true)
        assertEquals(LocalTextModelAdmission.Reason.TEXT_REQUIRED, decision(task = LocalModelTask.VISION).reason)
        assertEquals(LocalTextModelAdmission.Reason.LOW_MEMORY, decision(low = true).reason)
        assertEquals(LocalTextModelAdmission.Reason.HOT, decision(thermal = 3).reason)
        assertEquals(LocalTextModelAdmission.Reason.UNKNOWN_MEMORY, decision(available = null).reason)
        assertEquals(LocalTextModelAdmission.Reason.UNKNOWN_MEMORY, decision(available = 0).reason)
        val unknown = LocalModelProfile("unestimated", "", "", "", "r", "r", emptyList(), "", supportsImages = false)
        assertEquals(LocalTextModelAdmission.Reason.UNKNOWN_ESTIMATE,
            LocalTextModelAdmission.evaluate(unknown, LocalModelTask.CHAT, resources(), true).reason)
    }

    @Test fun refusalNamesTheActualCriterionAndNumericReserveWithoutPaths() {
        val decision = LocalTextModelAdmission.evaluate(text, LocalModelTask.CHAT, resources(2000L * mib), true)
        assertEquals(LocalTextModelAdmission.Reason.INSUFFICIENT_MEMORY, decision.reason)
        assertTrue(decision.message().contains("available 2000 MiB"))
        assertTrue(decision.message().contains("same-model warm reserve 2316 MiB"))
        assertFalse(decision.message().contains(text.files.single().name))
        assertTrue(LocalTextModelAdmission.evaluate(text, LocalModelTask.CHAT,
            resources(6000L * mib, thermal = 3), true).message().startsWith("The phone is too hot"))
    }

    @Test fun manualReuseNeverMakesOptionalTextEligibleForAutomaticOrFusion() {
        assertFalse(text.automaticEligible)
        assertNull(LocalFusionPolicy.choose(setOf(text.id), LocalModelTask.CHAT, resources(6000L * mib)))
        assertFalse(LocalModelCatalog.requiredFusionIds.contains(text.id))
    }
}
