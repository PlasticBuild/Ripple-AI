package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

enum class ThemeStyle(val id: String, val title: String) {
    CLASSIC("classic", "Classic Glass"),
    PRISMATIC("prismatic", "Prismatic Glass"),
    MINERAL("mineral", "Mineral"),
    GRAPHITE("graphite", "Graphite"),
    PAPER("paper", "Paper"),
    STUDIO("studio", "Ripple Studio")
}

/** Appearance only: changing it never recreates a task, captures pixels or starts work. */
object InterfaceTheme {
    const val KEY = "cts_interface_theme"
    /** Shared native/Compose geometry, in dp; persisted choices never encode enum ordinals. */
    @JvmStatic fun cornerRadiusDp(style: ThemeStyle, requested: Float): Float = when (style) {
        ThemeStyle.MINERAL -> minOf(requested, 16f)
        ThemeStyle.GRAPHITE -> minOf(requested, 4f)
        ThemeStyle.PAPER -> minOf(requested * 1.2f, 28f)
        ThemeStyle.STUDIO -> minOf(requested, 12f)
        else -> requested
    }
    @JvmStatic fun current(context: Context?): ThemeStyle {
        val value = try { context?.getSharedPreferences("circle_custom", 0)?.getString(KEY, null) }
        catch (_: ClassCastException) { null }
        return ThemeStyle.entries.firstOrNull { it.id == value } ?: ThemeStyle.CLASSIC
    }
    @JvmStatic fun set(context: Context, theme: ThemeStyle) {
        if (current(context) != theme)
            context.getSharedPreferences("circle_custom", 0).edit().putString(KEY, theme.id).apply()
    }
}

val LocalInterfaceTheme = staticCompositionLocalOf { ThemeStyle.CLASSIC }

/** One preference listener per active theme composition, disposed with its owner. */
@Composable
fun rememberInterfaceTheme(): ThemeStyle {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var style by remember(context) { mutableStateOf(InterfaceTheme.current(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == InterfaceTheme.KEY || key == null) style = InterfaceTheme.current(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        style = InterfaceTheme.current(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return style
}
