package com.plasticbuild.ripple

import android.content.Context

object BackgroundResponseSettings {
    const val KEY = "chat_background_responses"
    fun enabled(context: Context) = context.getSharedPreferences("circle_custom", 0).getBoolean(KEY, true)
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
        if (!enabled) BackgroundResponseWork.cancelAll("Background completion was turned off")
    }
}
