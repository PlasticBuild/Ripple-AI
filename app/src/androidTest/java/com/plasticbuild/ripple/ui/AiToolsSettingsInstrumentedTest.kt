package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.*
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AiToolsSettingsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "ai-tools-settings-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    @Test fun toolDefaultsAndLocalOnlyUploadGateSurviveTheirMove() {
        var planChange: Boolean? = null
        ChatRoutingSettings.setLocalOnly(isolated, true)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                AiToolsSettingsPanel(onPlansEnabledChanged = { planChange = it })
            }
        } } }
        compose.onNodeWithTag("pdf-ocr-tesseract").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("online-conversion-fallback").performScrollTo().assertIsOff().assertIsNotEnabled()
        compose.onNodeWithTag("local-utilities-enabled").performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("multi-request-plans-enabled").performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.runOnIdle {
            assertTrue(LocalUtilitySettings.enabled(isolated))
            assertFalse(MultiRequestPlanPreferences.enabled(isolated))
            assertEquals(false, planChange)
            assertFalse(ConversionFallbackSettings.enabled(isolated))
            assertEquals(PdfOcrSettings.Engine.TESSERACT, PdfOcrSettings.selected(isolated))
            assertTrue(ChatRoutingSettings.localOnly(isolated))
            ChatRoutingSettings.setLocalOnly(isolated, false)
        }
        compose.onNodeWithTag("online-conversion-fallback").performScrollTo().assertIsEnabled().performClick().assertIsOn()
        compose.runOnIdle { assertTrue(ConversionFallbackSettings.enabled(isolated)) }
    }

    @Test fun removedImageConnectionKeepsExplicitRecoveryInAiTools() {
        val missing = "custom_removed_ai_tools_${UUID.randomUUID()}"
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putString("image_generation_provider", missing).putString("image_generation_model", "old-image-model").commit()
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                AiToolsSettingsPanel(onPlansEnabledChanged = {})
            }
        } } }
        compose.onNodeWithTag("image-generation-recovery").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("image-generation-save").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(missing, ImageGenerationSettings.selection(isolated).providerId) }
        compose.onNodeWithTag("image-generation-provider").performScrollTo().performClick()
        compose.onNodeWithText("Lumo").performClick()
        compose.onNodeWithTag("image-generation-save").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(ImageGenerationSettings.Selection(), ImageGenerationSettings.selection(isolated)) }
        compose.onNodeWithTag("image-generation-recovery").assertDoesNotExist()
    }

    @Test fun directToolControlsAndSearchDestinationsRemainWithoutRedundantSharedLinks() {
        val preferences = isolated.getSharedPreferences("circle_custom", 0)
        DeveloperOptions.setEnabled(isolated, true)
        val before = preferences.all.toMap()
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                AiToolsSettingsPanel(onPlansEnabledChanged = {})
            }
        } } }
        compose.onNodeWithTag("pdf-ocr-tesseract").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("online-conversion-fallback").performScrollTo().assertIsOff()
        compose.onNodeWithTag("local-utilities-enabled").performScrollTo().assertIsOff()
        compose.onNodeWithTag("multi-request-plans-enabled").performScrollTo().assertIsOn()
        compose.onNodeWithTag("image-search-source-google").performScrollTo().assertExists()
        compose.onNodeWithText("Shared tool controls").assertDoesNotExist()
        for (id in listOf("translation", "packs", "ocr", "models", "connections", "sources", "browser",
            "location", "phone", "overlay", "effects", "photos", "help", "localonly")) {
            compose.onNodeWithTag("ai-tools-link-$id").assertDoesNotExist()
        }
        compose.runOnIdle {
            for ((query, target) in mapOf("Online photo sharing" to ("assistant" to "privacy"),
                "Save first-party cookies" to ("search" to "browserprivacy"),
                "Web sources in assistant chat" to ("search" to "sources"),
                "Local only" to ("assistant" to "localmode"))) {
                assertTrue(query, SettingsSearch.find(query).any { it.category == target.first && it.section == target.second })
            }
            assertEquals(before, preferences.all)
        }
    }

}
