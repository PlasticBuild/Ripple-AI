package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Model preference only. Website acceptance/sign-in, history and permissions are never defaults. */
internal object DuckAiSettings {
    const val MODEL_KEY="duck_ai_model"
    private val changed = MutableStateFlow(0L)
    val revision = changed.asStateFlow()
    fun model(context: Context): String {
        val stored = context.getSharedPreferences("circle_custom", 0)
        if (!stored.contains(MODEL_KEY)) return DuckAiWebsiteContract.DEFAULT_MODEL
        return stored.all[MODEL_KEY] as? String ?: "" // Unsupported remains explicit; never silently substitute on Send.
    }
    fun setModel(context: Context,id: String) {
        require(DuckAiWebsiteContract.models.any { it.id==id })
        context.getSharedPreferences("circle_custom",0).edit().putString(MODEL_KEY,id).apply()
        ProviderRegistry.refreshWebsiteCapabilities(context)
        changed.value++
    }
}
