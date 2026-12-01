package com.plasticbuild.ripple

internal enum class OnlineEvidenceKind(val label: String) {
    LINK_ONLY("Search result · page not read"), SEARCH_SNIPPET("Search snippet · page not read"),
    PAGE_TEXT("Page read"), WEBSITE_REFERENCE("Website reference · page not read")
}

/** Small, immutable provenance. Never contains HTML, credentials, a bitmap or whole page text. */
internal data class OnlineEvidenceRecord(
    val id: String, val source: OnlineSource, val title: String, val requestedUrl: String,
    val url: String, val kind: OnlineEvidenceKind, val excerpt: String = "",
)

internal object OnlineEvidence {
    const val MAX_RECORDS = 12
    const val MAX_TITLE = 240
    const val MAX_EXCERPT = 600
    private val identifier = Regex("S(?:[1-9]|1[0-2])")
    private fun clean(value: String, limit: Int) = value.filterNot { it.isISOControl() && it != '\n' && it != '\t' }.take(limit).trim()
    /** A page anchor is not a different retrieved document. Use the transport's same ASCII,
     * fragment-free identity for IDs, deduplication, read ownership and prompt joins. */
    fun identity(source: OnlineSource, url: String): Pair<OnlineSource, String>? =
        PublicWebReader.safeUrl(url)?.let { source to it }
    fun valid(record: OnlineEvidenceRecord): Boolean = identifier.matches(record.id) &&
        record.title.isNotBlank() && record.title.length <= MAX_TITLE && record.title == clean(record.title, MAX_TITLE) &&
        record.excerpt.length <= MAX_EXCERPT && record.excerpt == clean(record.excerpt, MAX_EXCERPT) &&
        PublicWebReader.safeUrl(record.requestedUrl) == record.requestedUrl && PublicWebReader.safeUrl(record.url) == record.url

    fun validate(records: List<OnlineEvidenceRecord>): Boolean = records.size in 1..MAX_RECORDS &&
        records.all(::valid) && records.map { it.id }.distinct().size == records.size &&
        records.map { it.source to it.requestedUrl }.distinct().size == records.size

    fun records(report: OnlineSearchReport): List<OnlineEvidenceRecord> = report.results.asSequence()
        .mapNotNull { lead -> identity(lead.source, lead.url)?.second?.let { lead.copy(url = it) } }
        .filter { it.title.isNotBlank() }
        .distinctBy { it.source to it.url }.take(MAX_RECORDS).mapIndexed { index, lead ->
            val requested = lead.url
            val page = report.pages.singleOrNull { identity(it.source, it.requestedUrl) == (lead.source to requested) &&
                it.failure == null && it.text.isNotBlank() && PublicWebReader.safeUrl(it.url) != null }
            val kind = when {
                page != null -> OnlineEvidenceKind.PAGE_TEXT
                lead.source == OnlineSource.BRAVE_AI -> OnlineEvidenceKind.WEBSITE_REFERENCE
                lead.snippet.isNotBlank() -> OnlineEvidenceKind.SEARCH_SNIPPET
                else -> OnlineEvidenceKind.LINK_ONLY
            }
            OnlineEvidenceRecord("S${index + 1}", lead.source, clean(lead.title, MAX_TITLE), requested,
                page?.url?.let(PublicWebReader::safeUrl) ?: requested, kind,
                clean(page?.text ?: lead.snippet, MAX_EXCERPT))
        }.filter(::valid).toList()
}
