package com.plasticbuild.ripple

import android.content.Context

internal data class AssistantSearchService(val key: String, val title: String, val online: Boolean)

/** Phone-assistant preferences are independent of main-chat selection and search-tab order. */
internal object AssistantPreferences {
    const val VOICE_KEY = "phone_assistant_voice_on_launch"
    const val SPEAK_KEY = "phone_assistant_speak_replies"
    const val ACTIONS_KEY = "phone_assistant_phone_actions"
    const val SEARCH_KEY = "phone_assistant_search_target"
    private val services = listOf(
        AssistantSearchService("local", "Local AI", false),
        AssistantSearchService("google", "Google", true),
        AssistantSearchService("lumo", "Lumo", true),
        AssistantSearchService("ask_brave", AskBraveBrowser.NAME, true),
    )
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    fun voiceOnLaunch(context: Context): Boolean = prefs(context).getBoolean(VOICE_KEY, true)
    fun speakReplies(context: Context): Boolean = prefs(context).getBoolean(SPEAK_KEY, true)
    fun phoneActionsEnabled(context: Context): Boolean = prefs(context).getBoolean(ACTIONS_KEY, true)
    fun setVoiceOnLaunch(context: Context, enabled: Boolean) { prefs(context).edit().putBoolean(VOICE_KEY, enabled).apply() }
    fun setSpeakReplies(context: Context, enabled: Boolean) { prefs(context).edit().putBoolean(SPEAK_KEY, enabled).apply() }
    fun setPhoneActionsEnabled(context: Context, enabled: Boolean) { prefs(context).edit().putBoolean(ACTIONS_KEY, enabled).apply() }

    // Keep an unavailable saved choice so a policy change cannot silently choose another recipient.
    fun searchTarget(context: Context): String = prefs(context).getString(SEARCH_KEY, "local") ?: "local"
    fun searchService(target: String): AssistantSearchService? = services.firstOrNull { it.key == target }
    fun availableSearchTargets(context: Context): List<AssistantSearchService> = services.filter { searchTargetIssue(context, it.key) == null }
    fun allowedSearchTarget(context: Context): String? = searchTarget(context).takeIf { searchTargetIssue(context, it) == null }
    fun searchTargetIssue(context: Context): String? = searchTargetIssue(context, searchTarget(context))
    fun searchTargetIssue(context: Context, target: String): String? {
        val service = searchService(target) ?: return "Choose an available assistant search service in Settings."
        if (!service.online) return null
        // Local only stages an explicit search for review; it does not remove its destination.
        // The foreground search window owns the separate Send action and never auto-loads it.
        if (!EngineSupport.enabled(context, service.title)) return "${service.title} is disabled in Search engines. Enable it there, or choose another assistant search service."
        return null
    }
    fun setSearchTarget(context: Context, target: String): Boolean {
        if (searchTargetIssue(context, target) != null) return false
        prefs(context).edit().putString(SEARCH_KEY, target).apply()
        return true
    }
}
