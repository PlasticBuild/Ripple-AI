package com.plasticbuild.ripple

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.Locale

/** Query-only JSON adapter. No photos, history, cookies, keys, HTML execution or alternate instance. */
internal object SearxngSearch {
    const val TEST_QUERY = "blue triangle"
    const val TIMEOUT_MS = 8_000L
    const val MAX_ROWS = 200
    const val MAX_RESULTS = 6
    enum class Category(val wire: String) { TEXT("general"), IMAGES("images") }
    data class TextLead(val title: String, val url: String, val snippet: String)
    data class ImageLead(val title: String, val pageUrl: String, val imageUrl: String)
    data class Batch(val requestedUrl: String, val text: List<TextLead> = emptyList(), val images: List<ImageLead> = emptyList(),
        val detail: String, val checked: Boolean, val requests: Int = 1)

    fun resultsUrl(snapshot: SearxngSettings.Snapshot, query: String, category: Category): String {
        require(snapshot.endpoint.isNotEmpty() && SearxngSettings.canonicalEndpoint(snapshot.endpoint) == snapshot.endpoint) {
            "Configure and test a SearXNG server first."
        }
        require(query.isNotBlank() && query.length <= 1024 && query.none(Char::isISOControl)) { "Use a shorter search query." }
        val result = snapshot.endpoint + "/search?q=" + Uri.encode(query) + "&categories=" + category.wire
        require(PublicWebReader.safeUrl("$result&format=json") != null) { "The search URL is too long. Use a shorter query or server path." }
        return result
    }

    suspend fun search(snapshot: SearxngSettings.Snapshot, query: String, category: Category, allowed: () -> Boolean,
        read: suspend (String, () -> Boolean) -> PublicWebDocument = PublicWebReader::fetchSameOriginJson): Batch {
        if (!snapshot.enabled || !snapshot.textVerified || category == Category.IMAGES && !snapshot.imagesVerified)
            return Batch("", detail = "SearXNG is off or this category has not passed its connection test.", checked = false, requests = 0)
        return fetch(snapshot, query, category, allowed, read)
    }

    /** Only the explicit Settings Test action uses this fixed nonpersonal query while disabled. */
    suspend fun probe(snapshot: SearxngSettings.Snapshot, category: Category, allowed: () -> Boolean,
        read: suspend (String, () -> Boolean) -> PublicWebDocument = PublicWebReader::fetchSameOriginJson): Batch =
        fetch(snapshot, TEST_QUERY, category, allowed, read)

    private suspend fun fetch(snapshot: SearxngSettings.Snapshot, query: String, category: Category, allowed: () -> Boolean,
        read: suspend (String, () -> Boolean) -> PublicWebDocument): Batch {
        val requested = resultsUrl(snapshot, query, category)
        val request = "$requested&format=json"
        val owner = currentCoroutineContext()
        fun check() { owner.ensureActive(); if (!allowed()) throw CancellationException("SearXNG settings or owner changed") }
        check()
        return try {
            withTimeoutOrNull(TIMEOUT_MS) {
                val attempt = currentCoroutineContext()
                fun recheck() { attempt.ensureActive(); check() }
                val document = read(request, allowed)
                recheck()
                parse(document, request, requested, category, ::recheck).also { recheck() }
            } ?: Batch(requested, detail = "SearXNG timed out; retry when the server is available.", checked = false)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: IOException) {
            check()
            val reason = if (failure.message == "Page is not readable text") "Server returned HTML or an unsupported format; enable JSON search."
                else PublicWebReader.failureReason(failure)
            Batch(requested, detail = "SearXNG: $reason", checked = false)
        }
    }

