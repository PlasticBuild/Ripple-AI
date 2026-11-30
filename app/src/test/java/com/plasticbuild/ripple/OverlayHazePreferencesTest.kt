package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayHazePreferencesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)
    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun absentDefaultsAreEnabledAnd600msWithoutWrites() {
        assertTrue(OverlayHazePreferences.optionalCtsRipple(context))
        assertTrue(OverlayHazePreferences.ctsEdgeLighting(context))
        assertTrue(OverlayHazePreferences.assistantRipple(context))
        assertTrue(OverlayHazePreferences.assistantEdgeLighting(context))
        assertEquals(600, OverlayHazePreferences.speedMillis(context))
        assertTrue(OverlayHazePreferences.optionalCtsRipple(null))
        assertEquals(600, OverlayHazePreferences.speedMillis(null))
        OverlayHazePreferences.setOptionalCtsRipple(context, true)
        OverlayHazePreferences.setCtsEdgeLighting(context, true)
        OverlayHazePreferences.setAssistantRipple(context, true)
        OverlayHazePreferences.setAssistantEdgeLighting(context, true)
        OverlayHazePreferences.setSpeedMillis(context, 600)
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun malformedValuesFallBackWithoutMigrationWrites() {
        prefs.edit().putString(OverlayHazePreferences.CTS_RIPPLE_KEY, "bad")
            .putBoolean(OverlayHazePreferences.SPEED_KEY, false)
            .putInt(OverlayHazePreferences.CTS_EDGE_LIGHTING_KEY, 1)
            .putString(OverlayHazePreferences.ASSISTANT_RIPPLE_KEY, "bad")
            .putInt(OverlayHazePreferences.ASSISTANT_EDGE_LIGHTING_KEY, 1).commit()
        val before = prefs.all.toMap()
        assertTrue(OverlayHazePreferences.optionalCtsRipple(context))
        assertEquals(600, OverlayHazePreferences.speedMillis(context))
        assertTrue(OverlayHazePreferences.ctsEdgeLighting(context))
        assertTrue(OverlayHazePreferences.assistantRipple(context))
        assertTrue(OverlayHazePreferences.assistantEdgeLighting(context))
        assertEquals(before, prefs.all)
    }

    @Test fun intensityDefaultsAndMalformedReadsDoNotWritePreferences() {
        assertEquals(100, OverlayHazePreferences.edgeIntensity(null))
        assertEquals(100, OverlayHazePreferences.rippleIntensity(context))
        assertTrue(OverlayHazePreferences.edgeBreathing(context))
        OverlayHazePreferences.setEdgeIntensity(context, 100)
        OverlayHazePreferences.setRippleIntensity(context, 100)
        OverlayHazePreferences.setEdgeBreathing(context, true)
        assertTrue(prefs.all.isEmpty())
        prefs.edit().putString(OverlayHazePreferences.EDGE_INTENSITY_KEY, "bad")
            .putBoolean(OverlayHazePreferences.RIPPLE_INTENSITY_KEY, false)
            .putInt(OverlayHazePreferences.EDGE_BREATHING_KEY, 1).commit()
        val before = prefs.all.toMap()
        assertEquals(100, OverlayHazePreferences.edgeIntensity(context))
        assertEquals(100, OverlayHazePreferences.rippleIntensity(context))
        assertTrue(OverlayHazePreferences.edgeBreathing(context))
        assertEquals(before, prefs.all)
    }

    @Test fun intensityBoundsAndIndependentChoicesPreserveEnabledEffects() {
        OverlayHazePreferences.setEdgeIntensity(context, Int.MAX_VALUE)
        OverlayHazePreferences.setRippleIntensity(context, Int.MIN_VALUE)
        val state = OverlayHazePreferences.read(context)
        assertEquals(200, state.edgeIntensity)
        assertEquals(0, state.rippleIntensity)
        assertTrue(state.optionalCtsRipple)
        assertTrue(state.assistantRipple)
        assertFalse(state.options(false).ripple)
        assertFalse(state.options(true).ripple)
        assertTrue(state.options(false).edgeLighting)
        OverlayHazePreferences.setEdgeIntensity(context, 0)
        val zero = OverlayHazePreferences.read(context)
        assertFalse(zero.options(false).needsClock(true, true))
        assertFalse(zero.options(true).needsClock(true, true))
        OverlayHazePreferences.setRippleIntensity(context, 150)
        OverlayHazePreferences.setEdgeBreathing(context, false)
        assertTrue(OverlayHazePreferences.read(context).options(true).ripple)
        assertEquals(0, OverlayHazePreferences.edgeIntensity(context))
        assertFalse(OverlayHazePreferences.edgeBreathing(context))
    }

    @Test fun readAndWriteDurationsClampAt100And5000ms() {
        prefs.edit().putInt(OverlayHazePreferences.SPEED_KEY, Int.MIN_VALUE).commit()
        assertEquals(100, OverlayHazePreferences.speedMillis(context))
        OverlayHazePreferences.setSpeedMillis(context, Int.MAX_VALUE)
        assertEquals(5_000, prefs.getInt(OverlayHazePreferences.SPEED_KEY, -1))
        OverlayHazePreferences.setSpeedMillis(context, -500)
        assertEquals(100, prefs.getInt(OverlayHazePreferences.SPEED_KEY, -1))
    }

    @Test fun switchingRipplePreservesOtherAppearanceAndPrivacyChoices() {
        prefs.edit().putBoolean("local_only", true).putString("main_chat_id", "retained")
            .putInt(AppearancePreferences.ACCENT_KEY, 0xff127954.toInt()).commit()
        OverlayHazePreferences.setOptionalCtsRipple(context, false)
        OverlayHazePreferences.setSpeedMillis(context, 1_400)
        assertFalse(OverlayHazePreferences.read(context).optionalCtsRipple)
        assertEquals(1_400, OverlayHazePreferences.read(context).speedMillis)
        assertTrue(prefs.getBoolean("local_only", false))
        assertEquals("retained", prefs.getString("main_chat_id", null))
        assertEquals(0xff127954.toInt(), prefs.getInt(AppearancePreferences.ACCENT_KEY, 0))
    }

    @Test fun everyContextKeepsItsIndependentWaveAndEdgeCombination() {
        for (ctsWave in listOf(false, true)) for (ctsEdge in listOf(false, true))
            for (assistantWave in listOf(false, true)) for (assistantEdge in listOf(false, true)) {
                val state = OverlayHazeState(ctsWave, 2_100, ctsEdge, assistantWave, assistantEdge)
                assertEquals(OverlayHazeOptions(ctsWave, ctsEdge, 2_100), state.options(false))
                assertEquals(OverlayHazeOptions(assistantWave, assistantEdge, 2_100), state.options(true))
            }
    }

    @Test fun savedRippleSpeedAppliesToBothContextsWithoutChangingTheirIndependentToggles() {
        OverlayHazePreferences.setOptionalCtsRipple(context, false)
        OverlayHazePreferences.setAssistantEdgeLighting(context, false)
        OverlayHazePreferences.setSpeedMillis(context, 1_375)
        val before = prefs.all.toMap()
        val state = OverlayHazePreferences.read(context)
        assertEquals(1_375, state.options(false).durationMillis)
        assertEquals(1_375, state.options(true).durationMillis)
        assertFalse(state.options(false).ripple)
        assertTrue(state.options(true).ripple)
        assertTrue(state.options(false).edgeLighting)
        assertFalse(state.options(true).edgeLighting)
        assertEquals(before, prefs.all)
    }

    @Test fun bothDisabledAndReducedMotionDoNotStartADrawClock() {
        for (wave in listOf(false, true)) for (edge in listOf(false, true)) for (session in listOf(false, true)) {
            val options = OverlayHazeOptions(wave, edge, 900)
            assertFalse(options.needsClock(false, session))
            assertEquals(wave && session, options.needsClock(true, session))
        }
    }

    @Test fun assistantAndCtsSettersNeverChangeEachOthersChoices() {
        OverlayHazePreferences.setOptionalCtsRipple(context, false)
        OverlayHazePreferences.setAssistantEdgeLighting(context, false)
        assertFalse(OverlayHazePreferences.optionalCtsRipple(context))
        assertTrue(OverlayHazePreferences.ctsEdgeLighting(context))
        assertTrue(OverlayHazePreferences.assistantRipple(context))
        assertFalse(OverlayHazePreferences.assistantEdgeLighting(context))
        OverlayHazePreferences.setCtsEdgeLighting(context, false)
        OverlayHazePreferences.setAssistantRipple(context, false)
        assertEquals(OverlayHazeState(false, 600, false, false, false), OverlayHazePreferences.read(context))
    }

    @Test fun overlayColorsDefaultLinkedWithIndependentOceanWithoutWrites() {
        val before = prefs.all.toMap()
        assertTrue(OverlayHazePreferences.followAppColors(context))
        assertTrue(OverlayHazePreferences.followAppColors(null))
        assertEquals(AccentChoice.OCEAN.color, OverlayHazePreferences.customEffectAccent(context))
        assertEquals(AccentChoice.OCEAN.color, OverlayHazePreferences.customEffectAccent(null))
        assertTrue(OverlayHazePreferences.read(context).followAppColors)
        assertEquals(AccentChoice.OCEAN.color, OverlayHazePreferences.read(context).customEffectAccent)
        OverlayHazePreferences.palette(context)
        OverlayHazePreferences.setFollowAppColors(context, true)
        OverlayHazePreferences.setCustomEffectAccent(context, AccentChoice.OCEAN.color)
        assertEquals(before, prefs.all)
    }

    @Test fun malformedOverlayColorsUseDefaultsWithoutMigrationWrites() {
        prefs.edit().putString(OverlayHazePreferences.FOLLOW_APP_COLORS_KEY, "bad")
            .putBoolean(OverlayHazePreferences.CUSTOM_EFFECT_ACCENT_KEY, false).commit()
        val before = prefs.all.toMap()
        assertTrue(OverlayHazePreferences.followAppColors(context))
        assertEquals(AccentChoice.OCEAN.color, OverlayHazePreferences.customEffectAccent(context))
        assertTrue(OverlayHazePreferences.read(context).followAppColors)
        OverlayHazePreferences.palette(context)
        assertEquals(before, prefs.all)
    }

    @Test fun linkedPaletteTracksAppRolesAndRetainsCustomChoice() {
        OverlayHazePreferences.setCustomEffectAccent(context, AccentChoice.GOLD.color)
        for (mode in listOf(AppearanceMode.LIGHT, AppearanceMode.DARK)) for (dynamic in listOf(false, true))
            for (style in ThemeStyle.entries) {
                AppearancePreferences.setMode(context, mode)
                AppearancePreferences.setMaterialYou(context, dynamic)
                InterfaceTheme.set(context, style)
                AppearancePreferences.setCustomAccent(context, AccentChoice.ROSE.color)
                val before = prefs.all.toMap()
                assertEquals(OverlayHazePalette(ThemeSupport.accent(context), ThemeSupport.secondaryAccent(context),
                    ThemeSupport.tertiaryAccent(context)), OverlayHazePreferences.palette(context))
                assertEquals(AccentChoice.GOLD.color, OverlayHazePreferences.customEffectAccent(context))
                assertEquals(before, prefs.all)
            }
        AppearancePreferences.setMaterialYou(context, false)
        AppearancePreferences.setCustomAccent(context, AccentChoice.OCEAN.color)
        val ocean = OverlayHazePreferences.palette(context)
        AppearancePreferences.setCustomAccent(context, AccentChoice.ROSE.color)
        assertNotEquals(ocean, OverlayHazePreferences.palette(context))
        assertFalse(prefs.contains(OverlayHazePreferences.FOLLOW_APP_COLORS_KEY))
    }

    @Test fun unlinkedPaletteUsesSavedAccentAcrossAppPaletteChanges() {
        val seed = 0xff1732ba.toInt()
        OverlayHazePreferences.setCustomEffectAccent(context, seed and 0xffffff)
        OverlayHazePreferences.setFollowAppColors(context, false)
        for (mode in listOf(AppearanceMode.LIGHT, AppearanceMode.DARK)) for (dynamic in listOf(false, true))
            for (style in ThemeStyle.entries) {
                AppearancePreferences.setMode(context, mode)
                AppearancePreferences.setMaterialYou(context, dynamic)
                InterfaceTheme.set(context, style)
                val dark = ThemeSupport.isDark(context)
                val expected = OverlayHazePalette(AppearanceColors.primary(seed, dark),
                    AppearanceColors.secondary(seed, dark), AppearanceColors.tertiary(seed, dark))
                for (appAccent in listOf(AccentChoice.OCEAN.color, AccentChoice.ROSE.color)) {
                    AppearancePreferences.setCustomAccent(context, appAccent)
                    val before = prefs.all.toMap()
                    assertEquals(expected, OverlayHazePreferences.palette(context))
                    assertEquals(seed, OverlayHazePreferences.customEffectAccent(context))
                    assertEquals(appAccent, AppearancePreferences.customAccent(context))
                    assertEquals(before, prefs.all)
                }
            }
    }

    @Test fun relinkingRestoresSavedCustomColorWithoutTouchingOtherChoices() {
        AppearancePreferences.setCustomAccent(context, AccentChoice.VIOLET.color)
        AppearancePreferences.setMaterialYou(context, false)
        OverlayHazePreferences.setSpeedMillis(context, 1_700)
        OverlayHazePreferences.setAssistantRipple(context, false)
        prefs.edit().putBoolean("local_only", true).putString("main_chat_id", "retained").commit()
        val untouched = prefs.all.toMap()
        OverlayHazePreferences.setCustomEffectAccent(context, AccentChoice.TANGERINE.color)
        OverlayHazePreferences.setFollowAppColors(context, false)
        val independent = OverlayHazePreferences.palette(context)
        OverlayHazePreferences.setFollowAppColors(context, true)
        assertEquals(OverlayHazePalette(ThemeSupport.accent(context), ThemeSupport.secondaryAccent(context),
            ThemeSupport.tertiaryAccent(context)), OverlayHazePreferences.palette(context))
        assertEquals(AccentChoice.TANGERINE.color, OverlayHazePreferences.customEffectAccent(context))
        OverlayHazePreferences.setFollowAppColors(context, false)
        assertEquals(independent, OverlayHazePreferences.palette(context))
        untouched.forEach { (key, value) -> assertEquals("Unrelated preference $key changed", value, prefs.all[key]) }
        assertEquals(setOf(OverlayHazePreferences.FOLLOW_APP_COLORS_KEY, OverlayHazePreferences.CUSTOM_EFFECT_ACCENT_KEY),
            prefs.all.keys - untouched.keys)
    }

    @Test fun overlayColorSearchOpensItsOverlayEffectsAnchor() {
        // Build 60: overlay effects moved from Developer options to Appearance.
        // Build 72: they regrouped into the Overlay & chat effects submenu.
        val entry = SettingsSearch.entries.single { it.id == "overlayeffectcolors" }
        assertEquals("Follow app colors for overlay effects", entry.title)
        assertEquals("overlayfx", entry.category)
        assertEquals("ctsripplespeed", entry.section)
        assertEquals("overlayfx", SettingsSearch.destinationCategory(entry.category, entry.section))
        assertEquals("overlayfx", SettingsSearch.destinationCategory("appearance", entry.section))
        assertFalse(SettingsSearch.isDeveloperCategory(entry.category))
        for (query in listOf("overlay effect colors", "custom accent hex", "link Material You haze"))
            assertTrue(SettingsSearch.find(query).any { it.id == entry.id })
    }
}
