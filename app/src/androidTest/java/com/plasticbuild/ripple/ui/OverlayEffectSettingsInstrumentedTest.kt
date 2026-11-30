package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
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
class OverlayEffectSettingsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "overlay-effects-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    @Test fun assistantAndCaptureEffectsCanBeChosenIndependently() {
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { CtsRippleAppearanceSettings() }
        } } }
        val tags = listOf("cts-ripple-enabled", "cts-edge-lighting-enabled", "assistant-ripple-enabled", "assistant-edge-lighting-enabled")
        tags.forEach { compose.onNodeWithTag(it).performScrollTo().assertIsOn() }
        compose.onNodeWithTag(tags[0]).performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag(tags[3]).performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag(tags[1]).performScrollTo().assertIsOn()
        compose.onNodeWithTag(tags[2]).performScrollTo().assertIsOn()
        compose.runOnIdle {
            assertFalse(OverlayHazePreferences.optionalCtsRipple(isolated))
            assertTrue(OverlayHazePreferences.ctsEdgeLighting(isolated))
            assertTrue(OverlayHazePreferences.assistantRipple(isolated))
            assertFalse(OverlayHazePreferences.assistantEdgeLighting(isolated))
        }
    }

    @Test fun exactMillisecondSpeedRejectsInvalidInputAndKeepsSavedChoiceWithMotionOff() {
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { CtsRippleDeveloperSettings() } } }
        compose.onNodeWithTag("cts-ripple-speed").performTextReplacement("99")
        compose.onNodeWithTag("cts-ripple-speed-save").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(600, OverlayHazePreferences.speedMillis(isolated)) }
        compose.onNodeWithTag("cts-ripple-speed").performTextReplacement("1250")
        compose.onNodeWithTag("cts-ripple-speed-save").assertIsEnabled().performClick()
        compose.runOnIdle {
            InterfaceAnimations.setEnabled(isolated, false)
            assertEquals(1250, OverlayHazePreferences.speedMillis(isolated))
        }
        compose.onNodeWithTag("cts-ripple-speed-save").assertIsNotEnabled()
    }

    @Test fun rippleSpeedSliderClearAndKeyboardDoneSaveTheSharedExactDuration() {
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.fillMaxSize().padding(horizontal = 32.dp).verticalScroll(rememberScrollState())) { CtsRippleDeveloperSettings() }
        } } }
        val slider = compose.onNodeWithTag("cts-ripple-speed-slider").performScrollTo()
        slider.performTouchInput {
            val overshoot = 16.dp.toPx()
            assertTrue(overshoot > viewConfiguration.touchSlop)
            swipe(center, Offset(right + overshoot, centerY), durationMillis = 200)
        }
        compose.runOnIdle { assertEquals(5_000, OverlayHazePreferences.speedMillis(isolated)) }
        compose.onNodeWithTag("cts-ripple-speed-clear").performScrollTo().performClick()
        compose.onNodeWithTag("cts-ripple-speed-save").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(5_000, OverlayHazePreferences.speedMillis(isolated)) }
        compose.onNodeWithTag("cts-ripple-speed").performScrollTo().performTextReplacement("1375")
        compose.onNodeWithTag("cts-ripple-speed").performImeAction()
        compose.runOnIdle {
            val state = OverlayHazePreferences.read(isolated)
            assertEquals(1_375, state.options(false).durationMillis)
            assertEquals(1_375, state.options(true).durationMillis)
            assertEquals(1_375, isolated.getSharedPreferences("circle_custom", 0).getInt(OverlayHazePreferences.SPEED_KEY, -1))
        }
        compose.onNodeWithTag("cts-ripple-speed-save").performScrollTo().assertIsNotEnabled()
    }

    @Test fun ghostPillRetainsItsBoundsWhenToggled() {
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            var ghost by remember { mutableStateOf(false) }
            GhostOverlayControl(ghost, true) { ghost = it }
        } } }
        val toggle = compose.onNodeWithTag("overlay-ghost-toggle")
        toggle.assertIsOff()
        val before = toggle.fetchSemanticsNode().boundsInRoot
        toggle.performClick().assertIsOn()
        assertEquals(before, toggle.fetchSemanticsNode().boundsInRoot)
        toggle.performClick().assertIsOff()
        assertEquals(before, toggle.fetchSemanticsNode().boundsInRoot)
    }

    @Test fun intensityEndpointsPreserveTheSavedLegacyMotionPreference() {
        OverlayHazePreferences.setEdgeBreathing(isolated, false)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.fillMaxSize().padding(horizontal = 32.dp).verticalScroll(rememberScrollState())) { CtsRippleDeveloperSettings() }
        } } }
        fun dragToEndpoint(tag: String, maximum: Boolean) {
            val slider = compose.onNodeWithTag(tag).performScrollTo()
            val progress = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
            val fraction = (progress.current - progress.range.start) / (progress.range.endInclusive - progress.range.start)
            // A complete drag exercises the real onValueChangeFinished persistence callback.
            slider.performTouchInput {
                val overshoot = 16.dp.toPx()
                assertTrue("The endpoint drag clears horizontal touch slop", overshoot > viewConfiguration.touchSlop)
                val start = Offset((width * fraction).coerceIn(overshoot, width - overshoot), centerY)
                // Use one injection coordinate space. Padding keeps this beyond-track endpoint in the window.
                val end = Offset(if (maximum) right + overshoot else left - overshoot, centerY)
                swipe(start, end, durationMillis = 200)
            }
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, if (maximum) "100%" else "0%"))
        }
        fun assertSaved(edge: Int, ripple: Int, breathing: Boolean) = compose.runOnIdle {
            assertEquals(edge, OverlayHazePreferences.edgeIntensity(isolated))
            assertEquals(ripple, OverlayHazePreferences.rippleIntensity(isolated))
            assertEquals(breathing, OverlayHazePreferences.edgeBreathing(isolated))
            assertTrue(OverlayHazePreferences.ctsEdgeLighting(isolated))
            assertTrue(OverlayHazePreferences.optionalCtsRipple(isolated))
        }
        assertSaved(100, 100, false)
        for (tag in listOf("overlay-edge-intensity", "overlay-ripple-intensity")) {
            compose.onNodeWithTag(tag).performScrollTo()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "50%"))
        }
        compose.onNodeWithTag("overlay-edge-breathing").assertDoesNotExist()
        dragToEndpoint("overlay-edge-intensity", false)
        assertSaved(0, 100, false)
        dragToEndpoint("overlay-ripple-intensity", true)
        assertSaved(0, 200, false)
        dragToEndpoint("overlay-edge-intensity", true)
        assertSaved(200, 200, false)
        dragToEndpoint("overlay-ripple-intensity", false)
        assertSaved(200, 0, false)
    }

    @Test fun effectWheelKeepsItsDraftUntilApplyAndDoesNotChangeAppAccent() {
        val savedEffect = OverlayHazePreferences.customEffectAccent(isolated)
        val savedApp = AccentChoice.ROSE.color
        AppearancePreferences.setCustomAccent(isolated, savedApp)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { CtsRippleDeveloperSettings() }
        } } }
        compose.onNodeWithTag("overlay-effect-follow-app-colors").performScrollTo().assertIsOn().performClick().assertIsOff()
        val wheel = compose.onNodeWithTag("overlay-effect-color-wheel-wheel").performScrollTo()
        val size = wheel.fetchSemanticsNode().size
        wheel.performTouchInput { click(Offset(size.width * .25f, size.height * .5f)) }
        val draftHex = compose.onNodeWithTag("overlay-effect-accent-hex").fetchSemanticsNode()
            .config[SemanticsProperties.EditableText].text
        val draftColor = requireNotNull(AppearancePreferences.parseAccent(draftHex))
        assertNotEquals(savedEffect, draftColor)
        compose.runOnIdle {
            assertEquals(savedEffect, OverlayHazePreferences.customEffectAccent(isolated))
            assertEquals(savedApp, AppearancePreferences.customAccent(isolated))
            assertFalse(OverlayHazePreferences.followAppColors(isolated))
        }
        compose.onNodeWithTag("overlay-effect-accent-apply").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(draftColor, OverlayHazePreferences.customEffectAccent(isolated))
            assertEquals(savedApp, AppearancePreferences.customAccent(isolated))
        }
        compose.onNodeWithTag("overlay-effect-accent-apply").assertIsNotEnabled()
        compose.onNodeWithTag("overlay-effect-accent-hex")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(draftHex)))
    }
}
