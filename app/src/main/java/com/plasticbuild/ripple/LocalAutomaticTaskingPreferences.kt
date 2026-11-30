package com.plasticbuild.ripple

import android.content.Context

/** Optional installed-model prepass for eligible built-in Automatic chat only. */
object LocalAutomaticTaskingPreferences {
    const val KEY = "local_automatic_tasking"

    @JvmStatic fun enabled(context: Context?): Boolean = try {
        context?.getSharedPreferences("circle_custom", 0)?.getBoolean(KEY, true) ?: false
    } catch (_: ClassCastException) { false }

    @JvmStatic fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
    }
}
