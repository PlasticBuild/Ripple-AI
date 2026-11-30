package com.plasticbuild.ripple

import android.content.Context

internal enum class RamblerMode(val storageValue: String, val title: String) {
    OFF("off", "Off"),
    ALWAYS("always", "Always"),
    LONG_OR_HANDOFF("long_or_handoff", "Long messages or model handoffs"),
    LONG_OR_HANDOFF_OR_REPLY("long_or_handoff_or_reply", "Long messages, handoffs or long replies"),
}

/** Captured once by an eligible request. Reading or choosing a mode never starts local work. */
internal object RamblerPreferences {
    const val KEY = "rambler_mode"
    fun capture(context: Context): RamblerMode {
        val value = context.getSharedPreferences("circle_custom", 0).all[KEY] as? String
        return RamblerMode.entries.firstOrNull { it.storageValue == value } ?: RamblerMode.OFF
    }
    fun setMode(context: Context, mode: RamblerMode) {
        context.getSharedPreferences("circle_custom", 0).edit().putString(KEY, mode.storageValue).apply()
    }
}
