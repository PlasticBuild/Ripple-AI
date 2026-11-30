package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

internal data class OverlayHazeState(val optionalCtsRipple: Boolean = true, val speedMillis: Int = OverlayHazeGeometry.DEFAULT_DURATION_MS,
    val ctsEdgeLighting: Boolean = true, val assistantRipple: Boolean = true, val assistantEdgeLighting: Boolean = true,
    val followAppColors: Boolean = true, val customEffectAccent: Int = AccentChoice.OCEAN.color,
    val edgeIntensity: Int = 100, val rippleIntensity: Int = 100, val edgeBreathing: Boolean = true,
    val breathingMillis: Int = OverlayHazeGeometry.DEFAULT_BREATH_DURATION_MS) {
    fun options(isAssistant: Boolean) = if (isAssistant)
        OverlayHazeOptions(assistantRipple && rippleIntensity > 0, assistantEdgeLighting && edgeIntensity > 0,
            speedMillis, breathingMillis)
    else OverlayHazeOptions(optionalCtsRipple && rippleIntensity > 0, ctsEdgeLighting && edgeIntensity > 0, speedMillis, breathingMillis)
}

internal data class OverlayHazeOptions(val ripple: Boolean, val edgeLighting: Boolean, val durationMillis: Int,
    val breathingMillis: Int = OverlayHazeGeometry.DEFAULT_BREATH_DURATION_MS) {
    // Edge lighting is a steady affordance. Only a real, finite entrance owns a clock.
    fun needsClock(motion: Boolean, hasSession: Boolean) = motion && ripple && hasSession
}

internal data class OverlayHazePalette(val primary: Int, val secondary: Int, val tertiary: Int)

/** Appearance only. Reading malformed values never migrates or writes preferences. */
object OverlayHazePreferences {
    const val CTS_RIPPLE_KEY = "cts_capture_ripple"
    const val SPEED_KEY = "cts_capture_ripple_ms"
    const val CTS_EDGE_LIGHTING_KEY = "cts_edge_lighting"
    const val ASSISTANT_RIPPLE_KEY = "assistant_capture_ripple"
    const val ASSISTANT_EDGE_LIGHTING_KEY = "assistant_edge_lighting"
    const val FOLLOW_APP_COLORS_KEY = "overlay_effect_follow_app_colors"
    const val CUSTOM_EFFECT_ACCENT_KEY = "overlay_effect_custom_accent"
    const val EDGE_INTENSITY_KEY = "overlay_edge_intensity"
    const val RIPPLE_INTENSITY_KEY = "overlay_ripple_intensity"
    const val EDGE_BREATHING_KEY = "overlay_edge_breathing"
    const val BREATHING_SPEED_KEY = "overlay_edge_breathing_ms"

    @JvmStatic fun optionalCtsRipple(context: Context?): Boolean = try {
        context?.getSharedPreferences("circle_custom", 0)?.getBoolean(CTS_RIPPLE_KEY, true) ?: true
    } catch (_: ClassCastException) { true }

    @JvmStatic fun speedMillis(context: Context?): Int = try {
        OverlayHazeGeometry.duration(context?.getSharedPreferences("circle_custom", 0)
            ?.getInt(SPEED_KEY, OverlayHazeGeometry.DEFAULT_DURATION_MS) ?: OverlayHazeGeometry.DEFAULT_DURATION_MS)
    } catch (_: ClassCastException) { OverlayHazeGeometry.DEFAULT_DURATION_MS }

    @JvmStatic fun ctsEdgeLighting(context: Context?) = enabled(context, CTS_EDGE_LIGHTING_KEY)
    @JvmStatic fun assistantRipple(context: Context?) = enabled(context, ASSISTANT_RIPPLE_KEY)
    @JvmStatic fun assistantEdgeLighting(context: Context?) = enabled(context, ASSISTANT_EDGE_LIGHTING_KEY)
    @JvmStatic fun followAppColors(context: Context?) = enabled(context, FOLLOW_APP_COLORS_KEY)
    @JvmStatic fun edgeBreathing(context: Context?) = enabled(context, EDGE_BREATHING_KEY)
    @JvmStatic fun breathingMillis(context: Context?): Int = try {
        OverlayHazeGeometry.breathingDuration(context?.getSharedPreferences("circle_custom", 0)
            ?.getInt(BREATHING_SPEED_KEY, OverlayHazeGeometry.DEFAULT_BREATH_DURATION_MS)
            ?: OverlayHazeGeometry.DEFAULT_BREATH_DURATION_MS)
    } catch (_: ClassCastException) { OverlayHazeGeometry.DEFAULT_BREATH_DURATION_MS }

    @JvmStatic fun setBreathingMillis(context: Context, durationMillis: Int) {
        val bounded = OverlayHazeGeometry.breathingDuration(durationMillis)
        if (breathingMillis(context) != bounded)
            context.getSharedPreferences("circle_custom", 0).edit().putInt(BREATHING_SPEED_KEY, bounded).apply()
    }
    @JvmStatic fun edgeIntensity(context: Context?) = intensity(context, EDGE_INTENSITY_KEY)
    @JvmStatic fun rippleIntensity(context: Context?) = intensity(context, RIPPLE_INTENSITY_KEY)

    private fun intensity(context: Context?, key: String): Int = try {
        (context?.getSharedPreferences("circle_custom", 0)?.getInt(key, 100) ?: 100).coerceIn(0, 200)
    } catch (_: ClassCastException) { 100 }

