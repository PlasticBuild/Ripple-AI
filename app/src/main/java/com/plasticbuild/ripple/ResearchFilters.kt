package com.plasticbuild.ripple

import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale

internal enum class ResearchFocus(val title: String) {
    ANY("All sources"), OFFICIAL("Official documentation"), ACADEMIC("Academic sources"),
    DISCUSSIONS("Discussions"), SELECTED("Selected domains")
}
internal enum class ResearchDateWindow(val title: String, val days: Long?) {
    ANY("Any publication date", null), DAY("Past day", 1), WEEK("Past week", 7), MONTH("Past 30 days", 30), YEAR("Past year", 365)
}

/** Domain membership and page-declared dates are enforced locally, not trusted to search operators. */
internal data class ResearchFilterPolicy(
    val focus: ResearchFocus = ResearchFocus.ANY,
    val selectedDomains: List<String> = emptyList(),
    val dateWindow: ResearchDateWindow = ResearchDateWindow.ANY,
    val now: Instant = Instant.now(),
) {
    val domains: List<String> get() = when (focus) {
        ResearchFocus.ANY -> emptyList()
        ResearchFocus.OFFICIAL, ResearchFocus.SELECTED -> selectedDomains
        ResearchFocus.ACADEMIC -> listOf("arxiv.org", "pubmed.ncbi.nlm.nih.gov", "pmc.ncbi.nlm.nih.gov", "doi.org", "acm.org", "ieee.org", "nature.com", "science.org")
        ResearchFocus.DISCUSSIONS -> listOf("reddit.com", "stackoverflow.com", "stackexchange.com", "news.ycombinator.com", "github.com")
    }
    val active get() = focus != ResearchFocus.ANY || dateWindow != ResearchDateWindow.ANY
    val requiresDate get() = dateWindow.days != null
    val configurationError: String? get() = when {
        selectedDomains.size > MAX_DOMAINS || selectedDomains.any { normalizeDomain(it) != it } -> "Choose valid public domains in Research settings."
        focus in setOf(ResearchFocus.OFFICIAL, ResearchFocus.SELECTED) && domains.isEmpty() -> "Add publisher domains in Research settings before searching."
        else -> null
    }
    val summary: String get() = buildString {
        append(focus.title)
        if (domains.isNotEmpty()) append(": ${domains.joinToString()}")
        if (requiresDate) append("; ${dateWindow.title.lowercase(Locale.ROOT)} by page-declared publication date; undated pages excluded")
    }
    fun allowsUrl(url: String): Boolean {
        if (configurationError != null) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme !in setOf("http", "https") || uri.userInfo != null) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return domains.isEmpty() || domains.any { host == it || host.endsWith(".$it") }
    }
    fun allowsDate(publishedAt: Instant?): Boolean {
        val days = dateWindow.days ?: return true
        return publishedAt != null && !publishedAt.isBefore(now.minusSeconds(days * 86400)) && !publishedAt.isAfter(now)
    }
    fun query(original: String): String? {
        if (configurationError != null || original.isBlank() || original.any(Char::isISOControl)) return null
        val sites = domains.takeIf { it.isNotEmpty() }?.joinToString(" OR ", " (", ")") { "site:$it" }.orEmpty()
        val date = dateWindow.days?.let { " after:${now.minusSeconds(it * 86400).atOffset(ZoneOffset.UTC).toLocalDate()}" }.orEmpty()
        return (original + sites + date).takeIf { it.length <= 1024 }
    }
    companion object {
        const val MAX_DOMAINS = 12
        fun normalizeDomain(raw: String): String? {
            val host = raw.trim().lowercase(Locale.ROOT)
            if (host.length !in 3..253 || !host.contains('.') || host.all { it.isDigit() || it == '.' } ||
                host.endsWith('.') || host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".home") || host.endsWith(".localhost")) return null
            return host.takeIf { it.split('.').all { label -> label.length in 1..63 && label.matches(Regex("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) } }
        }
        fun parseDomains(raw: String): List<String>? {
            if (raw.length > 3100) return null
            val parts = raw.split(Regex("[,\\s]+")).filter(String::isNotBlank)
            if (parts.size > MAX_DOMAINS) return null
            val normalized = parts.map { normalizeDomain(it) ?: return null }.distinct()
            return normalized
        }
    }
}

/** Read only explicit publication metadata. Search snippets, modification times and arbitrary dates are not evidence. */
internal object ResearchPublicationDate {
    private val meta = Regex("<meta\\b[^>]{0,2048}>", RegexOption.IGNORE_CASE)
    private val attr = Regex("([a-zA-Z_:][a-zA-Z0-9_:.-]*)\\s*=\\s*([\"'])(.*?)\\2", setOf(RegexOption.DOT_MATCHES_ALL))
    fun fromHtml(html: String): Instant? {
        if (html.length > 1024 * 1024) return null
        val dates = meta.findAll(html).take(256).mapNotNull { tag ->
            val attrs = attr.findAll(tag.value).associate { it.groupValues[1].lowercase(Locale.ROOT) to it.groupValues[3] }
            val key = (attrs["property"] ?: attrs["name"] ?: attrs["itemprop"]).orEmpty().lowercase(Locale.ROOT)
            if (key !in setOf("article:published_time", "datepublished", "dc.date.issued", "dcterms.issued")) null
            else parse(attrs["content"].orEmpty())
        }.distinct().toList()
        // Contradictory publication dates cannot prove a requested window.
        return dates.singleOrNull()
    }
    fun parse(raw: String): Instant? {
        if (raw.length !in 10..40) return null
        return runCatching { Instant.parse(raw) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull()
            ?: runCatching { LocalDate.parse(raw).atStartOfDay(ZoneOffset.UTC).toInstant() }.getOrNull()
    }
}
