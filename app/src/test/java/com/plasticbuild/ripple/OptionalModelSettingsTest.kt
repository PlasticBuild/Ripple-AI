package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OptionalModelSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun defaultIsHiddenOnEveryDeviceRegardlessOfTotalMemory() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        assertFalse(OptionalModelSettings.enabled(app))
        assertFalse(app.getSharedPreferences("circle_custom", 0).contains(OptionalModelSettings.KEY))
        OptionalModelSettings.setEnabled(app, true)
        assertTrue(OptionalModelSettings.enabled(app))
        OptionalModelSettings.setEnabled(app, false)
        assertFalse(OptionalModelSettings.enabled(app))
    }

    @Test fun explicitVisibilityOverrideRetainsSelectedOptionalPackAndAllCatalogPins() {
        val pins = LocalModelCatalog.storageProfiles.map { it.id to (it.revision to it.files.map { file -> file.sha256 }) }
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putString("local_ai_model_profile", "lfm3_vl_2b_q4").commit()
        OptionalModelSettings.setEnabled(app, false)
        assertFalse(OptionalModelSettings.enabled(app))
        assertEquals(LocalModelCatalog.defaultModelIds.toSet(), OptionalModelSettings.profiles(app).map { it.id }.toSet())
        assertEquals(LocalModelCatalog.defaultModelIds.toSet() + "lfm3_vl_2b_q4",
            OptionalModelSettings.profiles(app, "lfm3_vl_2b_q4").map { it.id }.toSet())
        assertEquals("lfm3_vl_2b_q4", LocalModelManager.selectedProfile(app).id)
        assertFalse(LocalModelManager.automatic(app))
        OptionalModelSettings.setEnabled(app, true)
        assertTrue(OptionalModelSettings.enabled(app))
        // Removed LiteRT bytes remain storage-only; ordinary choices never admit that tombstone.
        // Since Build 60 every ordinary choice supports both chat and photos; retired text packs stay manageable.
        val choices = OptionalModelSettings.profiles(app)
        assertEquals(setOf("quality", "lfm3_vl_2b_q4", "qwen35_2b_q4", "max_quality", "ultra_quality",
            "bonsai2_4b_q2", "lfm3_vl_2b_q8"), choices.map { it.id }.toSet())
        assertTrue(choices.all { it.supportsImages && !it.developerOnly })
        val retired = LocalModelCatalog.liteRtGemma4Sm8750
        assertSame(retired, LocalModelCatalog.storageProfile(retired.id))
        assertEquals(setOf(retired.id, "text_orcamini3_7b_q5", "text_orcamini3_7b_q4",
            "text_mistral03_7b_q8", "text_mistral03_7b_q4"),
            LocalModelCatalog.storageProfiles.filter { it.developerOnly }.map { it.id }.toSet())
        assertFalse(LocalModelCatalog.profiles.any { it.id == retired.id })
        assertThrows(IllegalArgumentException::class.java) { LocalModelCatalog.requireProfile(retired.id) }
        assertEquals(pins, LocalModelCatalog.storageProfiles.map { it.id to (it.revision to it.files.map { file -> file.sha256 }) })
        assertEquals("lfm3_vl_2b_q4", LocalModelManager.selectedProfile(app).id)
    }

    @Test fun retiredQwenPacksNeverReappearButAnExistingManualSelectionIsRetained() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        for (pack in listOf(LocalModelCatalog.qwen35Text, LocalModelCatalog.qwen35Q4Text)) {
            prefs.edit().putString("local_ai_model_profile", pack.id).putBoolean("local_ai_automatic_model", false).commit()
            for (showOptional in listOf(false, true)) {
                OptionalModelSettings.setEnabled(app, showOptional)
                assertFalse(OptionalModelSettings.profiles(app, pack.id).any { it.id == pack.id })
                assertSame(pack, LocalModelManager.selectedProfile(app))
                assertFalse(LocalModelManager.automatic(app))
                assertSame(pack, LocalModelCatalog.requireProfile(pack.id))
            }
        }
    }

    @Test fun fourDefaultsAreRankedAndOptionalFusionRequiresTheExplicitToggle() {
        assertEquals(LocalModelCatalog.defaultModelIds,
            LocalModelCatalog.profiles.filter { LocalModelCatalog.defaultModel(it) }.map { it.id })
        assertEquals(LocalModelCatalog.defaultModelIds.toSet(), OptionalModelSettings.visible(false).map { it.id }.toSet())
        assertFalse(LocalModelCatalog.fusionReady(setOf("quality", "lfm3_vl_2b_q4"), showOptional = false))
        assertTrue(LocalModelCatalog.fusionReady(setOf("quality", "lfm3_vl_2b_q4"), showOptional = true))
        assertTrue(LocalModelCatalog.fusionReady(setOf("quality", "bonsai2_4b_q2"), showOptional = false))
        assertSame(LocalModelCatalog.lfm3Vl2b, LocalModelCatalog.storageProfile("lfm3_vl_2b_q4"))
    }
}
