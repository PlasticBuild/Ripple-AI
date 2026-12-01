package com.plasticbuild.ripple

import android.content.Context

/** Manual button exposure only; automatic Copy text handling has no opt-in gate. */
internal object CaptureToolPreferences {
    const val MANUAL_CONTROLS = "capture_manual_tool_controls_v1"
    val observedKeys = setOf(MANUAL_CONTROLS, DeveloperOptions.KEY, CaptureActions.ORDER, CaptureActions.HIDDEN)
    data class Snapshot(val configuration: CaptureActions.Configuration, val manualControlsEnabled: Boolean) {
        val toolbar: CaptureActions.Toolbar get() = CaptureActions.toolbar(configuration, manualControlsEnabled)
    }
    fun savedManualControls(context: Context): Boolean = try {
        context.getSharedPreferences("circle_custom", 0).getBoolean(MANUAL_CONTROLS, false)
    } catch (_: ClassCastException) { false }

    fun setManualControls(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(MANUAL_CONTROLS, enabled).apply()
    }

    fun read(context: Context): Snapshot {
        val preferences = context.getSharedPreferences("circle_custom", 0)
        val configuration = CaptureActions.decode(
            runCatching { preferences.getString(CaptureActions.ORDER, null) }.getOrNull(),
            runCatching { preferences.getStringSet(CaptureActions.HIDDEN, null) }.getOrNull(),
        )
        return Snapshot(configuration, DeveloperOptions.enabled(context) && savedManualControls(context))
    }
}
