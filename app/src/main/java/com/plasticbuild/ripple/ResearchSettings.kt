package com.plasticbuild.ripple

import android.content.Context

internal enum class ResearchMode(val title: String) { FAST("Fast"), BALANCED("Balanced"), DEEP("Deep") }

/** These are retrieval limits, not a request for a second model to classify the question. */
internal data class ResearchBudget(
    val maxSources: Int, val successfulSources: Int, val maxResults: Int, val maxPages: Int,
    val totalMs: Long, val maxEvidenceChars: Int,
) {
    val maxSearchRequests: Int get() = maxSources * 2
    val maxResponseBytes: Int get() = PublicWebReader.MAX_BYTES
    // Each ordinary source has at most two endpoints, each page one body. Redirect bodies
    // are not downloaded. Brave AI's separate website session has its own bounded reader.
    val maxHttpBodyBytes: Long get() = (maxSearchRequests + maxPages).toLong() * maxResponseBytes
    fun totalMs(hasWebsiteSource: Boolean) = if (hasWebsiteSource) maxOf(totalMs, 120_000L) else totalMs
    fun description(): String = "Up to $maxSources sources in saved order, $maxResults results, $maxPages pages, " +
        "${maxEvidenceChars / 1000}k characters of page evidence and ${totalMs / 1000}s. " +
        "At most $maxSearchRequests search endpoint attempts, each with at most two redirects; 1 MiB per public response, ${maxHttpBodyBytes / (1024 * 1024)} MiB total. " +
        "Brave AI website research can take up to 120s."
    companion object {
        fun forMode(mode: ResearchMode) = when (mode) {
            ResearchMode.FAST -> ResearchBudget(5, 1, 6, 1, 15_000, 6_000)
            ResearchMode.BALANCED -> ResearchBudget(5, 1, 6, 2, 30_000, 12_000)
            ResearchMode.DEEP -> ResearchBudget(5, 2, 12, 6, 60_000, 24_000)
        }
    }
}

internal object ResearchSettings {
    const val KEY = "online_research_mode_v1"
    const val FOCUS_KEY = "online_research_focus_v1"
    const val DOMAINS_KEY = "online_research_domains_v1"
    const val DATE_KEY = "online_research_date_v1"
    val keys = setOf(KEY, FOCUS_KEY, DOMAINS_KEY, DATE_KEY)
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", 0)
    fun mode(context: Context): ResearchMode = runCatching {
        ResearchMode.valueOf(prefs(context).getString(KEY, ResearchMode.BALANCED.name).orEmpty())
    }.getOrDefault(ResearchMode.BALANCED)
    fun setMode(context: Context, mode: ResearchMode) { prefs(context).edit().putString(KEY, mode.name).apply() }
    fun filters(context: Context): ResearchFilterPolicy = ResearchFilterPolicy(
        focus = runCatching { ResearchFocus.valueOf(prefs(context).getString(FOCUS_KEY, ResearchFocus.ANY.name).orEmpty()) }.getOrDefault(ResearchFocus.ANY),
        selectedDomains = ResearchFilterPolicy.parseDomains(prefs(context).getString(DOMAINS_KEY, "").orEmpty()) ?: listOf("invalid configuration"),
        dateWindow = runCatching { ResearchDateWindow.valueOf(prefs(context).getString(DATE_KEY, ResearchDateWindow.ANY.name).orEmpty()) }.getOrDefault(ResearchDateWindow.ANY),
    )
    fun setFocus(context: Context, focus: ResearchFocus) { prefs(context).edit().putString(FOCUS_KEY, focus.name).apply() }
    fun setDate(context: Context, date: ResearchDateWindow) { prefs(context).edit().putString(DATE_KEY, date.name).apply() }
    fun setDomains(context: Context, raw: String): Boolean {
        val domains = ResearchFilterPolicy.parseDomains(raw) ?: return false
        prefs(context).edit().putString(DOMAINS_KEY, domains.joinToString(",")).apply()
        return true
    }
    fun fingerprint(context: Context) = filters(context).let { "researchVersion=2|mode=${mode(context).name}|focus=${it.focus.name}|domains=${it.selectedDomains.joinToString(",")}|date=${it.dateWindow.name}" }
}
