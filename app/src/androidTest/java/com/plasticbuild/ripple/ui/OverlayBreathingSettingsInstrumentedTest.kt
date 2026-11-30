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
import com.plasticbuild.ripple.OverlayHazePreferences
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OverlayBreathingSettingsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "breathing-ui-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    @Test fun steadyEdgeSettingsPreserveLegacyMotionChoicesWithoutOfferingAnIdleSweep() {
        OverlayHazePreferences.setBreathingMillis(isolated, 1800)
        OverlayHazePreferences.setEdgeBreathing(isolated, true)
        OverlayHazePreferences.setSpeedMillis(isolated, 900)
        val preferences = isolated.getSharedPreferences("circle_custom", 0)
        val before = preferences.all.toMap()
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { CtsRippleDeveloperSettings() }
        } } }
        compose.onNodeWithTag("overlay-edge-breathing").assertDoesNotExist()
        compose.onNodeWithTag("overlay-edge-breathing-speed").assertDoesNotExist()
        compose.onNodeWithText("Edge lighting stays still while you read and select.", substring = true)
            .performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1800, OverlayHazePreferences.breathingMillis(isolated))
            assertEquals(900, OverlayHazePreferences.speedMillis(isolated))
            assertTrue(OverlayHazePreferences.edgeBreathing(isolated))
            assertEquals(before, preferences.all)
        }
    }
}
