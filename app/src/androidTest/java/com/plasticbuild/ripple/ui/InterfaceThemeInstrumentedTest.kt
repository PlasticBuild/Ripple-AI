package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.graphics.ColorUtils
import com.plasticbuild.ripple.ui.theme.RippleTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.InterfaceTheme
import com.plasticbuild.ripple.InterfaceAnimations
import com.plasticbuild.ripple.InterfaceAnimationToggle
import com.plasticbuild.ripple.HomeMotionSettings
import com.plasticbuild.ripple.HomeMotionSettingsControls
import com.plasticbuild.ripple.rememberInterfaceAnimationPreference
import com.plasticbuild.ripple.AppearancePreferences
import com.plasticbuild.ripple.OverlayHazePreferences
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.SettingsSearch
import com.plasticbuild.ripple.ThemeStyle
import com.plasticbuild.ripple.ThemeSupport
import com.plasticbuild.ripple.AppearanceMode
import com.plasticbuild.ripple.ui.theme.InterfaceProminence
import com.plasticbuild.ripple.ui.theme.InterfaceBackgroundPainter
import com.plasticbuild.ripple.ui.theme.InterfaceBackgroundPattern
import com.plasticbuild.ripple.ui.theme.interfaceSurface
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class InterfaceThemeInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "interface-test-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }

    @Test fun graphiteKeylineContrastSurvivesActualSharedComposeDrawing() {
        data class Case(val body: Color, val preferred: Color, val prominence: InterfaceProminence, val pressed: Boolean)
        val current = mutableStateOf(Case(Color.White, Color(0xff888888), InterfaceProminence.CONTROL, false))
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated, LocalInterfaceTheme provides ThemeStyle.GRAPHITE) {
            val state = current.value
            val colors = if (state.body.luminance() < .35f)
                darkColorScheme(surface = state.body, primary = state.preferred, outline = state.preferred)
            else lightColorScheme(surface = state.body, primary = state.preferred, outline = state.preferred)
            MaterialTheme(colorScheme = colors) {
                Box(Modifier.size(80.dp).interfaceSurface(4.dp, state.prominence, state.pressed).testTag("graphite-keyline-render"))
            }
        } }
        val fixtures = listOf(Color.White to Color(0xff888888), Color.Black to Color(0xff666666),
            Color.Yellow to Color.Yellow, Color(0xff777777) to Color(0xff777777))
        for ((body, preferred) in fixtures) for ((prominence, pressed) in listOf(
            InterfaceProminence.CONTROL to false, InterfaceProminence.CONTROL to true, InterfaceProminence.ACTIVE to false)) {
            compose.runOnIdle { current.value = Case(body, preferred, prominence, pressed) }
            val image = compose.onNodeWithTag("graphite-keyline-render").captureToImage()
            val pixels = image.toPixelMap()
            val edge = pixels[image.width / 2, 0]
            val center = pixels[image.width / 2, image.height / 2]
            assertEquals(1f, edge.alpha, .001f)
            val contrast = (maxOf(edge.luminance(), center.luminance()) + .05f) /
                (minOf(edge.luminance(), center.luminance()) + .05f)
            assertTrue("Rendered Graphite keyline must stay at least 3:1", contrast >= 3f)
        }
    }

    @Test fun graphiteNativeDrawableRetainsOpaqueKeylineContrastAfterPainting() {
        for (mode in listOf(AppearanceMode.LIGHT, AppearanceMode.DARK)) for (oled in listOf(false, true))
            for (seed in listOf(AndroidColor.GRAY, AndroidColor.YELLOW)) {
                AppearancePreferences.setMode(isolated, mode)
                AppearancePreferences.setMaterialYou(isolated, false)
                AppearancePreferences.setCustomAccent(isolated, seed)
                AppearancePreferences.setOledBlack(isolated, oled)
                InterfaceTheme.set(isolated, ThemeStyle.GRAPHITE)
                val image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                try {
                    val drawable = ThemeSupport.glassDrawable(isolated)
                    drawable.setBounds(0, 0, image.width, image.height)
                    drawable.draw(AndroidCanvas(image))
                    val stroke = maxOf(1, isolated.resources.displayMetrics.density.toInt())
                    val edge = image.getPixel(image.width / 2, stroke / 2)
                    val body = image.getPixel(image.width / 2, image.height / 2)
                    assertEquals(255, AndroidColor.alpha(edge))
                    assertEquals(255, AndroidColor.alpha(body))
                    assertTrue("Native painted Graphite keyline must stay at least 3:1", ColorUtils.calculateContrast(edge, body) >= 3.0)
                } finally { image.recycle() }
            }
    }
    @After fun cleanup() { names.forEach { base.getSharedPreferences(prefix + it, 0).edit().clear().commit() } }

    @Test fun animationMasterDisablesHomeControlsWithoutChangingTheirSavedChoices() {
        val preferences = isolated.getSharedPreferences("circle_custom", 0)
        preferences.edit().putBoolean(InterfaceAnimations.KEY, true)
            .putBoolean(HomeMotionSettings.CHAT_BACKGROUND_KEY, false)
            .putBoolean(HomeMotionSettings.CURVED_PAGER_KEY, true).commit()
        val before = preferences.all.toMap()
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column {
                InterfaceAnimationToggle()
                HomeMotionSettingsControls(enabled = rememberInterfaceAnimationPreference())
            }
        } } }
        val master = compose.onNodeWithText("Enable animations")
        val background = compose.onNodeWithText("Home background motion")
        val pages = compose.onNodeWithText("Curved page transitions")
        master.assertIsOn()
        background.assertIsOff().assertIsEnabled()
        pages.assertIsOn().assertIsEnabled()
        master.performClick().assertIsOff()
        background.assertIsOff().assertIsNotEnabled()
        pages.assertIsOn().assertIsNotEnabled()
        compose.runOnIdle {
            assertFalse(InterfaceAnimations.enabled(isolated))
            assertFalse(HomeMotionSettings.chatBackgroundEnabled(isolated))
            assertTrue(HomeMotionSettings.curvedPagerEnabled(isolated))
            assertEquals(before.filterKeys { it != InterfaceAnimations.KEY },
                preferences.all.filterKeys { it != InterfaceAnimations.KEY })
        }
        master.performClick().assertIsOn()
        background.assertIsOff().assertIsEnabled()
        pages.assertIsOn().assertIsEnabled()
        compose.runOnIdle {
            assertTrue(InterfaceAnimations.enabled(isolated))
            assertEquals(before, preferences.all)
        }
    }

    @Test fun switchingAllThemesKeepsUnsentTextAndUpdatesTheSharedThemeImmediately() {
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { RippleTheme {
            var draft by remember { mutableStateOf("Keep this unsent draft") }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                OutlinedTextField(draft, { draft = it }, Modifier.testTag("theme-draft"))
                Text(LocalInterfaceTheme.current.name, Modifier.testTag("current-theme"))
                InterfaceThemePicker()
            }
        } } }
        for (theme in ThemeStyle.entries) {
            compose.onNodeWithTag("interface-theme-${theme.name.lowercase()}").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithTag("current-theme").assertTextEquals(theme.name)
            compose.onNodeWithTag("theme-draft").assertTextContains("Keep this unsent draft")
            compose.runOnIdle { assertEquals(theme, InterfaceTheme.current(isolated)) }
        }
    }

    @Test fun newThemeBackdropsKeepBackgroundMotionUsableAndPreserveTheSavedChoice() {
        HomeMotionSettings.setChatBackgroundEnabled(isolated, true)
        HomeMotionSettings.setCurvedPagerEnabled(isolated, true)
        val before = isolated.getSharedPreferences("circle_custom", 0).all.toMap()
        val theme = mutableStateOf(ThemeStyle.GRAPHITE)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated, LocalInterfaceTheme provides theme.value) { MaterialTheme {
            Column { HomeMotionSettingsControls(enabled = true) }
        } } }
        compose.onNodeWithText("Home background motion").assertIsOn().assertIsEnabled().performClick().assertIsOff()
        compose.onNodeWithText("Curved page transitions").assertIsOn().assertIsEnabled()
        compose.runOnIdle { assertFalse(HomeMotionSettings.chatBackgroundEnabled(isolated)) }
        compose.runOnIdle { theme.value = ThemeStyle.PAPER }
        compose.onNodeWithText("Home background motion").assertIsOff().assertIsEnabled().performClick().assertIsOn()
        compose.runOnIdle { theme.value = ThemeStyle.PRISMATIC }
        compose.onNodeWithText("Home background motion").assertIsOn().assertIsEnabled()
        compose.runOnIdle { assertEquals(before, isolated.getSharedPreferences("circle_custom", 0).all) }
    }

    @Test fun newThemeBackgroundsRenderVisibleMotionInLightAndDarkAndWrapWithoutAJump() {
        val width = 320
        val height = 640
        val palettes = listOf(
            intArrayOf(AndroidColor.WHITE, 0xff2d6586.toInt(), 0xff486477.toInt(), 0xff6657aa.toInt()),
            intArrayOf(AndroidColor.BLACK, 0xffa8d8fa.toInt(), 0xffb3c8d8.toInt(), 0xffc7bdff.toInt()))
        for (style in listOf(ThemeStyle.GRAPHITE, ThemeStyle.PAPER)) for (palette in palettes) {
            val painter = InterfaceBackgroundPainter(width.toFloat(), height.toFloat(), 1f, style,
                palette[1], palette[2], palette[3])
            fun render(phase: Float): IntArray {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                return try {
                    val canvas = AndroidCanvas(bitmap)
                    canvas.drawColor(palette[0])
                    painter.draw(canvas, phase)
                    IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
                } finally { bitmap.recycle() }
            }
            val first = render(0f)
            val later = render(3_960f / InterfaceBackgroundPattern.forStyle(style).periodMillis)
            var changed = 0
            var largestChange = 0
            for (index in first.indices) {
                val difference = maxOf(kotlin.math.abs(AndroidColor.red(first[index]) - AndroidColor.red(later[index])),
                    kotlin.math.abs(AndroidColor.green(first[index]) - AndroidColor.green(later[index])),
                    kotlin.math.abs(AndroidColor.blue(first[index]) - AndroidColor.blue(later[index])))
                if (difference > 0) changed++
                largestChange = maxOf(largestChange, difference)
            }
            assertTrue("$style must visibly change a field, not just one pixel", changed > width * height / 25)
            assertTrue("$style must render perceptible tonal motion", largestChange >= 3)
            assertArrayEquals("$style must wrap without a discontinuity", first, render(1f))
        }
    }

    @Test fun newAndExistingInstallationsKeepClassicWithoutAnOptIn() {
        isolated.getSharedPreferences("circle_custom", 0).edit().putBoolean("show_home_navigation_labels", false).commit()
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { RippleTheme { InterfaceThemePicker() } } }
        compose.onNodeWithTag("interface-theme-classic").assertIsSelected()
        compose.runOnIdle { assertEquals(ThemeStyle.CLASSIC, InterfaceTheme.current(isolated)) }
    }

    @Test fun choicesRemainReachableWithLargeTypeOnANarrowScreen() {
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.6f)) { RippleTheme {
                Column(Modifier.width(300.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(12.dp)) { InterfaceThemePicker() }
            } }
        } }
        val targetPx = with(compose.density) { 48.dp.roundToPx().toFloat() }
        // Cover Graphite to Paper and the reverse, with no scroll correction after selection.
        for (theme in ThemeStyle.entries + listOf(ThemeStyle.PAPER, ThemeStyle.GRAPHITE)) {
            val node = compose.onNodeWithTag("interface-theme-${theme.name.lowercase()}")
            node.performScrollTo().assertIsDisplayed().assert(hasClickAction())
            val before = node.fetchSemanticsNode().boundsInRoot
            node.performClick().assertIsSelected().assertIsDisplayed()
            val after = node.fetchSemanticsNode().boundsInRoot
            // boundsInRoot is clipped by the viewport and measured in pixels.
            for (bounds in listOf(before, after)) {
                assertTrue("${theme.title} needs a visible 48dp target ($targetPx px), got $bounds",
                    bounds.width >= targetPx && bounds.height >= targetPx)
            }
            assertEquals("${theme.title} moved on selection", before.top, after.top, 1f)
            assertEquals("${theme.title} resized on selection", before.bottom, after.bottom, 1f)
        }
    }

    @Test fun themeNamesAndMaterialYouFindTheActualThemeControl() {
        for (query in listOf("prismatic", "mineral", "graphite", "paper", "classic glass", "material you colors", "interface theme")) {
            assertTrue(query, SettingsSearch.find(query).any { it.id == "theme" && it.section == "theme" })
        }
    }

    @Test fun blackAccentRetainsWheelHueUntilBrightnessAndApply() {
        val black = 0xff000000.toInt()
        AppearancePreferences.setCustomAccent(isolated, black)
        val savedEffect = OverlayHazePreferences.customEffectAccent(isolated)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { RippleTheme {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { InterfaceThemePicker() }
        } } }
        compose.onNodeWithTag("appearance-material-you").performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("appearance-accent-hex")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("#000000")))
        val wheel = compose.onNodeWithTag("appearance-accent-wheel").performScrollTo()
        val size = wheel.fetchSemanticsNode().size
        // Left of center selects cyan with nonzero saturation even while RGB is still black.
        wheel.performTouchInput { click(Offset(size.width * .25f, size.height * .5f)) }
        val selectedHsv = wheel.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertTrue(selectedHsv, selectedHsv.startsWith("Hue 180 degrees, saturation "))
        assertFalse(selectedHsv, selectedHsv.endsWith("saturation 0 percent"))
        compose.onNodeWithTag("appearance-accent-hex")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("#000000")))
        compose.onNodeWithTag("appearance-accent-apply").assertIsNotEnabled()
        // Brightness saves only the caller-owned draft; no finished-gesture callback is needed here.
        compose.onNodeWithTag("appearance-accent-brightness").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(1f)) }
        val draftHex = compose.onNodeWithTag("appearance-accent-hex").fetchSemanticsNode()
            .config[SemanticsProperties.EditableText].text
        val draftColor = requireNotNull(AppearancePreferences.parseAccent(draftHex))
        val red = (draftColor ushr 16) and 255
        val green = (draftColor ushr 8) and 255
        val blue = draftColor and 255
        assertEquals(255, green)
        assertEquals(255, blue)
        assertTrue("Brightening black keeps the selected cyan hue", red < green)
        assertEquals(selectedHsv, wheel.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        compose.runOnIdle {
            assertEquals(black, AppearancePreferences.customAccent(isolated))
            assertEquals(savedEffect, OverlayHazePreferences.customEffectAccent(isolated))
            assertFalse(AppearancePreferences.materialYou(isolated))
        }
        compose.onNodeWithTag("appearance-accent-apply").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(draftColor, AppearancePreferences.customAccent(isolated))
            assertEquals(savedEffect, OverlayHazePreferences.customEffectAccent(isolated))
        }
        compose.onNodeWithTag("appearance-accent-apply").assertIsNotEnabled()
        compose.onNodeWithTag("appearance-accent-hex")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(draftHex)))
    }
}
