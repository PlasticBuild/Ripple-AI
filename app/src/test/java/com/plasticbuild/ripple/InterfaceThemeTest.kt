package com.plasticbuild.ripple

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.view.WindowManager
import androidx.core.graphics.ColorUtils
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InterfaceThemeTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)

    @Before fun clearAppearance() { prefs.edit().clear().commit() }

    @Test fun absentUnknownAndMalformedPreferencesKeepClassicWithoutMigrationWrites() {
        assertEquals(ThemeStyle.CLASSIC, InterfaceTheme.current(context))
        assertFalse(prefs.contains(InterfaceTheme.KEY))
        prefs.edit().putString(InterfaceTheme.KEY, "future-theme").commit()
        assertEquals(ThemeStyle.CLASSIC, InterfaceTheme.current(context))
        assertEquals("future-theme", prefs.getString(InterfaceTheme.KEY, null))
        prefs.edit().putInt(InterfaceTheme.KEY, 42).commit()
        assertEquals(ThemeStyle.CLASSIC, InterfaceTheme.current(context))
    }

    @Test fun selectionPersistsOnlyTheAppearanceChoice() {
        prefs.edit().putString("main_chat_id", "saved-conversation").commit()
        for (theme in ThemeStyle.entries) {
            InterfaceTheme.set(context, theme)
            assertEquals(theme, InterfaceTheme.current(context))
            assertEquals("saved-conversation", prefs.getString("main_chat_id", null))
        }
    }

    @Test fun persistedLegacyIdsAndAppearancePreferencesSurviveAllChoices() {
        val selectedFont = AppFont.entries.last()
        AppearancePreferences.setFont(context, selectedFont)
        prefs.edit().putBoolean(AppearancePreferences.MATERIAL_YOU_KEY, false)
            .putString("main_chat_id", "kept-conversation").putInt(OverlayHazePreferences.BREATHING_SPEED_KEY, 1800).commit()
        for ((id, theme) in listOf("classic" to ThemeStyle.CLASSIC, "prismatic" to ThemeStyle.PRISMATIC, "mineral" to ThemeStyle.MINERAL)) {
            prefs.edit().putString(InterfaceTheme.KEY, id).commit()
            val before = prefs.all.toMap()
            assertEquals(theme, InterfaceTheme.current(context))
            assertEquals(before, prefs.all)
        }
        val unchanged = prefs.all.filterKeys { it != InterfaceTheme.KEY }
        for (theme in ThemeStyle.entries) {
            InterfaceTheme.set(context, theme)
            assertEquals(unchanged, prefs.all.filterKeys { it != InterfaceTheme.KEY })
            assertEquals("Theme selection must never impose a font", selectedFont, AppearancePreferences.font(context))
        }
        assertEquals(listOf("classic", "prismatic", "mineral", "graphite", "paper", "studio"), ThemeStyle.entries.map { it.id })
    }

    @Test fun freshDefaultsSelectStudioAndReseedingKeepsClassic() {
        assertEquals("APPLIED", PublicReleaseDefaults.seedUnset(context).status)
        assertEquals(ThemeStyle.STUDIO, InterfaceTheme.current(context))
        InterfaceTheme.set(context, ThemeStyle.CLASSIC)
        assertEquals("APPLIED", PublicReleaseDefaults.seedUnset(context).status)
        assertEquals(ThemeStyle.CLASSIC, InterfaceTheme.current(context))
    }

    @Test fun graphiteAndPaperUseDistinctOpaqueNativeGeometryWithTheChosenAccent() {
        val density = context.resources.displayMetrics.density
        AppearancePreferences.setMaterialYou(context, false)
        AppearancePreferences.setCustomAccent(context, AccentChoice.ROSE.color)
        AppearancePreferences.setOledBlack(context, false)
        val before = prefs.all.filterKeys { it != InterfaceTheme.KEY }
        InterfaceTheme.set(context, ThemeStyle.GRAPHITE)
        val graphite = ThemeSupport.glassDrawable(context)
        assertEquals(4f * density, graphite.cornerRadius, .001f)
        assertEquals(ThemeSupport.canvasColor(context), ThemeSupport.copyGlass(context))
        assertEquals(255, Color.alpha(ThemeSupport.copyGlass(context)))
        assertFalse(ThemeSupport.allowsBlur(context))
        InterfaceTheme.set(context, ThemeStyle.PAPER)
        assertEquals(28f * density, ThemeSupport.glassDrawable(context).cornerRadius, .001f)
        assertEquals(255, Color.alpha(ThemeSupport.copyGlass(context)))
        assertFalse(ThemeSupport.allowsBlur(context))
        assertEquals(before, prefs.all.filterKeys { it != InterfaceTheme.KEY })
        assertEquals(AppearanceColors.primary(AccentChoice.ROSE.color, ThemeSupport.isDark(context)), ThemeSupport.accent(context))
    }

    @Test fun graphiteNativeKeylinesAreOpaqueAndMeetContrastAcrossColorModesAndExtremeSeeds() {
        val seeds = listOf(Color.BLACK, Color.WHITE, Color.GRAY, Color.RED, Color.GREEN,
            Color.BLUE, Color.CYAN, Color.MAGENTA, Color.YELLOW)
        for (dark in listOf(false, true)) for (dynamic in listOf(false, true)) for (oled in listOf(false, true))
            for (seed in seeds) {
                val c = configured(dark)
                AppearancePreferences.setMode(c, AppearanceMode.SYSTEM)
                AppearancePreferences.setMaterialYou(c, dynamic)
                AppearancePreferences.setCustomAccent(c, seed)
                AppearancePreferences.setOledBlack(c, oled)
                InterfaceTheme.set(c, ThemeStyle.GRAPHITE)
                val outline = ThemeSupport.glassOutline(c)
                val body = ThemeSupport.copyGlass(c)
                assertEquals(255, Color.alpha(outline))
                assertTrue("Graphite native keyline dark=$dark dynamic=$dynamic oled=$oled seed=$seed",
                    ColorUtils.calculateContrast(outline, body) >= 3.0)
            }
    }

    @Test fun classicRetainsItsExistingGradientAndContrastCalculations() {
        for (dark in listOf(false, true)) {
            val c = configured(dark)
            AppearancePreferences.setOledBlack(c, false)
            InterfaceTheme.set(c, ThemeStyle.CLASSIC)
            val surface = c.getColor(if (dark) android.R.color.system_neutral1_900 else android.R.color.system_neutral1_50)
            val accent = c.getColor(if (dark) android.R.color.system_primary_dark else android.R.color.system_primary_light)
            val body = (ThemeSupport.mix(surface, accent, if (dark) .16f else .12f) and 0xffffff) or 0xb3000000.toInt()
            assertEquals(body, ThemeSupport.copyGlass(c))
            assertEquals((ThemeSupport.mix(body, accent, .18f) and 0xffffff) or 0xc5000000.toInt(), ThemeSupport.glassTop(c))
            assertEquals((body and 0xffffff) or 0x99000000.toInt(), ThemeSupport.glassBottom(c))
            assertEquals(if (dark) 0x38ffffff else 0x88ffffff.toInt(), ThemeSupport.glassOutline(c))
            assertEquals(SettingsWindow.textColor(dark, accent), SettingsWindow.textColor(c))
        }
    }

    @Test fun newMaterialColorsUseTheCurrentPhoneTonalRolesInBothModes() {
        for (dark in listOf(false, true)) {
            val c = configured(dark)
            AppearancePreferences.setOledBlack(c, false)
            InterfaceTheme.set(c, ThemeStyle.PRISMATIC)
            val secondary = c.getColor(if (dark) android.R.color.system_secondary_dark else android.R.color.system_secondary_light)
            val tertiary = c.getColor(if (dark) android.R.color.system_tertiary_dark else android.R.color.system_tertiary_light)
            assertEquals(secondary and 0xffffff, ThemeSupport.rimCyan(c) and 0xffffff)
            assertEquals(tertiary and 0xffffff, ThemeSupport.rimViolet(c) and 0xffffff)
            assertTrue(ThemeSupport.allowsBlur(c))
            InterfaceTheme.set(c, ThemeStyle.MINERAL)
            assertEquals(c.getColor(if (dark) android.R.color.system_neutral2_800 else android.R.color.system_neutral2_100), ThemeSupport.copyGlass(c))
            assertEquals(255, Color.alpha(ThemeSupport.copyGlass(c)))
            assertEquals(ThemeSupport.glassTop(c), ThemeSupport.glassBottom(c))
            assertFalse(ThemeSupport.allowsBlur(c))
            assertEquals(0, Color.alpha(ThemeSupport.glassHighlight(c)))
        }
    }

    @Test fun newThemesKeepBodyAndWindowTextReadableOverOppositeWallpapers() {
        for (dark in listOf(false, true)) for (theme in listOf(ThemeStyle.PRISMATIC, ThemeStyle.MINERAL, ThemeStyle.GRAPHITE, ThemeStyle.PAPER)) {
            val c = configured(dark)
            InterfaceTheme.set(c, theme)
            val ink = SettingsWindow.textColor(c)
            for (blur in listOf(false, true)) for (stop in SettingsWindow.backgroundColors(c, blur)) {
                for (backdrop in listOf(Color.BLACK, Color.WHITE, Color.BLUE, Color.RED)) {
                    assertTrue("$theme window contrast", ColorUtils.calculateContrast(ink, ColorUtils.compositeColors(stop, backdrop)) >= 4.5)
                }
            }
            for (stop in listOf(ThemeSupport.glassTop(c), ThemeSupport.copyGlass(c), ThemeSupport.glassBottom(c))) {
                for (backdrop in listOf(Color.BLACK, Color.WHITE)) {
                    assertTrue("$theme body contrast", ColorUtils.calculateContrast(ThemeSupport.text(c), ColorUtils.compositeColors(stop, backdrop)) >= 4.5)
                }
            }
        }
    }

    @Test fun nativeDrawablesKeepMutableCornerRadiusContract() {
        for (style in ThemeStyle.entries) {
            InterfaceTheme.set(context, style)
            val drawable: GradientDrawable = ThemeSupport.glassDrawable(context)
            drawable.cornerRadius = 19f
            drawable.setBounds(0, 0, 80, 48)
            drawable.draw(Canvas())
            assertEquals(19f, drawable.cornerRadius, 0f)
        }
    }

    @Test fun attachedWindowUpdatesThemeAndStopsObservingAfterRelease() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val window = SettingsWindow.install(activity)
        window.onViewAttachedToWindow(activity.window.decorView)
        assertTrue(showsWallpaper(activity))
        InterfaceTheme.set(activity, ThemeStyle.MINERAL)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(showsWallpaper(activity))
        InterfaceTheme.set(activity, ThemeStyle.PRISMATIC)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(showsWallpaper(activity))
        window.release()
        InterfaceTheme.set(activity, ThemeStyle.MINERAL)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Released window must not react to future changes", showsWallpaper(activity))
        controller.pause().stop().destroy()
    }

    @Test fun closeControlRetainsBoundsClickAndGlyphSemanticsAcrossMaterials() {
        var clicked = 0
        val button = CloseButton(context, { clicked++ }, false)
        button.layout(0, 0, 48, 48)
        for (style in ThemeStyle.entries) {
            InterfaceTheme.set(context, style)
            button.draw(Canvas())
            assertEquals(48, button.width)
            assertEquals(48, button.height)
            assertEquals("Close", button.contentDescription)
            assertTrue(button.performClick())
        }
        assertEquals(ThemeStyle.entries.size, clicked)
        assertEquals("More options", CloseButton(context, {}, true).contentDescription)
    }

    @Test @Config(sdk = [29])
    fun android10Api29AllThemesInitializeDrawAndKeepReadableFallbackWithoutTonalResources() {
        assertEquals(29, android.os.Build.VERSION.SDK_INT)
        for (dark in listOf(false, true)) for (style in ThemeStyle.entries) {
            val c = configured(dark)
            InterfaceTheme.set(c, style)
            ThemeSupport.initialize(c)
            // Android 10 has no system_accent/neutral tonal resource set.
            assertEquals(if (dark) 0xffb3c8d8.toInt() else 0xff486477.toInt(), ThemeSupport.secondaryAccent(c))
            assertEquals(if (dark) 0xffc7bdff.toInt() else 0xff6657aa.toInt(), ThemeSupport.tertiaryAccent(c))
            val drawable = ThemeSupport.glassDrawable(c)
            drawable.setBounds(0, 0, 120, 48)
            drawable.cornerRadius = 16f
            drawable.draw(Canvas())
            for (overflow in listOf(false, true)) {
                CloseButton(c, {}, overflow).apply {
                    layout(0, 0, 48, 48)
                    draw(Canvas())
                }
            }
            val ink = SettingsWindow.textColor(c)
            for (stop in SettingsWindow.backgroundColors(c, false)) {
                for (backdrop in listOf(Color.BLACK, Color.WHITE)) {
                    assertTrue("API29 $style dark=$dark fallback contrast",
                        ColorUtils.calculateContrast(ink, ColorUtils.compositeColors(stop, backdrop)) >= 4.5)
                }
            }
        }
        // Also exercise the real window installation branch, which must not call
        // Android 12 cross-window blur APIs on the app's minimum supported SDK.
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            for (style in ThemeStyle.entries) {
                InterfaceTheme.set(activity, style)
                val window = SettingsWindow.install(activity)
                try {
                    window.onViewAttachedToWindow(activity.window.decorView)
                    assertEquals(style == ThemeStyle.CLASSIC || style == ThemeStyle.PRISMATIC, showsWallpaper(activity))
                } finally { window.release() }
            }
        } finally { controller.pause().stop().destroy() }
    }

    private fun configured(dark: Boolean): Context {
        val config = Configuration(context.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        return context.createConfigurationContext(config)
    }

    private fun showsWallpaper(activity: Activity) =
        activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER != 0
}
