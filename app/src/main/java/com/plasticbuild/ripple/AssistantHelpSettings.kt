package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import java.io.IOException

/** Multi model cooperation is separate from local Fusion routing and never grants send consent. */
internal object AssistantHelpSettings {
    const val LOCAL_KEY = "assistant_local_helper"
    const val ONLINE_KEY = "assistant_online_helper"
    const val ASK_ONLINE_KEY = "assistant_ask_online_help"
    const val CONSENT_REVISION_KEY = "assistant_online_consent_revision"
    const val PROVIDER_KEY = "assistant_online_helper_provider"
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", 0)
    fun localEnabled(context: Context) = prefs(context).getBoolean(LOCAL_KEY, false)
    fun onlineEnabled(context: Context) = prefs(context).getBoolean(ONLINE_KEY, false)
    // Existing installations with online help enabled also start by asking.
    // Only an explicit change to this separate setting permits automatic help.
    fun askBeforeOnline(context: Context) = prefs(context).getBoolean(ASK_ONLINE_KEY, true)
    fun effectiveLocalEnabled(context: Context) = localEnabled(context) || PrivacyProcessingSettings.enabled(context)
    /** Presentation only: changing the displayed mode never enables a helper or loads a model. */
    fun multiModelActive(context: Context, provider: ChatProvider) = if (provider == ChatProvider.GOOGLE || provider == ChatProvider.DUCK) false
    else if (provider.isLocal)
        onlineEnabled(context) && !ChatRoutingSettings.localOnly(context)
    else effectiveLocalEnabled(context)
    fun setLocalEnabled(context: Context, enabled: Boolean) { prefs(context).edit().putBoolean(LOCAL_KEY, enabled).apply() }
    fun setOnlineEnabled(context: Context, enabled: Boolean) { prefs(context).edit().putBoolean(ONLINE_KEY, enabled).apply() }
    fun consentRevision(context: Context) = prefs(context).getLong(CONSENT_REVISION_KEY, 0L)
    fun setAskBeforeOnline(context: Context, enabled: Boolean) {
        val settings = prefs(context)
        val edit = settings.edit().putBoolean(ASK_ONLINE_KEY, enabled)
        if (enabled) edit.putLong(CONSENT_REVISION_KEY, consentRevision(context) + 1L)
        edit.apply()
    }
    fun onlineProvider(context: Context): ChatProvider = ChatProvider.fromKey(
        prefs(context).getString(PROVIDER_KEY, "lumo")?.takeIf(ProviderRegistry::validId) ?: "unavailable_provider")
    suspend fun setOnlineProvider(context: Context, provider: ChatProvider) {
        val record = ProviderRegistry.resolve(context, provider.key)
            ?: throw IOException("This helper connection is no longer available.")
        require(record.enabled && record.kind != ProviderKind.LOCAL) { "Choose an available online assistant." }
        prefs(context).edit().putString(PROVIDER_KEY, provider.key).apply()
    }
    fun requiresLocalRuntime(context: Context, provider: ChatProvider) =
        provider.isLocal || PrivacyProcessingSettings.enabled(context) || effectiveLocalEnabled(context)

    suspend fun <T> guard(context: Context, block: suspend () -> T): T = coroutineScope {
        val owner = currentCoroutineContext()[Job]!!
        val settings = prefs(context)
        fun snapshot() = listOf(localEnabled(context), onlineEnabled(context), askBeforeOnline(context), consentRevision(context), OnlineSourceSettings.fingerprint(context), ImageSearchSettings.fingerprint(context), ImageGenerationSettings.fingerprint(context), PrivacyProcessingSettings.enabled(context), onlineProvider(context).key, ChatRoutingSettings.localOnly(context))
        val initial = snapshot()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            // An explicit Always allow tap authorizes the waiting turn. Tightening
            // this policy still cancels it; other privacy/provider changes do too.
            if (key == ASK_ONLINE_KEY && !askBeforeOnline(context)) return@OnSharedPreferenceChangeListener
            if (key == null || key in setOf(LOCAL_KEY, ONLINE_KEY, ASK_ONLINE_KEY, CONSENT_REVISION_KEY, PROVIDER_KEY, PrivacyProcessingSettings.KEY, ChatRoutingSettings.LOCAL_ONLY_KEY, "engine_enabled_Google") + OnlineSourceSettings.keys + OnlineMediaSettings.keys + ImageSearchSettings.keys + ImageGenerationSettings.keys)
                owner.cancel(CancellationException("Assistant help settings changed. Send again to use the new choice."))
        }
        settings.registerOnSharedPreferenceChangeListener(listener)
        try {
            if (initial != snapshot())
                throw CancellationException("Assistant help settings changed")
            block()
        } finally { settings.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
