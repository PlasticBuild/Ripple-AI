package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

/** Display only: never changes routing, prompts, model loading or saved conversations. */
object LocalModelDisplayPreferences {
    const val KEY = "show_local_model"
    @JvmStatic fun enabled(context: Context?): Boolean = try {
        context?.getSharedPreferences("circle_custom", 0)?.getBoolean(KEY, false) ?: false
    } catch (_: ClassCastException) { false }

    @JvmStatic fun setEnabled(context: Context, enabled: Boolean) {
        if (LocalModelDisplayPreferences.enabled(context) != enabled)
            context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
    }
}

@Composable
internal fun rememberLocalModelDisplayEnabled(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var enabled by remember(context) { mutableStateOf(LocalModelDisplayPreferences.enabled(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == LocalModelDisplayPreferences.KEY || key == null)
                enabled = LocalModelDisplayPreferences.enabled(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = LocalModelDisplayPreferences.enabled(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}
