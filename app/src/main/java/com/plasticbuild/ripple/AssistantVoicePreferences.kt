package com.plasticbuild.ripple

import android.content.Context
import java.util.Locale

internal data class AssistantVoiceOptions(val engine: String = "", val voice: String = "",
    val rate: Float = 1f, val pitch: Float = 1f)

/** Voice names are scoped to the phone's selected TTS engine, never an online provider. */
internal object AssistantVoicePreferences {
    const val ENGINE = "assistant_tts_engine"
    const val VOICE = "assistant_tts_voice"
    const val RATE = "assistant_tts_rate"
    const val PITCH = "assistant_tts_pitch"
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    fun load(context: Context): AssistantVoiceOptions {
        val values = prefs(context).all
        val engine = (values[ENGINE] as? String).orEmpty()
        val voice = (values[VOICE] as? String).orEmpty()
        return AssistantVoiceOptions(if (validId(engine)) engine else "", if (validId(voice)) voice else "",
            bounded(values[RATE] as? Float ?: 1f), bounded(values[PITCH] as? Float ?: 1f))
    }
    fun select(context: Context, engine: String, voice: String) {
        require(validId(engine) && validId(voice))
        prefs(context).edit().putString(ENGINE, engine).putString(VOICE, voice).apply()
    }
    fun systemDefault(context: Context) { prefs(context).edit().remove(ENGINE).remove(VOICE).apply() }
    fun setRate(context: Context, value: Float) { require(value.isFinite()); prefs(context).edit().putFloat(RATE, bounded(value)).apply() }
    fun setPitch(context: Context, value: Float) { require(value.isFinite()); prefs(context).edit().putFloat(PITCH, bounded(value)).apply() }
    fun resetAdjustments(context: Context) { prefs(context).edit().remove(RATE).remove(PITCH).apply() }
    private fun validId(value: String) = value.isNotBlank() && value.length <= 256 && value.none(Char::isISOControl)
    internal fun bounded(value: Float) = if (value.isFinite()) value.coerceIn(.5f, 2f) else 1f
}

internal data class AssistantInstalledVoice(val name: String, val languageTag: String,
    val quality: Int, val latency: Int, val networkRequired: Boolean, val installed: Boolean) {
    val offline get() = installed && !networkRequired
    fun languageLabel(locale: Locale = Locale.getDefault()): String =
        Locale.forLanguageTag(languageTag).getDisplayName(locale).ifBlank { languageTag.ifBlank { "Unknown language" } }
}

internal object AssistantVoiceSelection {
    /** Revalidates the engine's current voice list; a stale saved choice never enables networking. */
    fun choose(voices: List<AssistantInstalledVoice>, engine: String, defaultName: String?,
        options: AssistantVoiceOptions, locale: Locale): AssistantInstalledVoice? {
        val offline = voices.filter { it.offline }
        if (options.engine == engine && options.voice.isNotBlank()) offline.firstOrNull { it.name == options.voice }?.let { return it }
        offline.firstOrNull { it.name == defaultName }?.let { return it }
        return offline.sortedWith(compareByDescending<AssistantInstalledVoice> { it.languageTag.equals(locale.toLanguageTag(), true) }
            .thenByDescending { Locale.forLanguageTag(it.languageTag).language == locale.language }
            .thenByDescending { Locale.forLanguageTag(it.languageTag).language == "en" }
            .thenByDescending { it.quality }.thenBy { it.latency }.thenBy { it.name }).firstOrNull()
    }
}
