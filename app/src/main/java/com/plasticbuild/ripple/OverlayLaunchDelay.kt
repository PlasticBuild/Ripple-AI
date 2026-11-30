package com.plasticbuild.ripple

import android.content.Context

/** One shared hold threshold, independent of display profiles and Android's hold duration. */
object OverlayLaunchDelay {
    const val DEFAULT_MS = 350
    const val MIN_MS = 200
    const val MAX_MS = 2_000
    private const val KEY = "overlay_long_press_delay_ms"

    fun normalize(value: Int) = value.coerceIn(MIN_MS, MAX_MS)
    fun read(context: Context): Int {
        val prefs = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        return normalize(runCatching { prefs.getInt(KEY, DEFAULT_MS) }.getOrDefault(DEFAULT_MS))
    }
    fun save(context: Context, value: Int) {
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
            .edit().putInt(KEY, normalize(value)).apply()
    }
}
