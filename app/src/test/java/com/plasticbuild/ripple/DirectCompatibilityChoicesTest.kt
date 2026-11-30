package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

/** No downloads or settings writes; only the opt-in QA presentation is broader. */
class DirectCompatibilityChoicesTest {
    private val installed = LocalModelReadiness(LocalModelCatalog.profiles.map { it.id }.toSet())

    @Test fun ordinaryChoicesAndDownloadCatalogRemainTheSameSevenVisionPacks() {
        val expected = setOf("quality", "lfm3_vl_2b_q4", "qwen35_2b_q4", "max_quality", "ultra_quality",
            "bonsai2_4b_q2", "lfm3_vl_2b_q8")
        assertEquals(expected, OptionalModelSettings.chatChoices(true, installed).map { it.id }.toSet())
        assertEquals(expected, OptionalModelSettings.visible(true).map { it.id }.toSet())
    }
    @Test fun onlyExplicitManualDirectQaGets32ActuallyInstalledOriginalGgufs() {
        val rows = OptionalModelSettings.chatChoices(true, installed, directCompatibility = true)
        assertEquals(32, rows.size)
        assertTrue(rows.all { !it.developerOnly && it.files.all { file -> file.name.endsWith(".gguf") } })
        assertTrue(rows.any { it.id == "text_orcamini3_7b_q3km" })
        assertTrue(rows.any { it.id == "text_gemma4_e2b_q4" })
        assertEquals(listOf("quality", "max_quality", "ultra_quality"),
            OptionalModelSettings.chatChoices(false, installed, directCompatibility = true).map { it.id })
    }
    @Test fun fusionNullReadinessAndUninstalledRowsNeverAcquireCompatibilityAuthority() {
        assertTrue(OptionalModelSettings.chatChoices(true, null, directCompatibility = true).isEmpty())
        val fusion = OptionalModelSettings.chatChoices(true, installed, fusion = true, directCompatibility = true)
        assertEquals(7, fusion.size); assertTrue(fusion.all { it.supportsImages && it.automaticEligible })
        val only = LocalModelReadiness(setOf("text_orcamini3_7b_q3km"))
        assertEquals(listOf("text_orcamini3_7b_q3km"), OptionalModelSettings.chatChoices(true, only, directCompatibility = true).map { it.id })
        assertTrue(OptionalModelSettings.chatChoices(true, only).isEmpty())
    }
}