    internal fun parse(document: PublicWebDocument, request: String, requested: String, category: Category,
        checkpoint: () -> Unit = {}): Batch {
        fun failed(detail: String) = Batch(requested, detail = detail, checked = false)
        checkpoint()
        if (!PublicWebReader.sameOrigin(request, document.url)) return failed("SearXNG redirected outside the configured server.")
        if (document.status != 200) return failed(when (document.status) {
            401 -> "SearXNG requires authentication; this connection supports public JSON endpoints only."
            403 -> "SearXNG refused JSON search (HTTP 403); its operator must enable the JSON format."
            429 -> "SearXNG is rate limited (HTTP 429); retry later."
            in 500..599 -> "SearXNG server error (HTTP ${document.status}); retry later."
            else -> "SearXNG returned HTTP ${document.status}."
        })
        if (document.body.length > PublicWebReader.MAX_BYTES || document.body.toByteArray(Charsets.UTF_8).size > PublicWebReader.MAX_BYTES)
            return failed("SearXNG JSON response is too large.")
        val type = document.contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (type !in setOf("application/json", "text/plain", "text/javascript", "application/javascript", "application/x-javascript") ||
            document.body.trimStart().startsWith('<')) return failed("SearXNG returned HTML or an unsupported format; enable JSON search.")
        if (!boundedNesting(document.body, checkpoint)) return failed("SearXNG JSON nesting is invalid or too deep.")
        val root = try { JSONObject(document.body) } catch (_: org.json.JSONException) { return failed("SearXNG returned malformed JSON.") }
        val rows = root.optJSONArray("results") ?: return failed("SearXNG JSON did not contain a results list.")
        val texts = ArrayList<TextLead>(); val images = ArrayList<ImageLead>(); val seen = HashSet<String>()
        for (index in 0 until minOf(rows.length(), MAX_ROWS)) {
            checkpoint()
            val row = rows.optJSONObject(index) ?: continue
            val page = safeField(row, "url") ?: continue
            val title = clean(row.opt("title") as? String, 200).ifBlank { URI(page).host }
            if (category == Category.TEXT) {
                if (seen.add(page)) texts += TextLead(title, page, clean(row.opt("content") as? String, 1200))
                if (texts.size >= MAX_RESULTS) break
            } else {
                val image = safeField(row, "thumbnail_src") ?: safeField(row, "thumbnail") ?: safeField(row, "img_src") ?: continue
                if (seen.add(image)) images += ImageLead(title, page, image)
                if (images.size >= MAX_RESULTS) break
            }
        }
        checkpoint()
        val count = if (category == Category.TEXT) texts.size else images.size
        val partial = (root.optJSONArray("unresponsive_engines")?.length() ?: 0) > 0
        val detail = when {
            count > 0 -> if (category == Category.TEXT) "SearXNG result links and snippets received; snippets are not full-page evidence." else "SearXNG image links received; image download is checked separately."
            rows.length() == 0 -> "SearXNG JSON is reachable but returned no results."
            else -> if (category == Category.TEXT) "SearXNG returned no usable public HTTPS results." else "SearXNG returned no usable public HTTPS image links."
        } + if (partial) " Some server engines did not respond." else ""
        return Batch(requested, texts, images, detail, true)
    }
    private fun safeField(row: JSONObject, name: String) = (row.opt(name) as? String)?.let(PublicWebReader::safeUrl)
    private fun clean(value: String?, limit: Int): String {
        val text = value?.take(8192)?.let { BoundedHtml.text(it, limit) }
            ?.filterNot(Char::isISOControl).orEmpty()
        // HTML chunks have separating spaces; keep prose punctuation attached to its word.
        return buildString(text.length) {
            for (character in text) {
                if (character in ".,;:!?)]}") while (isNotEmpty() && last().isWhitespace()) setLength(length - 1)
                append(character)
            }
        }.trim().take(limit)
    }
    /** Bound recursion before the platform JSON parser; strings cannot conceal structural nesting. */
    private fun boundedNesting(body: String, checkpoint: () -> Unit): Boolean {
        var depth = 0; var quote = false; var escape = false
        body.forEachIndexed { index, c ->
            if (index % 4096 == 0) checkpoint()
            if (quote) {
                if (escape) escape = false else if (c == '\\') escape = true else if (c == '"') quote = false
            } else when (c) {
                '"' -> quote = true
                '{', '[' -> { depth++; if (depth > 16) return false }
                '}', ']' -> { depth--; if (depth < 0) return false }
            }
        }
        return depth == 0 && !quote
    }
}
