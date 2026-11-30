package com.plasticbuild.ripple

import android.content.Context

/** Store only a stable provider ID. Reading or selecting an interpreter never starts it. */
internal object AutomaticTaskingAiPreferences {
    const val KEY = "automatic_tasking_ai"
    private const val FAST = "fast"
    private const val PROVIDER = "provider:"
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", 0)

    internal fun decode(value: String?): AutomaticTaskingAi {
        if (value == FAST || value == null) return AutomaticTaskingAi.LocalFast
        if (value.length !in 1..80 || !value.startsWith(PROVIDER)) return AutomaticTaskingAi.LocalFast
        val id = value.removePrefix(PROVIDER)
        return if (ProviderRegistry.validId(id) && id != "local") AutomaticTaskingAi.Online(id)
            else AutomaticTaskingAi.LocalFast
    }

    fun selection(context: Context): AutomaticTaskingAi = decode(
        try { prefs(context).getString(KEY, null) } catch (_: ClassCastException) { null })

    fun setSelection(context: Context, selection: AutomaticTaskingAi, records: List<ProviderRecord>) {
        require(AutomaticTaskingAiPolicy.choices(records).any { it.selection == selection }) {
            "Choose Fast or an available online assistant."
        }
        val value = when (selection) {
            AutomaticTaskingAi.LocalFast -> FAST
            is AutomaticTaskingAi.Online -> PROVIDER + selection.providerId
        }
        prefs(context).edit().putString(KEY, value).apply()
    }

    /** Bind the chosen interpreter and enable switch into any request permission fingerprint. */
    fun fingerprint(context: Context): String {
        val choice = when (val selection = selection(context)) {
            AutomaticTaskingAi.LocalFast -> FAST
            is AutomaticTaskingAi.Online -> PROVIDER + selection.providerId
        }
        return "tasking=${LocalAutomaticTaskingPreferences.enabled(context)}:$choice"
    }
}
