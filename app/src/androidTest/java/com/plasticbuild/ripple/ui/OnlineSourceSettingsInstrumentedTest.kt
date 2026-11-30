package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.OnlineSource
import com.plasticbuild.ripple.OnlineSourceSettings
import java.util.UUID

/** Controls only, with isolated preferences. No server or network is started. */
@RunWith(AndroidJUnit4::class)
class OnlineSourceSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var isolated: Context
    private val prefix = "online-source-ui-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()

    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                names += name
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    OnlineSourceSettingsPanel()
                } }
            }
        }
    }

    @After fun cleanup() { names.forEach { compose.activity.deleteSharedPreferences(prefix + it) } }

    @Test fun activeSourcesShareOnePanelAndRetiredControlsAreAbsent() {
        OnlineSource.active.forEach { source ->
            val node = compose.onNodeWithTag("source-${source.name.lowercase()}").performScrollTo()
            if (source == OnlineSource.BRAVE_AI) node.assertIsOff() else node.assertIsOn()
        }
        compose.onNodeWithTag("source-searxng").assertDoesNotExist()
        compose.onNodeWithTag("searxng-endpoint").assertDoesNotExist()
        assertFalse(OnlineSourceSettings.enabled(isolated, OnlineSource.SEARXNG))
    }

    @Test fun oldSavedEndpointCannotRestoreRemovedControls() {
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean("assistant_searxng_sources", true)
            .putString("assistant_searxng_endpoint", "https://search.example.org/instance").commit()
        compose.onNodeWithTag("source-searxng").assertDoesNotExist()
        compose.onNodeWithTag("searxng-endpoint").assertDoesNotExist()
        compose.onNodeWithTag("save-searxng-endpoint").assertDoesNotExist()
        assertFalse(OnlineSourceSettings.enabled(isolated, OnlineSource.SEARXNG))
    }

    @Test fun rankingButtonsSavePriorityAndResetWithoutChangingSourceSwitches() {
        val prefs = isolated.getSharedPreferences("circle_custom", 0)
        val before = prefs.all.toMap()
        compose.onNodeWithTag("source-up-brave_ai").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("source-down-google").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("source-up-google").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(OnlineSourceSettings.hasCustomOrder(isolated))
            assertEquals(listOf(OnlineSource.BRAVE_AI, OnlineSource.BRAVE, OnlineSource.GOOGLE, OnlineSource.DUCKDUCKGO),
                OnlineSourceSettings.order(isolated))
            assertFalse(OnlineSourceSettings.usesPrivacyOrder(isolated))
            assertEquals(before, prefs.all.toMap().filterKeys { it != OnlineSourceSettings.ORDER_KEY })
        }
        compose.onNodeWithTag("source-privacy-order").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("source-up-brave").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(0, OnlineSourceSettings.order(isolated).indexOf(OnlineSource.BRAVE))
            assertFalse(OnlineSourceSettings.enabled(isolated, OnlineSource.BRAVE_AI))
        }
        compose.onNodeWithTag("source-order-reset").performScrollTo().performClick()
        compose.runOnIdle {
            assertFalse(OnlineSourceSettings.hasCustomOrder(isolated))
            assertEquals(OnlineSourceSettings.defaultOrder(true), OnlineSourceSettings.order(isolated))
            assertEquals(before, prefs.all)
        }
        compose.onNodeWithTag("source-privacy-order").assertIsEnabled()
    }
}
