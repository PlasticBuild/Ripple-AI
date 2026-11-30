package com.plasticbuild.ripple

import android.content.Context

/** Compatibility API for local attachment descriptions and local screen processing. */
internal object PrivacyProcessingSettings {
    const val KEY = "private_attachment_processing"
    fun enabled(context: Context) = OnlineMediaSettings.mode(context) == OnlineMediaMode.LOCAL_DESCRIPTION
    fun setEnabled(context: Context, enabled: Boolean) {
        OnlineMediaSettings.setMode(context, if (enabled) OnlineMediaMode.LOCAL_DESCRIPTION else OnlineMediaMode.ERASE_METADATA)
    }
}
