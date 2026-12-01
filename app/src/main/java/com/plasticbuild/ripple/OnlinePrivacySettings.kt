package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object OnlinePrivacySettings {
    const val KEY = "online_block_known_telemetry"
    private val changes = MutableStateFlow(0L)
    val revision: StateFlow<Long> = changes.asStateFlow()
    @Volatile private var application: Context? = null

    fun initialize(context: Context) { application = context.applicationContext }
    fun enabled(context: Context? = application): Boolean = context
        ?.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)?.getBoolean(KEY, true) ?: true
    @JvmStatic fun blocks(context: Context, url: String): Boolean = OnlineTelemetryPolicy.blocked(url, enabled(context))
    @Synchronized fun setEnabled(context: Context, value: Boolean) {
        initialize(context)
        if (enabled(context) == value) return
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putBoolean(KEY, value).apply()
        changes.value++
    }
}
