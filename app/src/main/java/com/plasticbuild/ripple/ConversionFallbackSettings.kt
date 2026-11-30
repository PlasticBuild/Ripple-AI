package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Offers permission after a local failure; enabling this never authorizes an upload. */
internal object ConversionFallbackSettings {
    const val KEY = "assistant_online_conversion_fallback"
    private val changes = MutableStateFlow(0L)
    val revision: StateFlow<Long> = changes.asStateFlow()

    fun enabled(context: Context): Boolean = CoreTestFeatures.conversions && context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        .getBoolean(KEY, false)

    @Synchronized fun setEnabled(context: Context, enabled: Boolean) {
        if (!CoreTestFeatures.conversions) return
        val preferences = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        if (preferences.contains(KEY) && preferences.getBoolean(KEY, false) == enabled) return
        preferences.edit().putBoolean(KEY, enabled).apply()
        changes.value++
    }
}
