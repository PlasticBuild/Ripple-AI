package com.plasticbuild.ripple.data

import android.content.Context
import java.io.IOException

/** One bounded policy for ordinary saved chats and captures. Ghost content is never enrolled. */
object RecentlyDeletedSettings {
    const val DEFAULT_DAYS = 7
    val OPTIONS = listOf(0, 1, 7, 30)
    const val KEY = "recently_deleted_days"
    fun days(context: Context): Int = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        .getInt(KEY, DEFAULT_DAYS).takeIf { it in OPTIONS } ?: DEFAULT_DAYS
    fun setDays(context: Context, days: Int) {
        require(days in OPTIONS)
        if (!context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putInt(KEY, days).commit())
            throw IOException("Could not save Recently deleted retention.")
    }
}
