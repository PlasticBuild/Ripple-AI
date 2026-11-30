package com.plasticbuild.ripple

import android.content.Context

internal enum class OnlineSource(val title: String, val key: String) {
    BRAVE("Brave", "assistant_brave_sources"),
    DUCKDUCKGO("DuckDuckGo", "assistant_duckduckgo_sources"),
    GOOGLE("Google", GoogleSourceSearch.KEY),
    // A fresh key prevents an archived/legacy opt-in from enabling a newly configured server.
    SEARXNG("SearXNG", SearxngSettings.ENABLED_KEY),
    BRAVE_AI(AskBraveBrowser.NAME, "assistant_brave_ai_sources");
    val retired: Boolean get() = false
    companion object { val active = entries.filterNot { it.retired } }
}

/** Information sources are independent from image-search engines and helper consent. */
internal object OnlineSourceSettings {
    const val PRIVACY_KEY = "assistant_prefer_private_sources"
    const val ORDER_KEY = "assistant_source_order"
    val keys = OnlineSource.active.map { it.key }.toSet() + setOf(PRIVACY_KEY, ORDER_KEY) + ResearchSettings.keys + SearxngSettings.keys
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", 0)
    fun preferPrivacy(context: Context) = prefs(context).getBoolean(PRIVACY_KEY, true)
    fun setPreferPrivacy(context: Context, value: Boolean) { prefs(context).edit().putBoolean(PRIVACY_KEY, value).apply() }
    fun enabled(context: Context, source: OnlineSource) = if (source == OnlineSource.SEARXNG) SearxngSettings.textReady(context)
        else !source.retired && prefs(context).getBoolean(source.key, source != OnlineSource.BRAVE_AI)
    fun setEnabled(context: Context, source: OnlineSource, value: Boolean) {
        if (source == OnlineSource.SEARXNG) SearxngSettings.setEnabled(context, value)
        else if (!source.retired) prefs(context).edit().putBoolean(source.key, value).apply()
    }
    internal fun defaultOrder(privacyFirst: Boolean): List<OnlineSource> {
        val legacy = if (privacyFirst)
            listOf(OnlineSource.BRAVE_AI, OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE)
        else listOf(OnlineSource.GOOGLE, OnlineSource.BRAVE_AI, OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO)
        return legacy + OnlineSource.active.filterNot { it in legacy }
    }

    /** Stable enum IDs survive title changes; missing/new sources are appended without rewriting preferences. */
    internal fun decodeOrder(value: String?): List<OnlineSource>? {
        if (value == null || value.length !in 1..512) return null
        val ids = value.split(',', limit = 65)
        if (ids.size > 64) return null
        return ids.mapNotNull { id -> OnlineSource.active.firstOrNull { it.name == id } }
            .distinct().takeIf { it.isNotEmpty() }
    }
    private fun savedOrder(context: Context) = decodeOrder(runCatching { prefs(context).getString(ORDER_KEY, null) }.getOrNull())
    fun hasCustomOrder(context: Context) = savedOrder(context) != null
    fun usesPrivacyOrder(context: Context) = !hasCustomOrder(context) && preferPrivacy(context)
    fun order(context: Context): List<OnlineSource> {
        val saved = savedOrder(context).orEmpty()
        return saved + defaultOrder(preferPrivacy(context)).filterNot { it in saved }
    }
    fun setOrder(context: Context, sources: List<OnlineSource>) {
        require(sources.size == OnlineSource.active.size && sources.toSet() == OnlineSource.active.toSet()) {
            "Rank every information source exactly once."
        }
        prefs(context).edit().putString(ORDER_KEY, sources.joinToString(",") { it.name }).apply()
    }
    /** Reordering disabled sources preserves their position if the user enables them later. */
    fun move(context: Context, source: OnlineSource, direction: Int): Boolean {
        require(direction == -1 || direction == 1)
        val ranked = order(context).toMutableList()
        val from = ranked.indexOf(source)
        val to = from + direction
        if (from < 0 || to !in ranked.indices) return false
        ranked[from] = ranked[to]
        ranked[to] = source
        setOrder(context, ranked)
        return true
    }
    fun resetOrder(context: Context) { prefs(context).edit().remove(ORDER_KEY).apply() }
    fun allowed(context: Context, source: OnlineSource, ghost: Boolean = false) = !source.retired &&
        (!ghost || GhostOnlinePolicy.allowsSource(source)) && !ChatRoutingSettings.localOnly(context) && enabled(context, source) &&
        (source != OnlineSource.GOOGLE || EngineSupport.enabled(context, "Google"))
    fun unavailableMessage(source: OnlineSource) = if (source == OnlineSource.SEARXNG)
        "SearXNG is unavailable. Configure and test a server in Settings, then enable it."
    else if (source.retired)
        "${source.title} has been removed. Choose another source."
    else "${source.title} is disabled. Enable it in Settings or choose another source."
    fun plan(context: Context, preferred: OnlineSource? = null, ghost: Boolean = false): List<OnlineSource> {
        if (preferred != null) return listOf(preferred).filter { allowed(context, it, ghost) }
        return order(context).filter { allowed(context, it, ghost) }
    }
    // Include every switch, not only today's first source. A broader plan must
    // never inherit a narrower conversation grant after settings change.
    fun fingerprint(context: Context) = "private=${preferPrivacy(context)}|" +
        "customOrder=${hasCustomOrder(context)}|order=${order(context).joinToString(",") { it.name }}|" +
        OnlineSource.active.joinToString("|") { "${it.name}=${enabled(context, it)}" } + "|googleEngine=${EngineSupport.enabled(context, "Google")}|searxng=${SearxngSettings.fingerprint(context)}|research=${ResearchSettings.fingerprint(context)}|sourcesVersion=66"
    fun disclosure(context: Context): String {
        val names = plan(context).joinToString(", ") { it.title }
        return if (names.isEmpty()) "" else "Your text query may also be sent to $names. " +
            (if (allowed(context, OnlineSource.BRAVE_AI)) "Brave AI uses its public website to process your query remotely and may conduct its own web research under Brave's privacy policy. " else "") +
            "Ripple may read up to ${ResearchBudget.forMode(ResearchSettings.mode(context)).maxPages} public HTTPS result pages for evidence. Photos and chat history are not sent to these source lookups or pages. "
    }
}
