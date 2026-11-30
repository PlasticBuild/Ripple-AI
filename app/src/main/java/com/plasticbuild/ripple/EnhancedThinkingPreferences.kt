package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

/** Display only: never changes a prompt, provider, model, request or saved conversation. */
object EnhancedThinkingPreferences {
    const val KEY = "enhanced_thinking_display"
    @JvmStatic fun isEnabled(context: Context?): Boolean = try {
        context?.getSharedPreferences("circle_custom", 0)?.getBoolean(KEY, false) ?: false
    } catch (_: ClassCastException) { false }

    @JvmStatic fun setEnabled(context: Context, enabled: Boolean) {
        if (isEnabled(context) != enabled)
            context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
    }
}

@Composable
internal fun rememberEnhancedThinkingEnabled(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var enabled by remember(context) { mutableStateOf(EnhancedThinkingPreferences.isEnabled(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == EnhancedThinkingPreferences.KEY || key == null)
                enabled = EnhancedThinkingPreferences.isEnabled(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = EnhancedThinkingPreferences.isEnabled(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}
