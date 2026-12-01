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

/** Transcript presentation only. This preference never starts or changes a request. */
internal object ChatAutoFollowPreferences {
    const val KEY = "chat_auto_follow"

    /** Keep the reply opening readable unless the user explicitly chooses tail following. */
    fun enabled(context: Context): Boolean =
        context.getSharedPreferences("circle_custom", 0).all[KEY] as? Boolean ?: false

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
    }
}

@Composable
internal fun rememberChatAutoFollowEnabled(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("circle_custom", 0) }
    var enabled by remember(context) { mutableStateOf(ChatAutoFollowPreferences.enabled(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == ChatAutoFollowPreferences.KEY)
                enabled = ChatAutoFollowPreferences.enabled(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = ChatAutoFollowPreferences.enabled(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}
