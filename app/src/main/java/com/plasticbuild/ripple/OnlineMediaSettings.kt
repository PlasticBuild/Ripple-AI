package com.plasticbuild.ripple

import android.content.Context

internal enum class OnlineMediaMode(val key: String, val title: String, val description: String) {
    ERASE_METADATA("erase_metadata", "Erase metadata", "Send the photo with location, camera details and other hidden metadata removed."),
    LOCAL_DESCRIPTION("local_description", "Send Local AI description", "Keep the photo on this device and send a limited local description instead. Requires an installed Local AI model.")
}

/** Reading the upgrade fallback never rewrites an explicit existing privacy choice. */
internal object OnlineMediaSettings {
    const val MODE_KEY = "online_media_mode"
    const val ASK_KEY = "online_media_ask_every_time"
    val keys = setOf(MODE_KEY, ASK_KEY, PrivacyProcessingSettings.KEY)
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", 0)
    fun mode(context: Context): OnlineMediaMode {
        val settings = prefs(context)
        val saved = settings.all[MODE_KEY] as? String
        OnlineMediaMode.entries.firstOrNull { it.key == saved }?.let { return it }
        return if (settings.all[PrivacyProcessingSettings.KEY] == true) OnlineMediaMode.LOCAL_DESCRIPTION else OnlineMediaMode.ERASE_METADATA
    }
    fun askEveryTime(context: Context) = prefs(context).all[ASK_KEY] == true
    fun setMode(context: Context, mode: OnlineMediaMode) {
        // Keep existing screen-processing and helper preference listeners informed.
        prefs(context).edit().putString(MODE_KEY, mode.key)
            .putBoolean(PrivacyProcessingSettings.KEY, mode == OnlineMediaMode.LOCAL_DESCRIPTION).apply()
    }
    fun setAskEveryTime(context: Context, ask: Boolean) { prefs(context).edit().putBoolean(ASK_KEY, ask).apply() }
}
