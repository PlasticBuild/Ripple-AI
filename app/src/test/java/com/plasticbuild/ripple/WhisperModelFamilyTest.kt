package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class WhisperModelFamilyTest {
    @Test fun friendlyRowsAreUniqueAndPreserveTheOriginalTechnicalFamilies() {
        val families = WhisperModelCatalog.families
        assertEquals(listOf("Small", "Balanced", "Quality", "Advanced", "Turbo"), families.map { it.title })
        assertEquals(listOf("Whisper Tiny", "Whisper Base", "Whisper Small", "Whisper Medium", "Whisper Large-v3 Turbo"),
            families.map { it.technicalName })
        assertEquals(5, families.map { it.id }.toSet().size)
        assertEquals(WhisperModelCatalog.profiles.map { it.id }.toSet(),
            families.flatMap { listOf(it.englishProfileId, it.multilingualProfileId) }.toSet())
    }

    @Test fun eitherLanguageMenuContainsOneRowPerFamilyAndAllProfilesHaveALegitimateFamily() {
        for (mode in WhisperLanguageMode.entries) {
            val rows = WhisperModelCatalog.families.map { it.profile(mode) }
            assertEquals(5, rows.size)
            assertEquals(5, rows.map { it.id }.toSet().size)
            if (mode == WhisperLanguageMode.MULTILINGUAL) assertTrue(rows.none { it.englishOnly })
        }
        for (profile in WhisperModelCatalog.profiles) assertNotNull(WhisperModelCatalog.familyForProfile(profile.id))
        assertNull(WhisperModelCatalog.familyForProfile("../private"))
    }

    @Test fun turboReusesItsOfficialMultilingualWeightsForEitherRecognitionLanguage() {
        val turbo = WhisperModelCatalog.families.single { it.id == "large-v3-turbo" }
        assertSame(turbo.profile(WhisperLanguageMode.ENGLISH), turbo.profile(WhisperLanguageMode.MULTILINGUAL))
        assertFalse(turbo.profile(WhisperLanguageMode.ENGLISH).englishOnly)
        assertEquals("en", WhisperLanguageMode.ENGLISH.language)
        assertEquals("auto", WhisperLanguageMode.MULTILINGUAL.language)
        assertNull(WhisperLanguageMode.fromLanguage("fr"))
    }

    @Test fun higherCapacityFilesMatchPinnedOfficialMetadataAndKeepTheBundledDefault() {
        val expected = mapOf(
            "medium.en" to (539_225_533L to "76733e26ad8fe1c7a5bf7531a9d41917b2adc0f20f2e4f5531688a8c6cd88eb0"),
            "medium" to (539_212_467L to "19fea4b380c3a618ec4723c3eef2eb785ffba0d0538cf43f8f235e7b3b34220f"),
            "large-v3-turbo" to (574_041_195L to "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2"),
        )
        for ((id, metadata) in expected) {
            val profile = requireNotNull(WhisperModelCatalog.profile(id))
            assertEquals(metadata.first, profile.bytes)
            assertEquals(metadata.second, profile.sha256)
            assertEquals("Q5_0", profile.quantization)
            assertFalse(profile.bundled)
            // Conservative admission policy, not a measurement of Android peak memory.
            assertEquals(3072L * 1024L * 1024L, profile.minimumAvailableMemory)
        }
        assertEquals("tiny.en", WhisperModelCatalog.DEFAULT_ID)
        assertEquals(WhisperModelCatalog.DEFAULT_ID, WhisperModelCatalog.bundled.id)
    }
}
