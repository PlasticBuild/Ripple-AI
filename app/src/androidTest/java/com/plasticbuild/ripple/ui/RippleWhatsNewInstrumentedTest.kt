package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.BuildConfig
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.RippleReleaseNotes
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RippleWhatsNewInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val prefix = "whats-new-${UUID.randomUUID()}-"
    private lateinit var isolated: Context
    private val mounted = mutableStateOf(true)
    private val enabled = mutableStateOf(false)
    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = host.getSharedPreferences(prefix+name,mode)
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { if(mounted.value) RippleWhatsNew(enabled.value) }
            }
        }
    }
    @After fun cleanup() {
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        compose.activity.deleteSharedPreferences(prefix+"app_prefs")
    }
    @Test fun deferredPopupExplainsTheCurrentBuildAndPersistsOnlyAfterDismissal() {
        compose.onNodeWithTag("whats-new-dialog").assertDoesNotExist()
        assertTrue(RippleReleaseNotes.pending(RippleReleaseNotes.preferences(isolated),BuildConfig.VERSION_CODE))
        compose.runOnIdle { enabled.value = true }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("whats-new-dialog").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("What’s new · ${BuildConfig.VERSION_NAME}").assertIsDisplayed()
        compose.onNodeWithText("Donate").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Got it").performClick()
        compose.onNodeWithTag("whats-new-dialog").assertDoesNotExist()
        assertFalse(RippleReleaseNotes.pending(RippleReleaseNotes.preferences(isolated),BuildConfig.VERSION_CODE))
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        compose.runOnIdle { mounted.value = true }
        compose.onNodeWithTag("whats-new-dialog").assertDoesNotExist()
        assertTrue(RippleReleaseNotes.pending(RippleReleaseNotes.preferences(isolated),BuildConfig.VERSION_CODE+1))
    }
    @Test fun anUndismissedUpdateReturnsAfterTheHostContentIsRecreated() {
        compose.runOnIdle { enabled.value = true }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("whats-new-dialog").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        assertTrue(RippleReleaseNotes.pending(RippleReleaseNotes.preferences(isolated),BuildConfig.VERSION_CODE))
        compose.runOnIdle { mounted.value = true }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("whats-new-dialog").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Got it").performClick()
    }
    @Test fun acknowledgementFromAnotherHostClosesThePopupAndStaysAcknowledgedOnReturn() {
        compose.runOnIdle { enabled.value = true }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("whats-new-dialog").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            RippleReleaseNotes.acknowledge(RippleReleaseNotes.preferences(isolated), BuildConfig.VERSION_CODE)
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("whats-new-dialog").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { enabled.value = false }
        compose.waitForIdle()
        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithTag("whats-new-dialog").assertDoesNotExist()
    }
}
