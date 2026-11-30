package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Catalog visibility only; it never downloads, removes or selects a model. */
object OptionalModelSettings {
    const val KEY = "show_optional_local_models"
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    fun enabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences("circle_custom", 0)
        // Default is hidden on every device: optional packs appear only after the explicit
        // Developer options toggle, matching the documented public default.
        return prefs.getBoolean(KEY, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
        changes.value++
    }

    /**
     * Ordinary model choices. Keeps an explicitly selected optional pack manageable when the list is hidden.
     * Developer-only packs and retired Private AI text packs are never listed here (their files are untouched).
     */
    fun profiles(context: Context, selectedId: String? = null): List<LocalModelProfile> =
        visible(enabled(context), selectedId)

    internal fun visible(showOptional: Boolean, selectedId: String? = null): List<LocalModelProfile> =
        LocalModelCatalog.profiles.filter { LocalModelCatalog.ordinaryChoice(it) &&
            (showOptional || LocalModelCatalog.defaultModel(it) || (it.preserveHiddenSelection && it.id == selectedId)) }

    /** Chat pickers are stricter than model-management settings: no undownloaded, text-only,
     * developer-only or hidden optional choices, including an existing selected optional pack.
     * Readiness is inspected asynchronously by the caller; this policy never reads files.
     */
    internal fun chatChoices(showOptional: Boolean, readiness: LocalModelReadiness?,
        fusion: Boolean = false, directCompatibility: Boolean = false): List<LocalModelProfile> =
        if (readiness == null) emptyList() else LocalModelCatalog.profiles.filter {
            // Bonsai stays installed and eligible to coordinate Fusion. The default picker
            // presents the three answer-model choices; Developer options can expose manual Bonsai.
            if (!showOptional && it.id == "bonsai2_4b_q2") return@filter false
            val ordinary = LocalModelCatalog.ordinaryChoice(it) && it.supportsImages
            // Explicit Direct QA presentation only. No download/ordinary catalog unretirement,
            // no Fusion text-model routing, and no readiness inferred from a catalog row.
            val compatibility = directCompatibility && !fusion && !it.developerOnly &&
                LocalModelCatalog.retiredFromChoices(it) && it.files.all { file -> file.name.endsWith(".gguf") }
            (ordinary || compatibility) && it.id in readiness.installedProfiles &&
                (showOptional || LocalModelCatalog.defaultModel(it)) && (!fusion || it.automaticEligible)
        }

    /** Extra online connections keep their existing policy; local imports need both capabilities and files. */
    internal fun chatProviderVisible(record: ProviderRecord, readiness: LocalModelReadiness?): Boolean =
        record.kind != ProviderKind.LOCAL || (record.vision && record.localModelId.isNotBlank() &&
            readiness?.installedImports?.contains(record.localModelId) == true)
}
