/* Copyright (C) 2025 AKS-Labs. GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.plasticbuild.ripple.MainActivity
import com.plasticbuild.ripple.SettingsWindow
import com.plasticbuild.ripple.ThemeSupport
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ThemeStyle
import com.plasticbuild.ripple.rememberInterfaceTheme
import com.plasticbuild.ripple.LocalInterfaceAnimations
import com.plasticbuild.ripple.rememberInterfaceAnimations
import com.plasticbuild.ripple.AppearanceColors
import com.plasticbuild.ripple.AppearancePreferences
import com.plasticbuild.ripple.LocalAppearance
import com.plasticbuild.ripple.rememberAppearance
import com.plasticbuild.ripple.WithNativeAppFont

private val DarkColors = darkColorScheme(primary = Color(0xffa8d8fa), secondary = Color(0xffb3c8d8), tertiary = Color(0xffc7bdff), background = Color(0xff101820))
private val LightColors = lightColorScheme(primary = Color(0xff2d6586), secondary = Color(0xff486477), tertiary = Color(0xff6657aa), background = Color(0xfff3faff))

private fun interfaceMaterialShapes(style: ThemeStyle, inherited: Shapes): Shapes = when (style) {
    ThemeStyle.STUDIO -> Shapes(RoundedCornerShape(6.dp), RoundedCornerShape(8.dp),
        RoundedCornerShape(10.dp), RoundedCornerShape(12.dp), RoundedCornerShape(16.dp))
    ThemeStyle.GRAPHITE -> Shapes(RoundedCornerShape(4.dp), RoundedCornerShape(4.dp),
        RoundedCornerShape(4.dp), RoundedCornerShape(4.dp), RoundedCornerShape(4.dp))
    ThemeStyle.PAPER -> Shapes(RoundedCornerShape(16.dp), RoundedCornerShape(16.dp),
        RoundedCornerShape(20.dp), RoundedCornerShape(24.dp), RoundedCornerShape(28.dp))
    else -> inherited
}

/** Shared opaque palette for app content and maps. Wallpaper contrast is applied only by the host. */
fun rippleColorScheme(context: Context, dark: Boolean = ThemeSupport.isDark(context),
    materialYou: Boolean = AppearancePreferences.materialYou(context),
    oledBlack: Boolean = AppearancePreferences.oledBlack(context)): ColorScheme {
    val base = if (materialYou && Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else if (materialYou) {
        if (dark) DarkColors else LightColors
    } else customColorScheme(AppearancePreferences.customAccent(context), dark)
    // Mineral softens its primary in native controls too. Preserve all phone tonal roles.
    val themed = if (com.plasticbuild.ripple.InterfaceTheme.current(context) != ThemeStyle.MINERAL) base else {
        val primary = ThemeSupport.mix(base.primary.toArgb(), base.secondary.toArgb(), .18f)
        base.copy(primary = Color(primary), surfaceTint = Color(primary),
            onPrimary = if (materialYou) base.onPrimary else Color(AppearanceColors.onAccent(primary)))
    }
    return if (dark && oledBlack) oledColorScheme(themed) else themed
}

/** Black backing with neutral raised controls; all accent and text roles are retained. */
private fun oledColorScheme(base: ColorScheme): ColorScheme = base.copy(
    background = Color.Black, surface = Color.Black, surfaceDim = Color.Black,
    surfaceBright = Color(0xff1c1c1e), surfaceVariant = Color(0xff252528),
    surfaceContainerLowest = Color.Black, surfaceContainerLow = Color(0xff0e0e10),
    surfaceContainer = Color(0xff141416), surfaceContainerHigh = Color(0xff1c1c1e),
    surfaceContainerHighest = Color(0xff252528))

private fun customColorScheme(seed: Int, dark: Boolean): ColorScheme {
    val primary = AppearanceColors.primary(seed, dark)
    val secondary = AppearanceColors.secondary(seed, dark)
    val tertiary = AppearanceColors.tertiary(seed, dark)
    val surface = AppearanceColors.surface(seed, dark)
    val variant = AppearanceColors.secondarySurface(seed, dark)
    val ink = Color(if (dark) 0xfff5f5f7 else 0xff18191c)
    val neutral = if (dark) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    fun container(accent: Int) = Color(ThemeSupport.mix(surface, accent, if (dark) .20f else .14f))
    val base = if (dark) darkColorScheme() else lightColorScheme()
    return base.copy(primary = Color(primary), onPrimary = Color(AppearanceColors.onAccent(primary)),
        primaryContainer = container(primary), onPrimaryContainer = ink,
        inversePrimary = Color(AppearanceColors.primary(seed, !dark)),
        secondary = Color(secondary), onSecondary = Color(AppearanceColors.onAccent(secondary)),
        secondaryContainer = container(secondary), onSecondaryContainer = ink,
        tertiary = Color(tertiary), onTertiary = Color(AppearanceColors.onAccent(tertiary)),
        tertiaryContainer = container(tertiary), onTertiaryContainer = ink,
        background = Color(surface), onBackground = ink, surface = Color(surface), onSurface = ink,
        surfaceVariant = Color(variant), onSurfaceVariant = ink,
        outline = Color(AppearanceColors.outline(seed, dark)),
        outlineVariant = Color(ThemeSupport.mix(surface, AppearanceColors.outline(seed, dark), .50f)),
        surfaceTint = Color(primary), inverseSurface = Color(AppearanceColors.surface(seed, !dark)),
        inverseOnSurface = Color(if (dark) 0xff18191c else 0xfff5f5f7),
        surfaceDim = Color(ThemeSupport.mix(surface, android.graphics.Color.BLACK, if (dark) .15f else .07f)),
        surfaceBright = Color(ThemeSupport.mix(surface, android.graphics.Color.WHITE, if (dark) .08f else .35f)),
        surfaceContainerLowest = Color(ThemeSupport.mix(surface, neutral, .18f)),
        surfaceContainerLow = Color(ThemeSupport.mix(surface, variant, .12f)),
        surfaceContainer = Color(ThemeSupport.mix(surface, variant, .35f)),
        surfaceContainerHigh = Color(ThemeSupport.mix(surface, variant, .65f)),
        surfaceContainerHighest = Color(variant))
}

@Composable
fun RippleTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    wallpaperContrast: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val style = rememberInterfaceTheme()
    val appearance = rememberAppearance()
    val typography = remember(appearance.font) { appTypography(appearance.font) }
    val inheritedShapes = MaterialTheme.shapes
    val shapes = remember(style, inheritedShapes) { interfaceMaterialShapes(style, inheritedShapes) }
    val effectiveDark = appearance.mode.isDark(darkTheme)
    val materialYou = dynamicColor && appearance.materialYou
    val animations = rememberInterfaceAnimations()
    // Keep an immutable key: Android can mutate a Resources Configuration in place.
    val configuration = Configuration(LocalConfiguration.current)
    val colorScheme = remember(context, configuration, style, appearance, effectiveDark, materialYou, wallpaperContrast) {
        val palette = rippleColorScheme(context, effectiveDark, materialYou, appearance.oledBlack)
        val themed = if (style == ThemeStyle.CLASSIC) palette else {
            // Material geometry changes; chromatic roles retain the effective color source.
            val surface = Color(ThemeSupport.copyGlass(context)).copy(alpha = 1f)
            val canvas = Color(ThemeSupport.canvasColor(context))
            val ink = if (effectiveDark && appearance.oledBlack) Color(0xfff5f5f7) else Color(ThemeSupport.text(context))
            palette.copy(background = canvas, onBackground = ink, surface = surface,
                onSurface = ink, surfaceVariant = surface, onSurfaceVariant = ink,
                outline = Color(ThemeSupport.glassOutline(context)))
        }
        val backing = if (effectiveDark && appearance.oledBlack) oledColorScheme(themed) else themed
        if (wallpaperContrast && context.activity() is MainActivity) {
            val text = if (effectiveDark && appearance.oledBlack) Color.White else Color(ThemeSupport.settingsText(context))
            backing.copy(onBackground = text, onSurface = text, onSurfaceVariant = text)
        } else backing
    }
    val view = LocalView.current
    if (!view.isInEditMode) SideEffect {
        ThemeSupport.initialize(context)
        context.activity()?.let { activity ->
            WindowCompat.getInsetsController(activity.window, view).apply {
                isAppearanceLightStatusBars = !effectiveDark
                isAppearanceLightNavigationBars = !effectiveDark
            }
            SettingsWindow.applyBars(activity)
        }
    }
    WithNativeAppFont(appearance.font) {
        CompositionLocalProvider(LocalInterfaceTheme provides style, LocalInterfaceAnimations provides animations,
            LocalAppearance provides appearance.copy(dark = effectiveDark)) {
            MaterialTheme(colorScheme = colorScheme, typography = typography, shapes = shapes, content = content)
        }
    }
}

private fun Context.activity(): Activity? {
    var current = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        val base = current.baseContext
        if (base === current) break
        current = base
    }
    return current as? Activity
}
