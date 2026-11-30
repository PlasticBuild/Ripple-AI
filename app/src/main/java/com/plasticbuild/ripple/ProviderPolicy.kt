package com.plasticbuild.ripple

import android.content.Context

/** Policies stay with a profile ID even if its connection is temporarily removed. */
object ProviderPolicy {
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", 0)
    fun historyRetentionDays(context: Context, id: String): Int = WorkspaceStore.preferences(context).getInt("provider_history_days_$id", -1)
        .takeIf { it >= 0 }?.let(RetentionChoices::normalize) ?: ChatHistoryStore.retentionDays(context)
    fun historyEnabled(context: Context, id: String): Boolean = WorkspaceStore.preferences(context).getBoolean("provider_history_enabled_$id", ChatHistoryStore.savingEnabled(context))
    fun historyUsesDefault(context: Context, id: String) = WorkspaceStore.preferences(context).getInt("provider_history_days_$id", -1) < 0 && !WorkspaceStore.preferences(context).contains("provider_history_enabled_$id")
    fun setHistoryEnabled(context: Context, id: String, enabled: Boolean) {
        require(ProviderRegistry.validId(id))
        if (!enabled) ChatHistoryStore.invalidatePendingSaves(context)
        WorkspaceStore.editPreferences(context) { it.putBoolean("provider_history_enabled_$id", enabled) }
    }
    fun setHistoryRetentionDays(context: Context, id: String, days: Int) {
        require(ProviderRegistry.validId(id) && (days == -1 || RetentionChoices.validDays(days)))
        if (days == -1 && !ChatHistoryStore.savingEnabled(context)) ChatHistoryStore.invalidatePendingSaves(context)
        WorkspaceStore.editPreferences(context) { edit ->
            edit.putInt("provider_history_days_$id", days)
            if (days == -1) edit.remove("provider_history_enabled_$id")
        }
    }
    private fun featureKey(id: String, translate: Boolean) = when (id) {
        "lumo" -> if (translate) ProcessingSettings.TRANSLATE_KEY else ProcessingSettings.COPY_KEY
        "local" -> if (translate) ProcessingSettings.AI_TRANSLATE_KEY else ProcessingSettings.AI_COPY_KEY
        else -> if (translate) "provider_translate_$id" else "provider_copy_$id"
    }
    fun copyTextEnabled(context: Context, id: String) = prefs(context).getBoolean(featureKey(id, false), id == "lumo" || id == "local")
    fun translateEnabled(context: Context, id: String) = prefs(context).getBoolean(featureKey(id, true), id == "lumo" || id == "local")
    fun setCopyTextEnabled(context: Context, id: String, value: Boolean) { require(ProviderRegistry.validId(id)); prefs(context).edit().putBoolean(featureKey(id, false), value).apply() }
    fun setTranslateEnabled(context: Context, id: String, value: Boolean) { require(ProviderRegistry.validId(id)); prefs(context).edit().putBoolean(featureKey(id, true), value).apply() }
}
