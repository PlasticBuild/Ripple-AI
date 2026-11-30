package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Real shared Home/Assistant controls; isolated preferences, no models or transport. */
@RunWith(AndroidJUnit4::class)
class ModelChoiceMenuInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "model-choice-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val privateFiles = File(base.cacheDir, prefix + "files")
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = privateFiles
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @Before fun prepare() = runBlocking {
        LocalModelManager.cancel()
        LocalModelManager.selectProfile(isolated, "quality").join()
        OptionalModelSettings.setEnabled(isolated, true)
    }
    @After fun cleanup() {
        LocalModelManager.cancel()
        names.forEach { base.deleteSharedPreferences(prefix + it) }
        // No picker action creates model files. This only removes the empty fixture directory.
        privateFiles.delete()
    }

    @Test fun fusionPreferenceAndAutomaticRemainSelectableWithoutLeavingFusionOrDownloading() {
        LocalFusion.setEnabled(isolated, true)
        val plan = LocalModelManager.downloadPlan.value
        var chosen = 0
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { Column {
            LocalModelPreferenceMenu(fusion = true, enabled = true,
                readiness = LocalModelReadiness(LocalModelCatalog.fusionCandidates.map { it.id }.toSet())) { chosen++ }
        } } } }
        compose.onNodeWithTag("local-model-${LocalModelCatalog.qwen35Text.id}").assertDoesNotExist()
        LocalModelManager.profiles.filter { it.automaticEligible }.forEach { profile ->
            compose.onNodeWithTag("local-model-${profile.id}").assertIsDisplayed()
            compose.onNodeWithText(profile.modelName).assertIsDisplayed()
        }
        compose.onNodeWithTag("local-model-max_quality").performClick()
        compose.runOnIdle {
            assertEquals("max_quality", LocalFusion.preferredProfileId(isolated))
            assertTrue(LocalFusion.enabled(isolated))
            assertEquals("quality", LocalModelManager.selectedProfile(isolated).id)
            assertEquals(plan, LocalModelManager.downloadPlan.value)
            assertFalse(privateFiles.exists())
        }
        compose.onNodeWithTag("fusion-preferred-automatic").performClick()
        compose.runOnIdle {
            assertNull(LocalFusion.preferredProfileId(isolated))
            assertTrue(LocalFusion.enabled(isolated))
            assertEquals("quality", LocalModelManager.selectedProfile(isolated).id)
            assertEquals(2, chosen)
            assertEquals(plan, LocalModelManager.downloadPlan.value)
        }
    }

    @Test fun lumoPickerSelectsEachRealApiModelWithoutSendingARequest() {
        var chosen = 0
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { Column {
            LumoModelMenu(enabled = true) { chosen++ }
        } } } }
        LumoModel.entries.forEach { model ->
            compose.onNodeWithTag("lumo-model-${model.id}").assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(model, LumoModelSettings.get(isolated)) }
        }
        compose.runOnIdle {
            assertEquals(3, chosen)
            assertEquals("quality", LocalModelManager.selectedProfile(isolated).id)
            assertFalse(LocalFusion.enabled(isolated))
            assertFalse(privateFiles.exists())
        }
    }

    @Test fun longPressLumoVariantDoesNotAlsoSelectItAndSecondHoldRestoresSavedModel() {
        LumoModelSettings.set(isolated, LumoModel.APERTUS)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { Column {
            LumoModelMenu(enabled = true) {}
        } } } }
        compose.onNodeWithTag("lumo-model-lumo-max").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(LumoModel.MAX, LumoModelSettings.get(isolated))
            assertEquals(LumoModel.APERTUS, LumoModelSettings.selected(isolated))
        }
        compose.onNodeWithTag("lumo-model-lumo-max").performTouchInput { longClick() }
        compose.runOnIdle {
            assertNull(LumoModelSettings.preferred(isolated))
            assertEquals(LumoModel.APERTUS, LumoModelSettings.get(isolated))
        }
    }

    @Test fun defaultListContainsFourRankedModelsWithoutOptionalPacks() {
        OptionalModelSettings.setEnabled(isolated, false)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { Column {
            LocalModelPreferenceMenu(fusion = true, enabled = true,
                readiness = LocalModelReadiness(LocalModelCatalog.fusionCandidates.map { it.id }.toSet())) {}
        } } } }
        LocalModelCatalog.defaultModelIds.forEach { id ->
            compose.onNodeWithTag("local-model-$id").assertExists()
        }
        listOf("lfm3_vl_2b_q4", "qwen35_2b_q4", "lfm3_vl_2b_q8").forEach { id ->
            compose.onNodeWithTag("local-model-$id").assertDoesNotExist()
        }
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        try {
            File(base.getExternalFilesDir(null), "build76-default-models.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    @Test fun standaloneAutomaticIsSelectableAndHiddenOptionalSelectionStaysOutOfChatPicker() {
        runBlocking { LocalModelManager.selectProfile(isolated, "ultra_quality").join() }
        OptionalModelSettings.setEnabled(isolated, false)
        val plan = LocalModelManager.downloadPlan.value
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { Column {
            LocalModelPreferenceMenu(fusion = false, enabled = true,
                readiness = LocalModelReadiness(LocalModelCatalog.fusionCandidates.map { it.id }.toSet())) {}
        } } } }
        compose.onNodeWithTag("local-model-ultra_quality").assertExists()
        compose.onNodeWithTag("local-model-max_quality").assertExists()
        compose.onNodeWithTag("local-model-bonsai2_4b_q2").assertExists()
        compose.onNodeWithTag("local-model-lfm3_vl_2b_q4").assertDoesNotExist()
        compose.onNodeWithTag("local-model-qwen35_2b_q4").assertDoesNotExist()
        compose.onNodeWithTag("local-model-automatic").performClick()
        compose.runOnIdle {
            assertTrue(LocalModelManager.automatic(isolated))
            assertEquals("ultra_quality", LocalModelManager.selectedProfile(isolated).id)
            assertFalse(LocalFusion.enabled(isolated))
            assertEquals(plan, LocalModelManager.downloadPlan.value)
            assertFalse(privateFiles.exists())
        }
        compose.onNodeWithTag("local-model-ultra_quality").assertExists()
    }

    @Test fun optionalVisibilityCannotOfferUndownloadedPacksOrCreateModelWork() {
        val plan = LocalModelManager.downloadPlan.value
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { Column {
            LocalModelPreferenceMenu(fusion = false, enabled = true,
                readiness = LocalModelReadiness(setOf("quality"))) {}
        } } } }
        compose.onNodeWithTag("local-model-quality").assertIsDisplayed()
        LocalModelCatalog.profiles.filter { it.id != "quality" }.forEach {
            compose.onNodeWithTag("local-model-${it.id}").assertDoesNotExist()
        }
        compose.runOnIdle {
            assertEquals(plan, LocalModelManager.downloadPlan.value)
            assertEquals("quality", LocalModelManager.selectedProfile(isolated).id)
            assertFalse(privateFiles.exists())
        }
    }

    @Test fun installationRevalidationRemovesADeletedModelWhileTheMenuIsStillOpen() {
        val ready = androidx.compose.runtime.mutableStateOf<LocalModelReadiness?>(LocalModelReadiness(setOf("quality", "max_quality")))
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { Column {
            LocalModelPreferenceMenu(fusion = true, enabled = true, readiness = ready.value) {}
        } } } }
        compose.onNodeWithTag("local-model-max_quality").assertIsDisplayed()
        compose.runOnIdle { ready.value = null }
        compose.onNodeWithTag("local-model-max_quality").assertDoesNotExist()
        compose.onNodeWithTag("local-model-quality").assertDoesNotExist()
        compose.runOnIdle { ready.value = LocalModelReadiness(setOf("quality")) }
        compose.onNodeWithTag("local-model-quality").assertIsDisplayed()
        compose.onNodeWithTag("local-model-max_quality").assertDoesNotExist()
    }
}
