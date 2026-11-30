package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.ui.theme.RippleTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.*
import java.util.UUID

/** Opt in with -e appearanceDiagnostic true. Isolated prefs; real current phone color resources. */
@RunWith(AndroidJUnit4::class)
class AppearanceInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "appearance-test-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    private var primary = 0
    private var dark = false
    private var systemNightOverride by mutableStateOf<Boolean?>(null)
    @Before fun optIn() { assumeTrue("Pass -e appearanceDiagnostic true to exercise appearance controls",
        InstrumentationRegistry.getArguments().getString("appearanceDiagnostic") == "true") }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    private fun show() {
        compose.setContent {
            val currentConfiguration = LocalConfiguration.current
            val configuration = systemNightOverride?.let { night -> Configuration(currentConfiguration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            } } ?: currentConfiguration
            CompositionLocalProvider(LocalContext provides isolated, LocalConfiguration provides configuration) { RippleTheme {
            var draft by remember { mutableStateOf("Keep this unsent appearance draft") }
            val colors = MaterialTheme.colorScheme
            val appearance = LocalAppearance.current
            SideEffect { primary = colors.primary.toArgb(); dark = appearance.dark }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
                OutlinedTextField(draft, { draft = it }, Modifier.testTag("appearance-draft"))
                Text("${LocalInterfaceTheme.current.name}:${appearance.mode.id}:${appearance.dark}", Modifier.testTag("appearance-effective"))
                Box(Modifier.size(48.dp).background(colors.primary).testTag("appearance-color-proof"))
                InterfaceThemePicker()
            }
        } } }
    }

    @Test fun oledControlFollowsEffectiveDarkModeAndKeepsItsChoiceAcrossSystemNightChanges() {
        AppearancePreferences.setMode(isolated, AppearanceMode.LIGHT)
        show()
        compose.onNodeWithText("AMOLED black").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("appearance-oled-black").performScrollTo().assertIsOn().assertIsNotEnabled()
        compose.runOnIdle { assertFalse(isolated.getSharedPreferences("circle_custom", 0).contains(AppearancePreferences.OLED_BLACK_KEY)) }
        compose.onNodeWithTag("appearance-mode-dark").performScrollTo().performClick()
        compose.onNodeWithTag("appearance-oled-black").performScrollTo().assertIsOn().assertIsEnabled().performClick().assertIsOff()
        compose.onNodeWithTag("appearance-mode-light").performScrollTo().performClick()
        compose.onNodeWithTag("appearance-oled-black").performScrollTo().assertIsOff().assertIsNotEnabled()
        compose.runOnIdle { assertFalse(AppearancePreferences.oledBlack(isolated)); systemNightOverride = false }
        compose.onNodeWithTag("appearance-mode-system").performScrollTo().performClick()
        compose.onNodeWithTag("appearance-oled-black").performScrollTo().assertIsOff().assertIsNotEnabled()
        compose.runOnIdle { assertFalse(dark); systemNightOverride = true }
        compose.onNodeWithTag("appearance-oled-black").performScrollTo().assertIsOff().assertIsEnabled().performClick().assertIsOn()
        compose.onNodeWithTag("appearance-mode-light").performScrollTo().performClick()
        compose.onNodeWithTag("appearance-oled-black").performScrollTo().assertIsOn().assertIsNotEnabled()
        compose.runOnIdle { assertTrue(AppearancePreferences.oledBlack(isolated)); assertFalse(dark); systemNightOverride = false }
        compose.onNodeWithTag("appearance-mode-system").performScrollTo().performClick()
        compose.onNodeWithTag("appearance-oled-black").performScrollTo().assertIsOn().assertIsNotEnabled()
        compose.runOnIdle { assertTrue(AppearancePreferences.oledBlack(isolated)); assertFalse(dark); systemNightOverride = true }
        compose.onNodeWithTag("appearance-oled-black").assertIsOn().assertIsEnabled()
        compose.runOnIdle { assertTrue(AppearancePreferences.oledBlack(isolated)); assertTrue(dark); systemNightOverride = false }
        compose.onNodeWithTag("appearance-oled-black").assertIsOn().assertIsNotEnabled()
        compose.runOnIdle { assertTrue(AppearancePreferences.oledBlack(isolated)); assertFalse(dark); systemNightOverride = true }
        compose.onNodeWithTag("appearance-oled-black").assertIsOn().assertIsEnabled()
        compose.runOnIdle { assertTrue(AppearancePreferences.oledBlack(isolated)); assertTrue(dark) }
        compose.onNodeWithTag("appearance-draft").performScrollTo().assertTextContains("Keep this unsent appearance draft")
    }

    @Test fun newAndExistingPreferencesDefaultToSystemMaterialYouAndKeepCustomControlsHidden() {
        isolated.getSharedPreferences("circle_custom", 0).edit().putString("main_chat_id", "saved-chat").commit()
        show()
        compose.onNodeWithTag("appearance-mode-system").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("appearance-material-you").performScrollTo().assertIsOn()
        compose.onNodeWithTag("appearance-custom-accents").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(ThemeSupport.isDarkConfiguration(isolated.resources.configuration), dark)
            assertEquals(ThemeSupport.accent(isolated), primary)
            assertFalse(isolated.getSharedPreferences("circle_custom", 0).contains(AppearancePreferences.MODE_KEY))
            assertFalse(isolated.getSharedPreferences("circle_custom", 0).contains(AppearancePreferences.MATERIAL_YOU_KEY))
        }
    }

    @Test @SdkSuppress(minSdkVersion = 31)
    fun forcedLightAndDarkKeepCurrentPhoneColorsConsistentInEveryInterfaceStyle() {
        show()
        for (style in ThemeStyle.entries) for (mode in listOf(AppearanceMode.LIGHT, AppearanceMode.DARK, AppearanceMode.SYSTEM)) {
            compose.onNodeWithTag("interface-theme-${style.name.lowercase()}").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithTag("appearance-mode-${mode.id}").performScrollTo().performClick().assertIsSelected()
            compose.runOnIdle {
                val expectedDark = when (mode) {
                    AppearanceMode.SYSTEM -> ThemeSupport.isDarkConfiguration(isolated.resources.configuration)
                    AppearanceMode.LIGHT -> false
                    AppearanceMode.DARK -> true
                }
                assertEquals(expectedDark, dark)
                assertEquals(expectedDark, ThemeSupport.isDark(isolated))
                val accent = isolated.getColor(if (Build.VERSION.SDK_INT >= 34) {
                    if (expectedDark) android.R.color.system_primary_dark else android.R.color.system_primary_light
                } else if (expectedDark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
                val secondary = isolated.getColor(if (Build.VERSION.SDK_INT >= 34) {
                    if (expectedDark) android.R.color.system_secondary_dark else android.R.color.system_secondary_light
                } else if (expectedDark) android.R.color.system_accent2_200 else android.R.color.system_accent2_600)
                assertEquals(if (style == ThemeStyle.MINERAL) ThemeSupport.mix(accent, secondary, .18f) else accent, primary)
                assertEquals(ThemeSupport.accent(isolated), primary)
            }
            compose.onNodeWithTag("appearance-draft").performScrollTo().assertTextContains("Keep this unsent appearance draft")
        }
    }

    @Test fun customColorsChangeRenderedPixelsImmediatelyAndSurviveReturningToMaterialYou() {
        show()
        compose.onNodeWithTag("appearance-material-you").performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag("appearance-accent-ocean").performScrollTo().assertIsDisplayed().performClick().assertIsSelected()
        compose.onNodeWithTag("appearance-color-proof").performScrollTo()
        val ocean = compose.onNodeWithTag("appearance-color-proof").captureToImage().toPixelMap()[20, 20]
        compose.onNodeWithTag("appearance-accent-rose").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("appearance-color-proof").performScrollTo()
        val rose = compose.onNodeWithTag("appearance-color-proof").captureToImage().toPixelMap()[20, 20]
        assertNotEquals("Actual control pixels change with the custom seed", ocean.toArgb(), rose.toArgb())
        compose.runOnIdle { assertEquals(primary, ThemeSupport.accent(isolated)) }
        compose.onNodeWithTag("appearance-accent-hex").performScrollTo().performTextReplacement("#007A9A")
        compose.onNodeWithTag("appearance-accent-apply").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0xff007a9a.toInt(), AppearancePreferences.customAccent(isolated)) }
        compose.onNodeWithTag("appearance-material-you").performScrollTo().performClick().assertIsOn()
        compose.onNodeWithTag("appearance-custom-accents").assertDoesNotExist()
        compose.onNodeWithTag("appearance-material-you").performClick().assertIsOff()
        compose.onNodeWithTag("appearance-accent-hex").performScrollTo().assertTextContains("#007A9A")
        compose.onNodeWithTag("appearance-draft").performScrollTo().assertTextContains("Keep this unsent appearance draft")
    }
}