    private fun setIntensity(context: Context, key: String, value: Int) {
        val bounded = value.coerceIn(0, 200)
        if (intensity(context, key) != bounded)
            context.getSharedPreferences("circle_custom", 0).edit().putInt(key, bounded).apply()
    }

    @JvmStatic fun setEdgeIntensity(context: Context, percent: Int) = setIntensity(context, EDGE_INTENSITY_KEY, percent)
    @JvmStatic fun setRippleIntensity(context: Context, percent: Int) = setIntensity(context, RIPPLE_INTENSITY_KEY, percent)

    @JvmStatic fun customEffectAccent(context: Context?): Int = try {
        (context?.getSharedPreferences("circle_custom", 0)?.getInt(CUSTOM_EFFECT_ACCENT_KEY, AccentChoice.OCEAN.color)
            ?: AccentChoice.OCEAN.color) or 0xff000000.toInt()
    } catch (_: ClassCastException) { AccentChoice.OCEAN.color }

    /** One palette snapshot shared by native held preview and Compose; never changes app colors. */
    internal fun palette(context: Context): OverlayHazePalette {
        if (followAppColors(context)) return OverlayHazePalette(ThemeSupport.accent(context),
            ThemeSupport.secondaryAccent(context), ThemeSupport.tertiaryAccent(context))
        val seed = customEffectAccent(context)
        val dark = ThemeSupport.isDark(context)
        return OverlayHazePalette(AppearanceColors.primary(seed, dark), AppearanceColors.secondary(seed, dark),
            AppearanceColors.tertiary(seed, dark))
    }

    private fun enabled(context: Context?, key: String): Boolean = try {
        context?.getSharedPreferences("circle_custom", 0)?.getBoolean(key, true) ?: true
    } catch (_: ClassCastException) { true }

    private fun setEnabled(context: Context, key: String, value: Boolean) {
        if (enabled(context, key) != value)
            context.getSharedPreferences("circle_custom", 0).edit().putBoolean(key, value).apply()
    }

    @JvmStatic fun setCtsEdgeLighting(context: Context, enabled: Boolean) = setEnabled(context, CTS_EDGE_LIGHTING_KEY, enabled)
    @JvmStatic fun setAssistantRipple(context: Context, enabled: Boolean) = setEnabled(context, ASSISTANT_RIPPLE_KEY, enabled)
    @JvmStatic fun setAssistantEdgeLighting(context: Context, enabled: Boolean) = setEnabled(context, ASSISTANT_EDGE_LIGHTING_KEY, enabled)
    @JvmStatic fun setFollowAppColors(context: Context, enabled: Boolean) = setEnabled(context, FOLLOW_APP_COLORS_KEY, enabled)
    @JvmStatic fun setEdgeBreathing(context: Context, enabled: Boolean) = setEnabled(context, EDGE_BREATHING_KEY, enabled)

    @JvmStatic fun setCustomEffectAccent(context: Context, color: Int) {
        val opaque = color or 0xff000000.toInt()
        if (customEffectAccent(context) != opaque)
            context.getSharedPreferences("circle_custom", 0).edit().putInt(CUSTOM_EFFECT_ACCENT_KEY, opaque).apply()
    }

    @JvmStatic fun setOptionalCtsRipple(context: Context, enabled: Boolean) {
        if (optionalCtsRipple(context) != enabled)
            context.getSharedPreferences("circle_custom", 0).edit().putBoolean(CTS_RIPPLE_KEY, enabled).apply()
    }

    @JvmStatic fun setSpeedMillis(context: Context, durationMillis: Int) {
        val bounded = OverlayHazeGeometry.duration(durationMillis)
        if (speedMillis(context) != bounded)
            context.getSharedPreferences("circle_custom", 0).edit().putInt(SPEED_KEY, bounded).apply()
    }

    internal fun read(context: Context) = OverlayHazeState(optionalCtsRipple(context), speedMillis(context),
        ctsEdgeLighting(context), assistantRipple(context), assistantEdgeLighting(context),
        followAppColors(context), customEffectAccent(context), edgeIntensity(context), rippleIntensity(context), edgeBreathing(context), breathingMillis(context))
}

/** One disposed preference listener; no Activity, capture, polling or model work. */
@Composable
internal fun rememberOverlayHazePreferences(): OverlayHazeState {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var state by remember(context) { mutableStateOf(OverlayHazePreferences.read(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == OverlayHazePreferences.CTS_RIPPLE_KEY || key == OverlayHazePreferences.SPEED_KEY ||
                key == OverlayHazePreferences.CTS_EDGE_LIGHTING_KEY || key == OverlayHazePreferences.ASSISTANT_RIPPLE_KEY ||
                key == OverlayHazePreferences.ASSISTANT_EDGE_LIGHTING_KEY ||
                key == OverlayHazePreferences.FOLLOW_APP_COLORS_KEY || key == OverlayHazePreferences.CUSTOM_EFFECT_ACCENT_KEY ||
                key == OverlayHazePreferences.EDGE_INTENSITY_KEY || key == OverlayHazePreferences.RIPPLE_INTENSITY_KEY ||
                key == OverlayHazePreferences.EDGE_BREATHING_KEY || key == OverlayHazePreferences.BREATHING_SPEED_KEY)
                state = OverlayHazePreferences.read(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        state = OverlayHazePreferences.read(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return state
}
