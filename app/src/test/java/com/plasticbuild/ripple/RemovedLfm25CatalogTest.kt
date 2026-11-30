package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

/** Build 73: the LFM2.5 packs are storage-only tombstones; LFM3-VL-2B and Qwen3.5-2B replace them. */
class RemovedLfm25CatalogTest {
    @Test fun retiredPacksKeepExactPinnedIdentitiesForStorageAccounting() {
        val balanced = LocalModelCatalog.balanced
        assertEquals("balanced", balanced.id)
        assertEquals("Fast", balanced.title)
        assertEquals("1abed04b6fe71314d8c446a1371c03d7c332266d", balanced.revision)
        assertEquals("balanced-1abed04b6fe71314d8c446a1371c03d7c332266d", balanced.directoryName)
        assertEquals(listOf("LFM2.5-VL-450M-Q8_0.gguf", "mmproj-LFM2.5-VL-450m-Q8_0.gguf"), balanced.files.map { it.name })
        assertEquals(listOf(379219104L, 102815168L), balanced.files.map { it.size })
        assertEquals(listOf(
            "263aca93039e22140d55e046831c700c796affa8143d7638581c488a30c712bc",
            "ebfc428baa37efad8bae93864f914b2634a09009f91ad59f974fe1a1565d8561"), balanced.files.map { it.sha256 })
        val highQuality = LocalModelCatalog.highQuality
        assertEquals("high_quality", highQuality.id)
        assertEquals("Quality", highQuality.title)
        assertEquals("6f730e9a2c454e8af9adc29db58e638e01e5957f", highQuality.revision)
        assertEquals("high-quality-6f730e9a2c454e8af9adc29db58e638e01e5957f", highQuality.directoryName)
        assertEquals(listOf("LFM2.5-VL-3B-Q4_K_M.gguf", "mmproj-LFM2.5-VL-3B-Q8_0.gguf"), highQuality.files.map { it.name })
        assertEquals(listOf(1674455072L, 583109984L), highQuality.files.map { it.size })
        assertEquals(listOf(
            "2436cf4bbac9a16e5dfc7799a140e583c2bc15958f4b24a391f8a8b10ecb8884",
            "ecbbe7097f696dba67172738d79c9f01132cdb6c0b457606315e268df3d67e64"), highQuality.files.map { it.sha256 })
    }

    @Test fun retiredPacksAreStorageOnlyAndNeverActiveAdmission() {
        for (old in listOf(LocalModelCatalog.balanced, LocalModelCatalog.highQuality)) {
            assertFalse(old in LocalModelCatalog.profiles)
            assertFalse(old in LocalModelManager.profiles)
            assertSame(old, LocalModelCatalog.storageProfile(old.id))
            assertTrue(old in LocalModelCatalog.storageProfiles)
            assertFalse(old in LocalModelCatalog.fusionCandidates)
            assertFalse(old.automaticEligible)
            assertNull(LocalModelCatalog.profileForTitle(old.title))
            assertThrows(IllegalArgumentException::class.java) { LocalModelCatalog.requireProfile(old.id) }
        }
    }

    @Test fun savedSelectionsMigrateToTheReplacementPacks() {
        assertEquals("lfm3_vl_2b_q4", LocalModelCatalog.migratedSelection("balanced"))
        assertEquals("qwen35_2b_q4", LocalModelCatalog.migratedSelection("high_quality"))
        assertEquals("quality", LocalModelCatalog.migratedSelection("fast"))
        assertEquals("quality", LocalModelCatalog.migratedSelection("quality"))
        assertEquals("text_mistral03_7b_q3kl", LocalModelCatalog.migratedSelection("text_mistral03_7b_q8"))
        assertEquals("text_orcamini3_7b_q3km", LocalModelCatalog.migratedSelection("text_orcamini3_7b_q5"))
        assertEquals("text_mistral03_7b_q3kl", LocalModelCatalog.migratedSelection("text_mistral03_7b_q4"))
        assertEquals("text_orcamini3_7b_q3km", LocalModelCatalog.migratedSelection("text_orcamini3_7b_q4"))
        assertNull(LocalModelCatalog.migratedSelection(null))
        // Migration targets are live, automatic-eligible vision packs.
        for (id in listOf("lfm3_vl_2b_q4", "qwen35_2b_q4")) {
            val target = LocalModelCatalog.requireProfile(id)
            assertTrue(target.automaticEligible)
            assertTrue(target.supportsImages)
            assertFalse(target.developerOnly)
            assertTrue(LocalModelCatalog.ordinaryChoice(target))
        }
    }

    @Test fun standardBundleAndSmallestMoveToTheReplacements() {
        assertSame(LocalModelCatalog.quality, LocalModelCatalog.smallestProfile)
        assertEquals(listOf("quality", "bonsai2_4b_q2"), LocalModelCatalog.standardProfiles.map { it.id })
        assertEquals(setOf("quality", "bonsai2_4b_q2"), LocalModelCatalog.requiredFusionIds)
        assertEquals(listOf("quality", "bonsai2_4b_q2", "max_quality", "ultra_quality", "lfm3_vl_2b_q4",
            "qwen35_2b_q4", "lfm3_vl_2b_q8"), LocalModelCatalog.fusionCandidates.map { it.id })
    }
}
