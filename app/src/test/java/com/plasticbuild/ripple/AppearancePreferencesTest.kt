package com.plasticbuild.ripple

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import com.plasticbuild.ripple.ui.theme.rippleColorScheme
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
class AppearancePreferencesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)
    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun defaultAndMalformedAppearanceUsesSystemAndMaterialYouWithoutWrites() {
        assertEquals(AppearanceMode.SYSTEM, AppearancePreferences.mode(context))
        assertTrue(AppearancePreferences.materialYou(context))
        assertTrue(AppearancePreferences.oledBlack(context))
        assertTrue(AppearancePreferences.read(context).oledBlack)
        assertTrue(AppearanceState().oledBlack)
        assertTrue(AppearancePreferences.oledBlack(null))
        assertEquals(AccentChoice.OCEAN.color, AppearancePreferences.customAccent(context))
        assertEquals(ThemeStyle.CLASSIC, InterfaceTheme.current(context))
        AppearancePreferences.setOledBlack(context, true)
        assertTrue(prefs.all.isEmpty())
        prefs.edit().putString(AppearancePreferences.MODE_KEY, "future-mode")
            .putString(AppearancePreferences.MATERIAL_YOU_KEY, "wrong-type")
            .putString(AppearancePreferences.OLED_BLACK_KEY, "wrong-type")
            .putString(AppearancePreferences.ACCENT_KEY, "wrong-type").commit()
        assertEquals(AppearanceMode.SYSTEM, AppearancePreferences.mode(context))
        assertTrue(AppearancePreferences.materialYou(context))
        assertTrue(AppearancePreferences.oledBlack(context))
        assertEquals("wrong-type", prefs.getString(AppearancePreferences.OLED_BLACK_KEY, null))
        assertEquals(AccentChoice.OCEAN.color, AppearancePreferences.customAccent(context))
        assertEquals("future-mode", prefs.getString(AppearancePreferences.MODE_KEY, null))
        prefs.edit().putInt(AppearancePreferences.MODE_KEY, 1).commit()
        assertEquals(AppearanceMode.SYSTEM, AppearancePreferences.mode(context))
    }

    @Test fun savedBlackChoicesAndExplicitOverridesSurviveModeChanges() {
        prefs.edit().putString("main_chat_id", "saved-chat").commit()
        for (saved in listOf(false, true)) {
            prefs.edit().putBoolean(AppearancePreferences.OLED_BLACK_KEY, saved).commit()
            for (mode in AppearanceMode.entries) {
                AppearancePreferences.setMode(context, mode)
                assertEquals(saved, AppearancePreferences.oledBlack(context))
                assertEquals(saved, AppearancePreferences.read(context).oledBlack)
                assertEquals(saved, prefs.getBoolean(AppearancePreferences.OLED_BLACK_KEY, !saved))
                assertEquals(mode, AppearancePreferences.mode(context))
            }
            AppearancePreferences.setOledBlack(context, !saved)
            assertEquals(!saved, AppearancePreferences.oledBlack(context))
            assertEquals(!saved, prefs.getBoolean(AppearancePreferences.OLED_BLACK_KEY, saved))
            assertEquals(AppearanceMode.DARK, AppearancePreferences.mode(context))
            assertEquals("saved-chat", prefs.getString("main_chat_id", null))
        }
    }

    @Test fun defaultBlackBackingsApplyOnlyInEffectiveDarkModeWithoutSavingTheChoice() {
        for (systemDark in listOf(false, true)) for (mode in AppearanceMode.entries) {
            val c = configured(systemDark)
            AppearancePreferences.setMode(c, mode)
            val dark = mode.isDark(systemDark)
            val actual = rippleColorScheme(c)
            val regular = rippleColorScheme(c, oledBlack = false)
            assertTrue(AppearancePreferences.oledBlack(c))
            assertEquals(dark, ThemeSupport.isOledBlack(c))
            assertFalse(prefs.contains(AppearancePreferences.OLED_BLACK_KEY))
            assertEquals(mode, AppearancePreferences.mode(c))
            if (dark) {
                assertEquals(Color.BLACK, actual.background.toArgb())
                assertEquals(Color.BLACK, actual.surface.toArgb())
                assertEquals(Color.BLACK, ThemeSupport.canvasColor(c))
            } else {
                assertEquals(regular.background, actual.background)
                assertEquals(regular.surface, actual.surface)
            }
        }
    }

    @Test fun forcedModesUseTheSamePhoneRolesInComposeNativeAndEveryDesign() {
        for (systemDark in listOf(false, true)) for (mode in AppearanceMode.entries) for (style in ThemeStyle.entries) {
            val c = configured(systemDark)
            AppearancePreferences.setMode(c, mode)
            InterfaceTheme.set(c, style)
            val dark = when (mode) { AppearanceMode.SYSTEM -> systemDark; AppearanceMode.LIGHT -> false; AppearanceMode.DARK -> true }
            assertEquals("$mode systemDark=$systemDark", dark, ThemeSupport.isDark(c))
            assertEquals(if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar, ThemeSupport.fullTheme(c))
            assertEquals(if (dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert, ThemeSupport.dialogTheme(c))
            val phonePrimary = c.getColor(if (dark) android.R.color.system_primary_dark else android.R.color.system_primary_light)
            val phoneSecondary = c.getColor(if (dark) android.R.color.system_secondary_dark else android.R.color.system_secondary_light)
            val phoneTertiary = c.getColor(if (dark) android.R.color.system_tertiary_dark else android.R.color.system_tertiary_light)
            assertEquals(phoneSecondary, ThemeSupport.secondaryAccent(c))
            assertEquals(phoneTertiary, ThemeSupport.tertiaryAccent(c))
            assertEquals(if (style == ThemeStyle.MINERAL) ThemeSupport.mix(phonePrimary, phoneSecondary, .18f) else phonePrimary, ThemeSupport.accent(c))
            val compose = rippleColorScheme(c)
            assertEquals(ThemeSupport.accent(c), compose.primary.toArgb())
            assertEquals(phoneSecondary, compose.secondary.toArgb())
            assertEquals(phoneTertiary, compose.tertiary.toArgb())
        }
    }

    @Test fun customAccentSurvivesMaterialYouAndModeChangesWithoutChangingOtherPreferences() {
        prefs.edit().putString("main_chat_id", "saved-chat").putBoolean("online_help_enabled", false).commit()
        AppearancePreferences.setCustomAccent(context, 0x127954ab)
        assertEquals(0xff7954ab.toInt(), AppearancePreferences.customAccent(context))
        AppearancePreferences.setMaterialYou(context, false)
        val first = ThemeSupport.accent(context)
        AppearancePreferences.setCustomAccent(context, AccentChoice.ROSE.color)
        assertNotEquals(first, ThemeSupport.accent(context))
        for (mode in AppearanceMode.entries) {
            AppearancePreferences.setMode(context, mode)
            AppearancePreferences.setMaterialYou(context, true)
            assertEquals(AccentChoice.ROSE.color, AppearancePreferences.customAccent(context))
            AppearancePreferences.setMaterialYou(context, false)
            assertEquals(AccentChoice.ROSE.color, AppearancePreferences.customAccent(context))
        }
        assertEquals("saved-chat", prefs.getString("main_chat_id", null))
        assertFalse(prefs.getBoolean("online_help_enabled", true))
        assertEquals(5, prefs.all.size)
    }

    @Test fun everyCustomAccentAndExtremeSeedKeepsGlassAndColorRolesReadable() {
        val seeds = AccentChoice.entries.map { it.color } + listOf(Color.BLACK, Color.WHITE, Color.RED, Color.GREEN, Color.BLUE)
        AppearancePreferences.setMaterialYou(context, false)
        for (dark in listOf(false, true)) for (style in ThemeStyle.entries) for (seed in seeds) {
            val c = configured(!dark) // Exercise the forced override against the opposite real mode.
            AppearancePreferences.setMode(c, if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT)
            AppearancePreferences.setCustomAccent(c, seed)
            InterfaceTheme.set(c, style)
            val scheme = rippleColorScheme(c)
            assertEquals(ThemeSupport.accent(c), scheme.primary.toArgb())
            for ((ink, surface) in listOf(scheme.onPrimary to scheme.primary, scheme.onSecondary to scheme.secondary,
                scheme.onTertiary to scheme.tertiary, scheme.onSurface to scheme.surface,
                scheme.onPrimaryContainer to scheme.primaryContainer, scheme.onSecondaryContainer to scheme.secondaryContainer,
                scheme.onTertiaryContainer to scheme.tertiaryContainer)) {
                assertTrue("$style dark=$dark seed=$seed Compose contrast", ColorUtils.calculateContrast(ink.toArgb(), surface.toArgb()) >= 4.5)
            }
            for (blur in listOf(false, true)) for (stop in SettingsWindow.backgroundColors(c, blur)) {
                for (wallpaper in listOf(Color.BLACK, Color.WHITE, Color.RED, Color.BLUE)) {
                    assertTrue("$style dark=$dark native settings contrast", ColorUtils.calculateContrast(
                        SettingsWindow.textColor(c), ColorUtils.compositeColors(stop, wallpaper)) >= 4.5)
                }
            }
            if (style != ThemeStyle.CLASSIC) for (stop in listOf(ThemeSupport.glassTop(c), ThemeSupport.copyGlass(c), ThemeSupport.glassBottom(c))) {
                for (backdrop in listOf(Color.BLACK, Color.WHITE)) assertTrue("$style body contrast",
                    ColorUtils.calculateContrast(ThemeSupport.text(c), ColorUtils.compositeColors(stop, backdrop)) >= 4.5)
            }
        }
    }

    @Test fun changedSystemColorResourcesAreReadAgainAndCustomModeIgnoresThem() {
        val c = configured(false)
        val changes = mutableMapOf<Int, Int>()
        @Suppress("DEPRECATION")
        val resources = object : Resources(c.assets, c.resources.displayMetrics, Configuration(c.resources.configuration)) {
            override fun getColor(id: Int, theme: Resources.Theme?): Int = changes[id] ?: c.resources.getColor(id, theme)
        }
        val changingPhone = object : ContextWrapper(c) { override fun getResources(): Resources = resources }
        for (style in ThemeStyle.entries) {
            InterfaceTheme.set(changingPhone, style)
            AppearancePreferences.setMaterialYou(changingPhone, true)
            changes[android.R.color.system_primary_light] = 0xff81478d.toInt()
            changes[android.R.color.system_secondary_light] = 0xff655c72.toInt()
            val before = ThemeSupport.accent(changingPhone)
            assertEquals(before, rippleColorScheme(changingPhone).primary.toArgb())
            changes[android.R.color.system_primary_light] = 0xff1e6c51.toInt()
            changes[android.R.color.system_secondary_light] = 0xff4a6359.toInt()
            assertNotEquals(before, ThemeSupport.accent(changingPhone))
            assertEquals(ThemeSupport.accent(changingPhone), rippleColorScheme(changingPhone).primary.toArgb())
            AppearancePreferences.setMaterialYou(changingPhone, false)
            val custom = ThemeSupport.accent(changingPhone)
            changes[android.R.color.system_primary_light] = Color.RED
            changes[android.R.color.system_secondary_light] = Color.BLUE
            assertEquals(custom, ThemeSupport.accent(changingPhone))
            assertEquals(custom, rippleColorScheme(changingPhone).primary.toArgb())
        }
    }

    @Test fun oledBlackChangesOnlyDarkBackingsAndRetainsAccentsAndReadableControls() {
        for (systemDark in listOf(false, true)) for (mode in AppearanceMode.entries)
            for (materialYou in listOf(false, true)) for (style in ThemeStyle.entries) {
                val c = configured(systemDark)
                AppearancePreferences.setMode(c, mode)
                AppearancePreferences.setMaterialYou(c, materialYou)
                AppearancePreferences.setCustomAccent(c, AccentChoice.ROSE.color)
                InterfaceTheme.set(c, style)
                AppearancePreferences.setOledBlack(c, false)
                val original = rippleColorScheme(c)
                val originalCanvas = ThemeSupport.canvasColor(c)
                val originalGlass = ThemeSupport.copyGlass(c)
                val originalBlur = ThemeSupport.allowsBlur(c)
                val originalAccent = ThemeSupport.accent(c)
                AppearancePreferences.setOledBlack(c, true)
                assertTrue(AppearancePreferences.read(c).oledBlack)
                assertEquals(mode.isDark(systemDark), ThemeSupport.isOledBlack(c))
                val oled = rippleColorScheme(c)
                assertEquals(original.primary, oled.primary); assertEquals(original.secondary, oled.secondary)
                assertEquals(original.tertiary, oled.tertiary); assertEquals(original.onPrimary, oled.onPrimary)
                assertEquals(originalAccent, ThemeSupport.accent(c))
                if (mode.isDark(systemDark)) {
                    assertEquals(Color.BLACK, oled.background.toArgb()); assertEquals(Color.BLACK, oled.surface.toArgb())
                    assertEquals(Color.BLACK, oled.surfaceContainerLowest.toArgb()); assertEquals(Color.BLACK, oled.surfaceDim.toArgb())
                    assertEquals(Color.BLACK, ThemeSupport.canvasColor(c))
                    assertEquals(Color.BLACK, ThemeSupport.copyGlass(c)); assertEquals(Color.BLACK, ThemeSupport.glassTop(c)); assertEquals(Color.BLACK, ThemeSupport.glassBottom(c))
                    assertFalse(ThemeSupport.allowsBlur(c))
                    for (blur in listOf(false, true)) for (stop in SettingsWindow.backgroundColors(c, blur)) assertEquals(Color.BLACK, stop)
                    for (surface in listOf(oled.background, oled.surface, oled.surfaceContainerLow, oled.surfaceContainer,
                        oled.surfaceContainerHigh, oled.surfaceContainerHighest))
                        assertTrue("OLED $style $materialYou readable control", ColorUtils.calculateContrast(oled.onSurface.toArgb(), surface.toArgb()) >= 4.5)
                    assertTrue(ColorUtils.calculateContrast(oled.onSurfaceVariant.toArgb(), oled.surfaceVariant.toArgb()) >= 4.5)
                } else {
                    assertEquals(original.background, oled.background); assertEquals(original.surface, oled.surface)
                    assertEquals(original.surfaceContainerHighest, oled.surfaceContainerHighest)
                    assertEquals(originalCanvas, ThemeSupport.canvasColor(c)); assertEquals(originalGlass, ThemeSupport.copyGlass(c))
                    assertEquals(originalBlur, ThemeSupport.allowsBlur(c))
                }
                AppearancePreferences.setOledBlack(c, false)
                assertEquals(originalCanvas, ThemeSupport.canvasColor(c)); assertEquals(originalGlass, ThemeSupport.copyGlass(c))
                assertEquals(originalBlur, ThemeSupport.allowsBlur(c))
                assertEquals(mode, AppearancePreferences.mode(c)); assertEquals(materialYou, AppearancePreferences.materialYou(c))
                assertEquals(AccentChoice.ROSE.color, AppearancePreferences.customAccent(c)); assertEquals(style, InterfaceTheme.current(c))
            }
    }

    @Test fun attachedNativeWindowTogglesOledAndRestoresItsPreviousWallpaperAndBackground() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        AppearancePreferences.setMode(activity, AppearanceMode.DARK)
        try {
            for (style in ThemeStyle.entries) {
                InterfaceTheme.set(activity, style)
                AppearancePreferences.setOledBlack(activity, false)
                val window = SettingsWindow.install(activity)
                window.onViewAttachedToWindow(activity.window.decorView)
                fun colors() = (activity.window.decorView.background as GradientDrawable).colors!!.toList()
                fun wallpaper() = activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER != 0
                val before = colors(); val wallpaperBefore = wallpaper()
                try {
                    AppearancePreferences.setOledBlack(activity, true)
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(listOf(Color.BLACK, Color.BLACK, Color.BLACK), colors())
                    assertFalse(wallpaper())
                    AppearancePreferences.setOledBlack(activity, false)
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(before, colors()); assertEquals(wallpaperBefore, wallpaper())
                    window.release()
                    AppearancePreferences.setOledBlack(activity, true)
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals("Released OLED listener must not repaint", before, colors())
                } finally { window.release(); AppearancePreferences.setOledBlack(activity, false) }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun attachedNativeWindowUpdatesModeAndAccentAndReleasesItsListener() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        AppearancePreferences.setOledBlack(activity, false)
        val window = SettingsWindow.install(activity)
        window.onViewAttachedToWindow(activity.window.decorView)
        fun colors() = (activity.window.decorView.background as GradientDrawable).colors!!.toList()
        try {
            AppearancePreferences.setMode(activity, AppearanceMode.LIGHT)
            AppearancePreferences.setMaterialYou(activity, false)
            AppearancePreferences.setCustomAccent(activity, AccentChoice.OCEAN.color)
            shadowOf(Looper.getMainLooper()).idle()
            val light = colors()
            AppearancePreferences.setMode(activity, AppearanceMode.DARK)
            shadowOf(Looper.getMainLooper()).idle()
            val dark = colors()
            assertNotEquals(light, dark)
            AppearancePreferences.setCustomAccent(activity, AccentChoice.ROSE.color)
            shadowOf(Looper.getMainLooper()).idle()
            val rose = colors()
            assertNotEquals(dark, rose)
            window.release()
            AppearancePreferences.setMode(activity, AppearanceMode.LIGHT)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(rose, colors())
        } finally { window.release(); controller.pause().stop().destroy() }
    }

    @Test @Config(sdk = [29]) fun customAndSystemDefaultsWorkWithoutDynamicResourcesOnAndroid10() {
        for (dark in listOf(false, true)) {
            val c = configured(!dark)
            AppearancePreferences.setMaterialYou(c, true)
            AppearancePreferences.setMode(c, if (dark) AppearanceMode.DARK else AppearanceMode.LIGHT)
            assertEquals(dark, ThemeSupport.isDark(c))
            assertEquals(ThemeSupport.accent(c), rippleColorScheme(c).primary.toArgb())
            AppearancePreferences.setMaterialYou(c, false)
            AppearancePreferences.setCustomAccent(c, AccentChoice.TEAL.color)
            assertEquals(ThemeSupport.accent(c), rippleColorScheme(c).primary.toArgb())
            AppearancePreferences.setOledBlack(c, true)
            assertEquals(dark, ThemeSupport.isOledBlack(c))
            if (dark) assertEquals(Color.BLACK, rippleColorScheme(c).background.toArgb())
            AppearancePreferences.setOledBlack(c, false)
        }
    }

    @Test fun hexAcceptsOnlyOpaqueSixDigitRgbColors() {
        assertEquals(AccentChoice.OCEAN.color, AppearancePreferences.parseAccent(" #2d6586 "))
        assertEquals(Color.WHITE, AppearancePreferences.parseAccent("FFFFFF"))
        for (invalid in listOf("", "#123", "#11223344", "#GG2233", "red")) assertNull(AppearancePreferences.parseAccent(invalid))
        assertEquals("#2D6586", AppearancePreferences.accentHex(AccentChoice.OCEAN.color))
    }

    @Test fun appFontDefaultsAndMalformedValuesNeverWritePreferences() {
        assertEquals(AppFont.SYSTEM, AppFont.DEFAULT)
        assertEquals(AppFont.SYSTEM, AppearanceState().font)
        assertEquals(AppFont.SYSTEM, AppearancePreferences.font(null))
        assertEquals(AppFont.SYSTEM, AppearancePreferences.read(context).font)
        assertTrue(prefs.all.isEmpty())
        for (value in listOf("future-font", "", "AUX_MONO", "aux_mono")) {
            prefs.edit().putString(AppearancePreferences.FONT_KEY, value).commit()
            val before = prefs.all.toMap()
            assertEquals(AppFont.SYSTEM, AppearancePreferences.font(context))
            assertEquals(before, prefs.all)
        }
        prefs.edit().putInt(AppearancePreferences.FONT_KEY, 17).commit()
        assertEquals(AppFont.SYSTEM, AppearancePreferences.font(context))
        assertEquals(17, prefs.getInt(AppearancePreferences.FONT_KEY, 0))
    }

    @Test fun retiredAuxMonoSelectionUsesSystemWithoutChangingSavedOrUnrelatedPreferences() {
        prefs.edit().putString(AppearancePreferences.FONT_KEY, "aux_mono")
            .putString("main_chat_id", "legacy-font-test-chat")
            .putBoolean("online_help_enabled", false)
            .putString(AppearancePreferences.MODE_KEY, AppearanceMode.DARK.id)
            .putBoolean(AppearancePreferences.OLED_BLACK_KEY, true).commit()
        val before = prefs.all.toMap()
        assertEquals(AppFont.SYSTEM, AppFont.fromId("aux_mono"))
        assertEquals(AppFont.SYSTEM, AppearancePreferences.font(context))
        assertEquals(AppFont.SYSTEM, AppearancePreferences.read(context).font)
        assertFalse(AppFont.entries.any { it.id == "aux_mono" })
        assertEquals(before, prefs.all)
    }

    @Test fun appFontChoicesPersistNotifyAndKeepChatPrivacyAndAppearanceState() {
        prefs.edit().putString("main_chat_id", "font-test-chat")
            .putBoolean("online_help_enabled", false)
            .putString(AppearancePreferences.MODE_KEY, AppearanceMode.DARK.id)
            .putBoolean(AppearancePreferences.OLED_BLACK_KEY, true).commit()
        val unrelated = prefs.all.toMap()
        val changed = mutableListOf<String?>()
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changed += key }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            for (font in AppFont.entries) {
                AppearancePreferences.setFont(context, font)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(font, AppearancePreferences.font(context))
                assertEquals(font, AppearancePreferences.read(context).font)
                assertEquals(font.id, prefs.getString(AppearancePreferences.FONT_KEY, null))
                assertEquals(unrelated, prefs.all.filterKeys { it != AppearancePreferences.FONT_KEY })
            }
            assertEquals(AppFont.entries.size, changed.count { it == AppearancePreferences.FONT_KEY })
            assertTrue(AppearancePreferences.isAppearanceKey(AppearancePreferences.FONT_KEY))
            val count = changed.size
            AppearancePreferences.setFont(context, AppFont.entries.last())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(count, changed.size)
            prefs.edit().putInt(AppearancePreferences.FONT_KEY, 17).commit()
            AppearancePreferences.setFont(context, AppFont.IBM_PLEX_MONO)
            assertEquals("ibm_plex_mono", prefs.getString(AppearancePreferences.FONT_KEY, null))
        } finally { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    @Test fun fontCatalogOrderAndAllTypographyRolesFollowTheSelectedFont() {
        assertEquals(listOf("system", "orbitron", "oxanium_bold", "google_sans"), AppFont.entries.take(4).map { it.id })
        assertEquals(AppFont.entries.size, AppFont.entries.map { it.id }.toSet().size)
        for (font in AppFont.entries) {
            val type = com.plasticbuild.ripple.ui.theme.appTypography(font)
            val styles = listOf(type.displayLarge, type.displayMedium, type.displaySmall,
                type.headlineLarge, type.headlineMedium, type.headlineSmall,
                type.titleLarge, type.titleMedium, type.titleSmall,
                type.bodyLarge, type.bodyMedium, type.bodySmall,
                type.labelLarge, type.labelMedium, type.labelSmall)
            assertTrue(styles.all { it.fontFamily == font.family })
            if (font.forceBold) assertTrue(styles.all { it.fontWeight == androidx.compose.ui.text.font.FontWeight.Bold })
            assertEquals(com.plasticbuild.ripple.ui.theme.Typography.bodyLarge.fontSize, type.bodyLarge.fontSize)
            assertEquals(com.plasticbuild.ripple.ui.theme.Typography.headlineLarge.lineHeight, type.headlineLarge.lineHeight)
        }
        assertNull(AppFont.SYSTEM.nativeTypeface(context, android.graphics.Typeface.BOLD))
    }

    @Test fun nativeFontRetainsWeightItalicEditableSelectionAndFocusWithoutRepeatedLayoutWrites() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val root = android.widget.LinearLayout(activity.get())
            val edit = NativeFontCountingEditText(activity.get())
            root.addView(edit)
            activity.get().setContentView(root)
            val original = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, 500, true)
            edit.typeface = original
            edit.setText("native editable text")
            edit.setSelection(3, 9)
            assertTrue(edit.requestFocus())
            val editable = edit.text
            val fakeBold = edit.paint.isFakeBoldText
            val skew = edit.paint.textSkewX
            val resolved = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, original.weight, true)
            val requests = mutableListOf<Pair<Int, Int>>()
            val applier = NativeAppFontApplier(context, resolve = { _, style, weight ->
                requests += style to weight
                resolved
            })
            edit.fontWrites = 0
            applier.apply(root, AppFont.IBM_PLEX_MONO)
            applier.apply(root, AppFont.IBM_PLEX_MONO)
            assertEquals(1, edit.fontWrites)
            assertEquals(listOf(original.style to original.weight, original.style to original.weight), requests)
            assertSame(editable, edit.text)
            assertEquals(3, edit.selectionStart)
            assertEquals(9, edit.selectionEnd)
            assertTrue(edit.isFocused)
            assertEquals(fakeBold, edit.paint.isFakeBoldText)
            assertEquals(skew, edit.paint.textSkewX, 0f)
            applier.restore()
            assertSame(original, edit.typeface)
            assertTrue(edit.isFocused)
        } finally { activity.pause().stop().destroy() }
    }

    @Test fun nativeFontSwitchAndSystemRestoreTheOriginalObjectAndExplicitOwnerRestyle() {
        val root = android.widget.LinearLayout(context)
        val text = android.widget.TextView(context)
        root.addView(text)
        val original = text.typeface
        val applier = NativeAppFontApplier(context, resolve = { font, _, _ ->
            if (font == AppFont.IBM_PLEX_MONO) android.graphics.Typeface.MONOSPACE else android.graphics.Typeface.SERIF
        })
        applier.apply(root, AppFont.IBM_PLEX_MONO)
        applier.apply(root, AppFont.INTER)
        applier.apply(root, AppFont.SYSTEM)
        assertSame(original, text.typeface)
        applier.apply(root, AppFont.IBM_PLEX_MONO)
        val restyled = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, 600, false)
        text.typeface = restyled
        applier.apply(root, AppFont.INTER)
        applier.apply(root, AppFont.SYSTEM)
        assertSame(restyled, text.typeface)
    }

    @Test fun nativeFontSkipsWholeExcludedSubtreesIncludingLaterRestoration() {
        val root = android.widget.LinearLayout(context)
        val engineSubtree = android.widget.FrameLayout(context)
        val engineText = android.widget.TextView(context)
        val ordinary = android.widget.TextView(context)
        val engineOriginal = engineText.typeface
        root.addView(engineSubtree)
        engineSubtree.addView(engineText)
        root.addView(ordinary)
        val applier = NativeAppFontApplier(context,
            resolve = { _, _, _ -> android.graphics.Typeface.MONOSPACE },
            skipSubtree = { it === engineSubtree })
        applier.apply(root, AppFont.IBM_PLEX_MONO)
        assertSame(engineOriginal, engineText.typeface)
        assertSame(android.graphics.Typeface.MONOSPACE, ordinary.typeface)
        root.removeView(ordinary)
        engineSubtree.addView(ordinary)
        applier.restore()
        assertSame(android.graphics.Typeface.MONOSPACE, ordinary.typeface)
        assertSame(engineOriginal, engineText.typeface)
    }


    // Real Compose Runtime effects plus Android views, without a UI renderer or fake ownership policy.
    @Test fun nativeFontNestedSameRootSharesOwnerAndSeparateRootRestoresIndependently() {
        val firstRoot = android.widget.LinearLayout(context)
        val secondRoot = android.widget.LinearLayout(context)
        val first = android.widget.TextView(context)
        val second = android.widget.TextView(context)
        firstRoot.addView(first)
        secondRoot.addView(second)
        val firstOriginal = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, 500, true)
        val secondOriginal = android.graphics.Typeface.create(android.graphics.Typeface.SERIF, 400, false)
        first.typeface = firstOriginal
        second.typeface = secondOriginal
        val outerFace = AppFont.IBM_PLEX_MONO.nativeTypeface(context, firstOriginal.style, firstOriginal.weight)
        val separateFace = AppFont.INTER.nativeTypeface(context, secondOriginal.style, secondOriginal.weight)
        assertNotNull(outerFace)
        assertNotNull(separateFace)
        assertNotSame(outerFace, separateFace)
        val recomposer = androidx.compose.runtime.Recomposer(kotlin.coroutines.EmptyCoroutineContext)
        val composition = androidx.compose.runtime.Composition(object : androidx.compose.runtime.AbstractApplier<Unit>(Unit) {
            override fun insertTopDown(index: Int, instance: Unit) { error("No UI nodes expected") }
            override fun insertBottomUp(index: Int, instance: Unit) { error("No UI nodes expected") }
            override fun remove(index: Int, count: Int) { error("No UI nodes expected") }
            override fun move(from: Int, to: Int, count: Int) { error("No UI nodes expected") }
            override fun onClear() = Unit
        }, recomposer)
        try {
            composition.setContent {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalView provides firstRoot) {
                    WithNativeAppFont(AppFont.IBM_PLEX_MONO) {
                        // A contrasting nested font makes duplicate same-root ownership observable.
                        WithNativeAppFont(AppFont.OXANIUM_BOLD) {
                            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalView provides secondRoot) {
                                WithNativeAppFont(AppFont.INTER) { }
                            }
                        }
                    }
                }
            }
            assertSame(outerFace, first.typeface)
            assertSame(separateFace, second.typeface)
        } finally {
            composition.dispose()
            recomposer.cancel()
        }
        assertSame(firstOriginal, first.typeface)
        assertSame(secondOriginal, second.typeface)
    }


    @Test fun nativeDialogFontBindingUpdatesEditableAndLaterChildrenWithoutDuplicateOwners() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val dialog = android.app.Dialog(activity.get())
        val panel = android.widget.LinearLayout(activity.get())
        panel.orientation = android.widget.LinearLayout.VERTICAL
        val edit = NativeFontCountingEditText(activity.get())
        val original = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, 500, true)
        edit.typeface = original
        edit.setText("native dialog text")
        panel.addView(edit)
        AppearancePreferences.setFont(context, AppFont.SYSTEM)
        val binding = NativeAppFontBinding.bind(panel)
        try {
            assertSame(binding, NativeAppFontBinding.bind(panel))
            dialog.setContentView(panel)
            dialog.show()
            assertTrue(edit.requestFocus())
            edit.setSelection(2, 8)
            val editable = edit.text
            AppearancePreferences.setFont(context, AppFont.IBM_PLEX_MONO)
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(AppFont.IBM_PLEX_MONO.nativeTypeface(context, original.style, original.weight), edit.typeface)
            assertSame(editable, edit.text)
            assertEquals(2, edit.selectionStart)
            assertEquals(8, edit.selectionEnd)
            assertTrue(edit.isFocused)
            val later = android.widget.TextView(activity.get())
            val laterOriginal = later.typeface
            panel.addView(later)
            panel.viewTreeObserver.dispatchOnGlobalLayout()
            assertSame(AppFont.IBM_PLEX_MONO.nativeTypeface(context, laterOriginal.style, laterOriginal.weight), later.typeface)
            edit.fontWrites = 0
            panel.viewTreeObserver.dispatchOnGlobalLayout()
            assertEquals(0, edit.fontWrites)
            AppearancePreferences.setFont(context, AppFont.SYSTEM)
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(original, edit.typeface)
            assertSame(laterOriginal, later.typeface)
            assertSame(editable, edit.text)
            assertTrue(edit.isFocused)
        } finally {
            binding.close()
            dialog.dismiss()
            activity.pause().stop().destroy()
        }
    }

    @Test fun nativeDialogFontBindingRestoresOnDetachAndRetiresQueuedUpdatesOnClose() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val dialog = android.app.Dialog(activity.get())
        val panel = android.widget.LinearLayout(activity.get())
        val text = android.widget.TextView(activity.get())
        val original = text.typeface
        panel.addView(text)
        AppearancePreferences.setFont(context, AppFont.IBM_PLEX_MONO)
        val binding = NativeAppFontBinding.bind(panel)
        try {
            dialog.setContentView(panel)
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(panel.isAttachedToWindow)
            assertSame(AppFont.IBM_PLEX_MONO.nativeTypeface(context, original.style, original.weight), text.typeface)
            dialog.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(panel.isAttachedToWindow)
            assertSame(original, text.typeface)
            AppearancePreferences.setFont(context, AppFont.INTER)
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(original, text.typeface) // Detached owner is dormant; no preference listener survives.
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(panel.isAttachedToWindow)
            assertSame(binding, NativeAppFontBinding.bind(panel))
            assertSame(AppFont.INTER.nativeTypeface(context, original.style, original.weight), text.typeface)
            AppearancePreferences.setFont(context, AppFont.IBM_PLEX_MONO) // A queued refresh must lose its owner.
            binding.close()
            binding.close()
            shadowOf(Looper.getMainLooper()).idle()
            panel.viewTreeObserver.dispatchOnGlobalLayout()
            assertSame(original, text.typeface)
            assertNull(panel.getTag(R.id.ripple_native_app_font_binding))
        } finally {
            binding.close()
            dialog.dismiss()
            activity.pause().stop().destroy()
        }
    }
    private class NativeFontCountingEditText(context: Context) : android.widget.EditText(context) {
        var fontWrites = 0
        override fun setTypeface(typeface: android.graphics.Typeface?) {
            fontWrites++
            super.setTypeface(typeface)
        }
    }

    private fun configured(dark: Boolean): Context = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
    })
}
