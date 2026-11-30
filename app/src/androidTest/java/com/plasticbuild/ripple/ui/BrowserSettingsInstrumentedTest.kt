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
import com.plasticbuild.ripple.BrowserPrivacySettings
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BrowserSettingsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "browser-settings-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    private fun show(clear: (Context, (Boolean) -> Unit) -> Unit = { _, _ -> error("No clear was approved") }) {
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { BrowserSettingsControls(clear) }
        } } }
    }

    @Test fun cookiesStartOffAndAdblockRetryChoiceSurvivesDisablingBlocking() {
        show()
        compose.onNodeWithTag("browser-save-cookies").assertIsOff().performClick().assertIsOn()
        compose.runOnIdle { assertTrue(BrowserPrivacySettings.acceptFirstPartyCookies(isolated)) }
        compose.onNodeWithTag("browser-adblock-retry").performScrollTo().assertIsOn().assertIsEnabled()
        compose.onNodeWithTag("browser-adblock").performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag("browser-adblock-retry").performScrollTo().assertIsOn().assertIsNotEnabled()
        compose.onNodeWithTag("browser-adblock").performScrollTo().performClick()
        compose.onNodeWithTag("browser-adblock-retry").performScrollTo().assertIsEnabled().performClick().assertIsOff()
        compose.runOnIdle {
            assertTrue(BrowserPrivacySettings.enabled(isolated))
            assertFalse(BrowserPrivacySettings.automaticAdBlockRetry(isolated))
        }
    }

    @Test fun clearingRequiresConfirmationAndDoesNotChangeCookieSavingPreference() {
        var calls = 0
        var completion: ((Boolean) -> Unit)? = null
        show { _, complete -> calls++; completion = complete }
        compose.onNodeWithTag("browser-save-cookies").performClick()
        compose.onNodeWithTag("browser-clear-chat-cookies").performScrollTo().performClick()
        compose.onNodeWithTag("browser-cancel-clear-cookies").performClick()
        compose.runOnIdle { assertEquals(0, calls) }
        compose.onNodeWithTag("browser-clear-chat-cookies").performScrollTo().performClick()
        compose.onNodeWithTag("browser-confirm-clear-cookies").performClick()
        compose.onNodeWithTag("browser-clear-chat-cookies").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, calls); assertTrue(BrowserPrivacySettings.acceptFirstPartyCookies(isolated)); completion!!(true) }
        compose.onNodeWithTag("browser-clear-chat-cookies").assertIsEnabled()
        compose.onNodeWithTag("browser-save-cookies").performScrollTo().assertIsOn()
    }
}
