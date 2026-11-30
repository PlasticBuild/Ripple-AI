package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

/** Build 60 items 9, 17 and 18: ordinary model choices, Local AI default readiness and two-pack Fusion. */
class Build60ModelChoicesTest {
    private val mib = 1024L * 1024L
    private val healthy = LocalDeviceResources(6_000 * mib, false, false, 80, false, 0, true)
    private val vision = setOf("quality", "lfm3_vl_2b_q4", "qwen35_2b_q4", "max_quality", "ultra_quality", "bonsai2_4b_q2",
        "lfm3_vl_2b_q8")

    @Test fun fusionCandidatesAreExactlyTheChatAndPhotoPacks() {
        assertEquals(vision, LocalModelCatalog.fusionCandidates.map { it.id }.toSet())
        assertTrue(LocalModelCatalog.fusionCandidates.all { it.supportsImages && it.automaticEligible && !it.developerOnly })
        assertFalse(LiteRtNpuPolicy.PROFILE_ID in LocalModelCatalog.fusionCandidates.map { it.id })
        assertEquals(2, LocalModelCatalog.MIN_FUSION_MODELS)
    }

    @Test fun anyTwoChatAndPhotoPacksMakeFusionReadyAndOtherPacksNeverCount() {
        val ids = vision.toList()
        for (i in ids.indices) for (j in i + 1 until ids.size) {
            val pair = setOf(ids[i], ids[j])
            assertTrue("$pair", LocalModelCatalog.fusionReady(pair))
            assertTrue("$pair", LocalModelReadiness(pair).usable("automatic", true))
            assertEquals(0, LocalModelReadiness(pair).fusionShortfall())
        }
        ids.forEach { assertFalse(LocalModelCatalog.fusionReady(setOf(it))) }
        assertFalse(LocalModelCatalog.fusionReady(emptySet()))
        val others = LocalModelCatalog.profiles.map { it.id }.filterNot { it in vision }.toSet()
        assertTrue(others.isNotEmpty())
        assertFalse("Text-only and NPU packs cannot make Fusion ready", LocalModelCatalog.fusionReady(others))
        assertFalse(LocalModelCatalog.fusionReady(others + "quality"))
        assertEquals(1, LocalModelReadiness(others + "quality").fusionShortfall())
        assertEquals(2, LocalModelReadiness().fusionShortfall())
    }

    @Test fun nonStandardPairsStillGetAFusionChoiceWhenMemoryIsKnown() {
        listOf(setOf("qwen35_2b_q4", "max_quality"), setOf("quality", "ultra_quality"), setOf("lfm3_vl_2b_q4", "max_quality")).forEach { pair ->
            val choice = LocalFusionPolicy.choose(pair, LocalModelTask.CHAT, healthy)
            assertNotNull("$pair", choice)
            assertTrue("$pair", choice!!.profileId in pair)
        }
    }

    @Test fun localDefaultIsOfferedWhenAnyBuiltInPackIsInstalled() {
        assertFalse(LocalModelReadiness().anyInstalled())
        assertFalse(LocalModelReadiness(setOf("custom_unverified")).anyInstalled())
        LocalModelCatalog.profiles.forEach { assertTrue(it.id, LocalModelReadiness(setOf(it.id)).anyInstalled()) }
    }

    @Test fun retiredTextPacksLeaveOrdinaryChoicesButStayRecognized() {
        val retired = OptionalTextModelCatalog.profiles + listOf(LocalModelCatalog.qwen35Text, LocalModelCatalog.qwen35Q4Text)
        assertTrue(retired.isNotEmpty())
        retired.forEach { pack ->
            assertTrue(LocalModelCatalog.retiredFromChoices(pack))
            assertFalse(LocalModelCatalog.ordinaryChoice(pack))
            assertSame(pack, LocalModelCatalog.requireProfile(pack.id))
            for (shown in listOf(false, true)) {
                assertFalse(OptionalModelSettings.visible(shown, pack.id).any { it.id == pack.id })
            }
        }
        assertFalse(LocalModelCatalog.ordinaryChoice(LocalModelCatalog.liteRtGemma4Sm8750))
    }

    @Test fun capableOptionalPacksAreExposedWhenOptionalPacksAreShown() {
        val choices = OptionalModelSettings.visible(true)
        assertEquals(vision, choices.map { it.id }.toSet())
        assertTrue(choices.all { it.supportsImages && !it.developerOnly })
        assertEquals(LocalModelCatalog.defaultModelIds.toSet(), OptionalModelSettings.visible(false).map { it.id }.toSet())
        // A saved hidden optional selection is preserved in the list rather than silently replaced.
        assertTrue(OptionalModelSettings.visible(false, "ultra_quality").any { it.id == "ultra_quality" })
    }

    @Test fun retiredPacksAreViableOnlyWhenExplicitlySavedAsTheManualChoice() {
        val retired = OptionalTextModelCatalog.profiles + listOf(LocalModelCatalog.qwen35Text, LocalModelCatalog.qwen35Q4Text)
        for (pack in retired) {
            val readiness = LocalModelReadiness(setOf(pack.id))
            assertTrue(pack.id, readiness.anyInstalled())
            assertFalse(pack.id, readiness.viableChoiceExists(null, false))
            assertFalse(pack.id, readiness.viableChoiceExists(LocalModelCatalog.smallestProfile.id, false))
            assertTrue(pack.id, readiness.viableChoiceExists(pack.id, pack.developerOnly))
            if (pack.developerOnly) assertFalse(pack.id, readiness.viableChoiceExists(pack.id, false))
            assertTrue(pack.id, readiness.usable(pack.id, false))
        }
    }
}
