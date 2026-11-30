package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.FirstRunSetupPreferences
import com.plasticbuild.ripple.LocalModelManager
import com.plasticbuild.ripple.LocalModelCatalog
import com.plasticbuild.ripple.LocalModelReadiness
import com.plasticbuild.ripple.LocalModelPhase
import com.plasticbuild.ripple.LocalModelStatus
import java.io.File
import java.util.UUID

/** Tests form drafts against isolated preferences; installed user settings are never changed. */
@RunWith(AndroidJUnit4::class)
class FirstRunSetupInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "setup-ui-test-${UUID.randomUUID()}-"
    private val preferenceNames = mutableSetOf<String>()
    private val privateDirectory = File(base.cacheDir, prefix)
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = privateDirectory
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            preferenceNames += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }

    @After fun removeOnlyTestPreferences() {
        preferenceNames.forEach { base.getSharedPreferences(prefix + it, 0).edit().clear().commit() }
        privateDirectory.deleteRecursively()
    }

    @Test fun reviewDraftAndPageSurviveRecreationWithoutApplyingSettings() {
        val before = isolated.getSharedPreferences("circle_custom", 0).all
        var finished = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                FirstRunSetup(review = true, onFinished = { finished++ })
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Local only for chat")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Local only for chat").performScrollTo().performClick()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Copy Text default").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Copy Text default").assertIsDisplayed()
        compose.onNodeWithContentDescription("Previous preferences").performClick()
        compose.onNodeWithContentDescription("Local only for chat").performScrollTo().assertIsOn()
        compose.onNodeWithContentDescription("Cancel preference changes").performClick()
        compose.runOnIdle {
            assertEquals(1, finished)
            assertEquals(before, isolated.getSharedPreferences("circle_custom", 0).all)
            assertFalse(FirstRunSetupPreferences.completed(isolated))
        }
    }

    @Test fun reviewSkipHandlesSetupWithoutApplyingTheDraft() {
        val before = isolated.getSharedPreferences("circle_custom", 0).all
        var finished = 0
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) { FirstRunSetup(review = true, onFinished = { finished++ }) }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Local only for chat")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Local only for chat").performScrollTo().performClick()
        compose.onNodeWithText("Skip setup").performClick()
        compose.runOnIdle {
            assertEquals(1, finished)
            assertTrue(FirstRunSetupPreferences.completed(isolated))
            assertEquals(before, isolated.getSharedPreferences("circle_custom", 0).all)
        }
    }

    @Test fun reviewCompletionArrivingAfterRecreationClosesCurrentFormOnce() {
        var finished = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                var visible by rememberSaveable { mutableStateOf(true) }
                if (visible) FirstRunSetup(review = true, onFinished = { finished++; visible = false })
                else Text("Setup complete")
            }
        }
        compose.onNodeWithText("Preference setup").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { FirstRunSetupPreferences.skip(isolated) }
        compose.onNodeWithText("Setup complete").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, finished) }
    }

    @Test fun firstRunSkipKeepsAllOrdinaryPreferencesUntouched() {
        assertTrue(FirstRunSetupPreferences.prepare(isolated, 100, 100))
        var finished = 0
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                FirstRunSetup(onFinished = { finished++ })
            }
        }
        val standard = LocalModelCatalog.quality
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("${standard.title} · ${standard.modelName}")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("${standard.title} · ${standard.modelName}").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Skip setup").performClick()
        compose.runOnIdle {
            assertEquals(1, finished)
            assertFalse(FirstRunSetupPreferences.pending(isolated))
            assertTrue(isolated.getSharedPreferences("circle_custom", 0).all.isEmpty())
            assertTrue(isolated.getSharedPreferences("app_prefs", 0).all.isEmpty())
        }
    }

    @Test fun downloadAllOpensConfirmationWithoutSelectingFusionOrApplyingDraft() {
        assertTrue(FirstRunSetupPreferences.prepare(isolated, 100, 100))
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) { FirstRunSetup(onFinished = {}) }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Download standard models")).fetchSemanticsNodes().isNotEmpty()
        }
        LocalModelManager.standardProfiles.forEach { model ->
            compose.onNodeWithText("${model.title} · ${model.modelName}").performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("Download standard models").performScrollTo().performClick()
        compose.onNodeWithText("Standard model downloads").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close model downloads").performClick()
        compose.onNodeWithText("Lumo · online").performScrollTo().assertIsSelected()
        compose.runOnIdle {
            assertTrue(isolated.getSharedPreferences("circle_custom", 0).all.isEmpty())
            assertTrue(isolated.getSharedPreferences("app_prefs", 0).all.isEmpty())
        }
    }

    @Test fun partialRequiredModelSetOffersMissingPacksAndKeepsSingleModelModeWithoutDownloading() {
        val before = isolated.getSharedPreferences("circle_custom", 0).all.toMap()
        val ready = LocalModelReadiness(setOf(LocalModelCatalog.smallestProfile.id))
        val missing = LocalModelCatalog.standardProfiles.filter { it.id !in ready.installedProfiles }
        assertFalse("A single installed pack cannot make Fusion ready", ready.usable(LocalModelCatalog.smallestProfile.id, true))
        assertTrue("Single model mode can use its installed pack", ready.usable(LocalModelCatalog.smallestProfile.id, false))
        assertEquals(setOf("quality", "high_quality"), missing.map { it.id }.toSet())
        var fusionDraft = true
        var downloads = 0
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { FusionDownloadDialog(missing, hasInstalledModels = true,
                    onDownload = { downloads++ }, onContinue = { fusionDraft = false }, onDismiss = {}) }
            }
        }
        missing.forEach { compose.onNodeWithText("${it.title} · ${it.megabytes} MB").performScrollTo().assertIsDisplayed() }
        compose.onNodeWithText("${LocalModelCatalog.smallestProfile.title} · ${LocalModelCatalog.smallestProfile.megabytes} MB").assertDoesNotExist()
        compose.onNodeWithText("All standard model packs are installed.").assertDoesNotExist()
        compose.onNodeWithText("Keep single model mode").performScrollTo().performClick()
        compose.runOnIdle {
            assertFalse(fusionDraft)
            assertEquals(0, downloads)
            assertEquals(before, isolated.getSharedPreferences("circle_custom", 0).all)
        }
    }

    @Test fun completionArrivingAfterRecreationClosesTheCurrentSetupOnce() {
        assertTrue(FirstRunSetupPreferences.prepare(isolated, 100, 100))
        var finished = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                var visible by rememberSaveable { mutableStateOf(true) }
                if (visible) FirstRunSetup(onFinished = { finished++; visible = false })
                else Text("Setup complete")
            }
        }
        compose.onNodeWithText("Make Ripple yours").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Make Ripple yours").assertIsDisplayed()
        compose.runOnIdle { FirstRunSetupPreferences.skip(isolated) }
        compose.onNodeWithText("Setup complete").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, finished) }
    }

    @Test fun shortLargeFontFormKeepsPreferencesAndNextReachable() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalContext provides isolated, LocalDensity provides Density(density.density, 2f)) {
                Box(Modifier.fillMaxWidth().height(240.dp)) { FirstRunSetup(review = true, onFinished = {}) }
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Local only for chat")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Local only for chat").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Next").performScrollTo().performClick()
        compose.onNodeWithText("Copy Text default").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Use default browser for links").performScrollTo().assertIsDisplayed()
    }

    @Test fun setupHidesOptionalPacksEvenWhenDeveloperVisibilityIsEnabled() {
        assertTrue(FirstRunSetupPreferences.prepare(isolated, 100, 100))
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(com.plasticbuild.ripple.OptionalModelSettings.KEY, true).commit()
        val before = isolated.getSharedPreferences("circle_custom", 0).all.toMap()
        var downloads = 0
        var finished = 0
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                FirstRunSetup(onDownloadPack = { _, _ -> downloads++ }, onFinished = { finished++ })
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Download standard models")).fetchSemanticsNodes().isNotEmpty()
        }
        LocalModelManager.standardProfiles.forEach { model ->
            compose.onNodeWithText("${model.title} · ${model.modelName}").performScrollTo().assertIsDisplayed()
        }
        LocalModelManager.profiles.filter { it.optionalLarge }.forEach { model ->
            compose.onNodeWithText("${model.title} · ${model.modelName}").assertDoesNotExist()
            compose.onNodeWithText("Download ${model.title} · ${model.megabytes} MB").assertDoesNotExist()
        }
        compose.onNodeWithContentDescription("Skip setup").performClick()
        compose.runOnIdle {
            assertEquals(1, finished)
            assertEquals(0, downloads)
            assertTrue(FirstRunSetupPreferences.completed(isolated))
            assertEquals(before, isolated.getSharedPreferences("circle_custom", 0).all)
            assertEquals(LocalModelManager.profiles.filter { com.plasticbuild.ripple.LocalModelCatalog.ordinaryChoice(it) },
                com.plasticbuild.ripple.OptionalModelSettings.profiles(isolated))
        }
    }

    @Test fun reviewingSetupPreservesAnExistingOptionalSelectionWithoutOfferingItsDownload() {
        val saved = LocalModelCatalog.maxQuality
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putString("local_ai_model_profile", saved.id).putBoolean("local_ai_automatic_model", false)
            .putBoolean(com.plasticbuild.ripple.OptionalModelSettings.KEY, true)
            .putBoolean("local_ai_fusion", false).putString("home_chat_provider", "lumo").commit()
        val before = isolated.getSharedPreferences("circle_custom", 0).all.toMap()
        var downloads = 0
        var finished = 0
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                FirstRunSetup(review = true, onDownloadPack = { _, _ -> downloads++ }, onFinished = { finished++ })
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Download standard models")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("${saved.title} · ${saved.modelName}").assertDoesNotExist()
        compose.onNodeWithText("Download ${saved.title} · ${saved.megabytes} MB").assertDoesNotExist()
        compose.onNodeWithContentDescription("Cancel preference changes").performClick()
        compose.runOnIdle {
            assertEquals(1, finished)
            assertEquals(0, downloads)
            assertEquals(before, isolated.getSharedPreferences("circle_custom", 0).all)
            assertEquals(saved.id, LocalModelManager.selectedProfile(isolated).id)
            assertFalse(FirstRunSetupPreferences.completed(isolated))
        }
    }

    @Test fun pausedOptionalPackShowsSavedBytesAndResumesOnlyOnExplicitClick() {
        val model = LocalModelCatalog.maxQuality
        var downloads = 0
        var pauses = 0
        val message = "Download paused. Resume when ready."
        compose.setContent {
            MaterialTheme { Column {
                SetupOptionalModelDownload(model,
                    LocalModelStatus(LocalModelPhase.IDLE, 4_000_000L, model.totalBytes, message, model.id), false,
                    onDownload = { downloads++ }, onPause = { pauses++ })
            } }
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText("4 / ${model.megabytes} MB saved").assertIsDisplayed()
        compose.onNodeWithText("Pause ${model.title} download").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, downloads); assertEquals(0, pauses) }
        compose.onNodeWithText("Resume ${model.title} download").performClick()
        compose.runOnIdle { assertEquals(1, downloads); assertEquals(0, pauses) }
    }

    @Test fun failedOptionalPackShowsFailureAndKeepsItsPartialDownloadResumable() {
        val model = LocalModelCatalog.maxQuality
        var downloads = 0
        val message = "Not enough storage. Free space and resume this pack."
        compose.setContent {
            MaterialTheme { Column {
                SetupOptionalModelDownload(model,
                    LocalModelStatus(LocalModelPhase.ERROR, 6_000_000L, model.totalBytes, message, model.id), false,
                    onDownload = { downloads++ }, onPause = { fail("A failed transfer cannot be paused") })
            } }
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText("6 / ${model.megabytes} MB saved").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, downloads) }
        compose.onNodeWithText("Resume ${model.title} download").performClick()
        compose.runOnIdle { assertEquals(1, downloads) }
    }

    @Test fun activeOptionalPackProgressAndPauseNeverBorrowAnotherPacksState() {
        val model = LocalModelCatalog.maxQuality
        var transfer by mutableStateOf(LocalModelStatus(LocalModelPhase.DOWNLOADING,
            8_000_000L, model.totalBytes, null, model.id))
        var downloads = 0
        var pauses = 0
        compose.setContent {
            MaterialTheme { Column {
                SetupOptionalModelDownload(model, transfer, true,
                    onDownload = { downloads++ }, onPause = { pauses++ })
            } }
        }
        compose.onNodeWithText("${model.title}: 8 / ${model.megabytes} MB").assertIsDisplayed()
        compose.onNodeWithText("Pause ${model.title} download").performClick()
        compose.runOnIdle { transfer = transfer.copy(phase = LocalModelPhase.VERIFYING) }
        compose.onNodeWithText("Verifying ${model.title} files…").assertIsDisplayed()
        compose.onNodeWithText("Pause ${model.title} download").performClick()
        compose.runOnIdle {
            assertEquals(0, downloads); assertEquals(2, pauses)
            transfer = transfer.copy(profileId = LocalModelCatalog.smallestProfile.id, message = "Another pack's message")
        }
        compose.onNodeWithText("Another pack's message").assertDoesNotExist()
        compose.onNodeWithText("Verifying ${model.title} files…").assertDoesNotExist()
        compose.onNodeWithText("Pause ${model.title} download").assertDoesNotExist()
        compose.onNodeWithText("Download ${model.title} · ${model.megabytes} MB").assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(0, downloads); assertEquals(2, pauses) }
    }
}
