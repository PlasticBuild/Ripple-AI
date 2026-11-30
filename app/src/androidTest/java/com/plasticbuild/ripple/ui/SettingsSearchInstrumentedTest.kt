package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.AppUpdates
import com.plasticbuild.ripple.AssistantHelpSettings
import com.plasticbuild.ripple.BrowserPrivacySettings
import com.plasticbuild.ripple.ChatRoutingSettings
import com.plasticbuild.ripple.DeveloperOptions
import com.plasticbuild.ripple.EnhancedThinkingPreferences
import com.plasticbuild.ripple.LocalModelManager
import com.plasticbuild.ripple.LocalVisionRuntime
import com.plasticbuild.ripple.OcrProfiles
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SettingsSearchInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "settings-search-test-${UUID.randomUUID()}-"
    private val names = Collections.synchronizedSet(linkedSetOf<String>())
    private val navigation = mutableListOf<Pair<String, String?>>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    private val preferences get() = isolated.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)

    @After fun cleanup() {
        synchronized(names) { names.toList() }.forEach { base.deleteSharedPreferences(prefix + it) }
    }

    private fun showSearch(initialQuery: String): MutableState<String> {
        val query = mutableStateOf(initialQuery)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme {
                    SettingsIndex(query.value, { query.value = it }) { category, section ->
                        navigation += category to section
                    }
                }
            }
        }
        return query
    }

    @Test fun typoSearchChangesTheRealAdBlockPreferenceAndClearRestoresCategories() {
        showSearch("")
        compose.onNodeWithTag("settings-search").performTextInput("adblok")
        compose.onNodeWithTag("settings-inline-search-browserprivacy").assertExists()
        compose.onNodeWithTag("browser-adblock").performScrollTo().assertIsOn()
            .performClick().assertIsOff()
        compose.onNodeWithTag("browser-adblock-retry").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertFalse(BrowserPrivacySettings.enabled(isolated))
            assertFalse(preferences.getBoolean(BrowserPrivacySettings.KEY, true))
            assertTrue(navigation.isEmpty())
        }
        compose.onNodeWithContentDescription("Clear settings search").performClick()
        compose.onNodeWithTag("settings-inline-search-browserprivacy").assertDoesNotExist()
        compose.onNodeWithText("Activate overlay").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Assistant & chat").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Memory, history & storage").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Developer options").assertDoesNotExist()
        compose.runOnIdle { assertTrue(navigation.isEmpty()) }
    }

    @Test fun cookieMatchesShareOneWorkingGroupAndClearingStillRequiresConfirmation() {
        val before = preferences.all.toMap()
        showSearch("cookies")
        compose.onAllNodesWithTag("settings-inline-search-browserprivacy").assertCountEquals(1)
        compose.onAllNodesWithTag("browser-save-cookies").assertCountEquals(1)
        compose.onAllNodesWithTag("browser-clear-chat-cookies").assertCountEquals(1)
        compose.onNodeWithTag("browser-save-cookies").performScrollTo().assertIsOff()
        compose.onNodeWithTag("browser-clear-chat-cookies").performScrollTo().performClick()
        compose.onNodeWithText("Clear saved chat cookies?").assertIsDisplayed()
        compose.onNodeWithTag("browser-confirm-clear-cookies").assertExists()
        compose.onNodeWithTag("browser-cancel-clear-cookies").performClick()
        compose.onNodeWithText("Clear saved chat cookies?").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(before, preferences.all)
            assertTrue(navigation.isEmpty())
        }
    }

    @Test fun debugSearchShowsTheActualControlOnlyWhileDeveloperOptionsAreUnlocked() {
        showSearch("debug")
        val group = hasTestTag("settings-inline-developerai-debugmode")
        compose.onNode(group).assertDoesNotExist()
        compose.runOnIdle { DeveloperOptions.setEnabled(isolated, true) }
        compose.onNode(group).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Debug mode") and hasAnyAncestor(group)).assertExists()
        compose.onAllNodes(isToggleable() and hasAnyAncestor(group)).assertCountEquals(1)
        // Discovery must not change the diagnostic recording preference.
        compose.runOnIdle {
            assertFalse(preferences.contains("debug_diagnostics_enabled"))
            assertTrue(navigation.isEmpty())
            DeveloperOptions.setEnabled(isolated, false)
        }
        compose.onNode(group).assertDoesNotExist()
        compose.runOnIdle { assertTrue(navigation.isEmpty()) }
    }

    @Test fun enhancedThinkingCanBeChangedInlineAndRelockingDoesNotResetItsChoice() {
        DeveloperOptions.setEnabled(isolated, true)
        showSearch("enhanced thinking display")
        compose.onNodeWithTag("settings-inline-developerai-enhancedthinking").assertExists()
        compose.onNodeWithTag("enhanced-thinking-enabled").performScrollTo().assertIsOff()
            .performClick().assertIsOn()
        compose.runOnIdle {
            assertTrue(EnhancedThinkingPreferences.isEnabled(isolated))
            assertTrue(preferences.getBoolean(EnhancedThinkingPreferences.KEY, false))
            assertTrue(navigation.isEmpty())
            DeveloperOptions.setEnabled(isolated, false)
        }
        compose.onNodeWithTag("enhanced-thinking-enabled").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(EnhancedThinkingPreferences.isEnabled(isolated))
            DeveloperOptions.setEnabled(isolated, true)
        }
        compose.onNodeWithTag("enhanced-thinking-enabled").performScrollTo().assertIsOn()
        compose.runOnIdle { assertTrue(navigation.isEmpty()) }
    }

    @Test fun legacyLumoPromptSearchShowsOnlyItsCurrentEditorWithoutNavigating() {
        DeveloperOptions.setEnabled(isolated, true)
        val before = preferences.all.toMap()
        showSearch("prompt lumo")
        compose.onAllNodesWithTag("settings-inline-prompts-visualprompt").assertCountEquals(1)
        compose.onNodeWithTag("edit-generalprompt").assertDoesNotExist()
        compose.onNodeWithTag("edit-chatprompt").assertDoesNotExist()
        compose.onNodeWithTag("edit-voiceprompt").assertDoesNotExist()
        compose.onNodeWithTag("edit-brave-tool-prompt").assertDoesNotExist()
        compose.onNodeWithTag("edit-visualprompt").performScrollTo().performClick()
        compose.onNodeWithTag("close-assistant-prompt-editor").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(before, preferences.all)
            assertTrue(navigation.isEmpty())
        }
    }

    @Test fun ocrSearchChangesTheScanProfileDirectlyWithoutOpeningAnotherScreen() {
        showSearch("OCR models and performance")
        val group = hasTestTag("settings-inline-languages-ocr")
        compose.onNode(group).assertExists()
        compose.onNode(hasText("Quality") and hasAnyAncestor(group)).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(OcrProfiles.QUALITY, OcrProfiles.selected(isolated))
            assertEquals(OcrProfiles.QUALITY, preferences.getString(OcrProfiles.KEY, null))
            assertTrue(navigation.isEmpty())
        }
        compose.onNode(hasText("Balanced") and hasAnyAncestor(group)).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(OcrProfiles.BALANCED, OcrProfiles.selected(isolated))
            assertTrue(navigation.isEmpty())
        }
    }

    @Test fun passiveSearchesKeepSavedChoicesAndDoNotStartModelOrUpdateWork() {
        preferences.edit().putBoolean(AssistantHelpSettings.ASK_ONLINE_KEY, true)
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).commit()
        val before = preferences.all.toMap()
        val offlinePacks = isolated.getSharedPreferences("circle_offline_packs", Context.MODE_PRIVATE)
        val packsBefore = offlinePacks.all.toMap()
        val modelsBefore = LocalModelManager.status.value
        val preparationBefore = LocalVisionRuntime.preparation.value
        val updatesBefore = AppUpdates.state.value
        val query = showSearch("Brave text and translation default")
        compose.onNodeWithTag("settings-inline-processing-processing").assertExists()
        compose.onNodeWithTag("brave-use-for-translation").assertDoesNotExist()
        compose.runOnIdle { query.value = "Circle to Search ripple" }
        compose.onNodeWithTag("settings-inline-appearance-ctsripple").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { query.value = "Save first-party cookies" }
        compose.onNodeWithTag("browser-save-cookies").performScrollTo().assertIsOff()
        compose.runOnIdle { query.value = "Offline language packs" }
        compose.onNodeWithTag("settings-inline-languages-packs").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(before, preferences.all)
            // The previous language-pack view started setup merely when attached.
            assertEquals(packsBefore, offlinePacks.all)
            assertEquals(modelsBefore, LocalModelManager.status.value)
            assertEquals(preparationBefore, LocalVisionRuntime.preparation.value)
            assertEquals(updatesBefore, AppUpdates.state.value)
            assertFalse(DeveloperOptions.enabled(isolated))
            assertTrue(navigation.isEmpty())
        }
    }
}
