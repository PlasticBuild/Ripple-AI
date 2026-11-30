package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.DeveloperOptions
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.UUID

/** Real search composition reports the same mounted result groups used for controls.
 * Native accessibility windows and Activity pause/resume still need device acceptance.
 */
@RunWith(AndroidJUnit4::class)
class SettingsActivationGuideInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "settings-guide-${UUID.randomUUID()}-"
    private val names = Collections.synchronizedSet(linkedSetOf<String>())
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() {
        synchronized(names) { names.toList() }.forEach { base.deleteSharedPreferences(prefix + it) }
    }

    @Test fun activationResultReportsGuidesAndUnrelatedOrLockedQueriesClearTheReport() {
        val query = mutableStateOf("Activate overlay")
        var guides = false
        var navigations = 0
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            SettingsIndex(query.value, { query.value = it }, onInlineActivationVisible = { guides = it }) { _, _ -> navigations++ }
        } } }
        compose.onNodeWithTag("settings-inline-activation-overlays").assertExists()
        compose.runOnIdle { assertTrue(guides); assertEquals(0, navigations); query.value = "Save first-party cookies" }
        compose.onNodeWithTag("settings-inline-activation-overlays").assertDoesNotExist()
        compose.onNodeWithTag("settings-inline-search-browserprivacy").assertExists()
        compose.runOnIdle { assertFalse(guides); query.value = "debug" }
        compose.onNodeWithTag("settings-inline-developerai-debugmode").assertDoesNotExist()
        compose.runOnIdle { assertFalse(guides); DeveloperOptions.setEnabled(isolated, true) }
        compose.onNodeWithTag("settings-inline-developerai-debugmode").assertExists()
        compose.runOnIdle { assertFalse(guides); assertEquals(0, navigations); query.value = "" }
        compose.onNodeWithTag("settings-inline-activation-overlays").assertDoesNotExist()
        compose.runOnIdle { assertFalse(guides); assertEquals(0, navigations) }
    }

    @Test fun disposingTheMatchedEditorClearsItsReportWithoutChangingOverlayConfiguration() {
        val shown = mutableStateOf(true)
        var guides = false
        var navigations = 0
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            if (shown.value) SettingsIndex("Activate overlay", {}, onInlineActivationVisible = { guides = it }) { _, _ -> navigations++ }
            else Text("Closed synthetic settings")
        } } }
        compose.onNodeWithTag("settings-inline-activation-overlays").assertExists()
        var configuration: Map<String, *> = emptyMap<String, Any>()
        compose.runOnIdle {
            assertTrue(guides)
            configuration = isolated.getSharedPreferences("overlay_prefs", 0).all.toMap()
            shown.value = false
        }
        compose.onNodeWithText("Closed synthetic settings").assertExists()
        compose.onNodeWithTag("settings-inline-activation-overlays").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(guides); assertEquals(0, navigations)
            assertEquals(configuration, isolated.getSharedPreferences("overlay_prefs", 0).all)
        }
    }
}
