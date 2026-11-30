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
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.*
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LocalAutomaticTaskingSettingsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "automatic-tasking-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    @Test fun defaultOnChoiceUpdatesLiveAndManualModeKeepsItSaved() {
        val automatic = mutableStateOf(true)
        val prefs = isolated.getSharedPreferences("circle_custom", 0)
        prefs.edit().putString("local_ai_model_profile", "quality").putBoolean("local_only", true).commit()
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            LocalAutomaticTaskingSettings(automatic.value)
        } } }
        compose.onNodeWithTag("local-automatic-tasking").assertIsOn().performClick().assertIsOff()
        compose.runOnIdle {
            assertFalse(LocalAutomaticTaskingPreferences.enabled(isolated))
            LocalAutomaticTaskingPreferences.setEnabled(isolated, true)
        }
        compose.onNodeWithTag("local-automatic-tasking").assertIsOn()
        compose.runOnIdle { automatic.value = false }
        compose.onNodeWithTag("local-automatic-tasking").assertIsNotEnabled().assertIsOn()
        compose.onNodeWithText("Select Automatic in single-model mode to use this setting.").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(LocalAutomaticTaskingPreferences.enabled(isolated))
            assertEquals("quality", prefs.getString("local_ai_model_profile", null))
            assertTrue(prefs.getBoolean("local_only", false))
            assertFalse(prefs.contains(LocalModelDisplayPreferences.KEY))
        }
    }
}
