package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

/** Local UI preference only. Unlocking diagnostics grants no additional permissions. */
internal object DeveloperOptions {
    const val KEY = "developer_options_unlocked"
    fun enabled(context: Context): Boolean = try { preferences(context).getBoolean(KEY, false) }
        catch (_: ClassCastException) { false }
    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(KEY, enabled).apply()
    }
    private fun preferences(context: Context) = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
}

@Composable
internal fun developerOptionsEnabled(): Boolean {
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE) }
    var enabled by remember(preferences) { mutableStateOf(DeveloperOptions.enabled(context)) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == DeveloperOptions.KEY) enabled = DeveloperOptions.enabled(context)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        enabled = DeveloperOptions.enabled(context)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}
