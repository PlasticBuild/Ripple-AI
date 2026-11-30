package com.plasticbuild.ripple

import android.content.Context

enum class LumoModel(val id: String, val title: String) {
    LITE("lumo-lite", "Lumo Lite"),
    MAX("lumo-max", "Lumo Max"),
    APERTUS("apertus-15", "Apertus 1.5"),
}

/** Exact model field used by the published Lumo web client (2.0.3.4).
 * https://lumo.proton.me/assets/static/4242.f3060ef4.chunk.js, module 1796.
 * Ripple starts with Lite when unset. Proton currently defaults to Max.
 * Selection never sends a request; service availability and limits are external.
 */
object LumoModelSettings {
    const val KEY = "lumo_api_model"
    private const val PREFERRED = "lumo_preferred_model"
    private val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val revision: kotlinx.coroutines.flow.StateFlow<Long> = changes
    fun get(context: Context): LumoModel {
        return preferred(context) ?: selected(context)
    }
    fun selected(context: Context): LumoModel {
        val id = context.getSharedPreferences("circle_custom", 0).getString(KEY, null)
        return LumoModel.entries.firstOrNull { it.id == id } ?: LumoModel.LITE
    }
    fun preferred(context: Context): LumoModel? {
        val id = context.getSharedPreferences("circle_custom", 0).getString(PREFERRED, null)
        return LumoModel.entries.firstOrNull { it.id == id }
    }
    /** Long-press again restores the saved ordinary selection; no request is submitted. */
    fun togglePreferred(context: Context, model: LumoModel) {
        context.getSharedPreferences("circle_custom", 0).edit().apply {
            if (preferred(context) == model) remove(PREFERRED) else putString(PREFERRED, model.id)
        }.apply()
        changes.value++
    }
    fun set(context: Context, model: LumoModel) {
        if (selected(context) == model && preferred(context) == null) return
        context.getSharedPreferences("circle_custom", 0).edit().putString(KEY, model.id).remove(PREFERRED).apply()
        changes.value++
    }
}
