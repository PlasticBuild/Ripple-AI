package com.plasticbuild.ripple

import android.content.Context

/** Website routing preferences never submit a request or grant online consent. */
internal object BraveWebsiteSettings {
    const val TRANSLATION_KEY = "brave_website_use_for_translation"
    val keys = setOf(TRANSLATION_KEY, "translation_processing_preference")
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    fun useForTranslation(context: Context): Boolean =
        ProcessingSettings.translationPreferred(context) == ProcessingMode.BRAVE
    fun setUseForTranslation(context: Context, value: Boolean) {
        if (value) ProcessingSettings.setTranslationPreferred(context, ProcessingMode.BRAVE)
        else if (useForTranslation(context)) ProcessingSettings.setTranslationPreferred(context, ProcessingMode.LOCAL)
    }
}
