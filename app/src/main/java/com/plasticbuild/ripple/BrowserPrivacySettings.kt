package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Bundled common ad/tracker hosts only. No remote list, telemetry or content rewriting. */
internal object BrowserPrivacySettings {
    const val KEY = "browser_block_ads_trackers"
    const val COOKIES_KEY = "browser_first_party_cookies"
    const val RETRY_KEY = "browser_automatic_adblock_retry"
    private val changes = MutableStateFlow(0L)
    val revision: StateFlow<Long> = changes.asStateFlow()

    fun enabled(context: Context): Boolean = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        .getBoolean(KEY, true)
    fun acceptFirstPartyCookies(context: Context): Boolean = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        .getBoolean(COOKIES_KEY, false)
    fun automaticAdBlockRetry(context: Context): Boolean = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        .getBoolean(RETRY_KEY, true)

    @Synchronized fun setEnabled(context: Context, enabled: Boolean) {
        set(context, KEY, enabled)
    }
    @Synchronized fun setAcceptFirstPartyCookies(context: Context, enabled: Boolean) {
        if (set(context, COOKIES_KEY, enabled)) BrowserPrivacy.applyCookiePreferences(context)
    }
    @Synchronized fun setAutomaticAdBlockRetry(context: Context, enabled: Boolean) {
        set(context, RETRY_KEY, enabled)
    }
    private fun set(context: Context, key: String, enabled: Boolean): Boolean {
        val prefs = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        if (prefs.getBoolean(key, key != COOKIES_KEY) == enabled) return false
        prefs.edit().putBoolean(key, enabled).apply()
        changes.value++
        return true
    }
}
