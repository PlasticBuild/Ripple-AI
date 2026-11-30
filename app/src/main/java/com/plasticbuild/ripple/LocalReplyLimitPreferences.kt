package com.plasticbuild.ripple

import android.content.Context

/** Read once for a reply. Changing either control does not mutate an admitted request. */
internal object LocalReplyLimitPreferences {
    const val LIMIT_KEY = "local_reply_character_limit"
    const val THINKING_KEY = "local_reply_thinking_mode"
    const val DEFAULT_LIMIT = 300
    const val MIN_LIMIT = 50
    const val MAX_LIMIT = 8000

    fun capture(context: Context): LocalReplyPolicy {
        val values = context.getSharedPreferences("circle_custom", 0).all
        val limit = (values[LIMIT_KEY] as? Int)?.takeIf { it in MIN_LIMIT..MAX_LIMIT } ?: DEFAULT_LIMIT
        val thinking = values[THINKING_KEY] as? Boolean ?: false
        return LocalReplyPolicy(if (thinking) null else limit, thinking)
    }

    fun limit(context: Context): Int =
        (context.getSharedPreferences("circle_custom", 0).all[LIMIT_KEY] as? Int)
            ?.takeIf { it in MIN_LIMIT..MAX_LIMIT } ?: DEFAULT_LIMIT

    fun setLimit(context: Context, characters: Int) {
        require(characters in MIN_LIMIT..MAX_LIMIT)
        context.getSharedPreferences("circle_custom", 0).edit().putInt(LIMIT_KEY, characters).apply()
    }

    fun setThinking(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(THINKING_KEY, enabled).apply()
    }
}
