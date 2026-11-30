package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.math.max

/** App-owned, query-only public image lookup. No model, chat history or personal media is sent. */
internal object VisualAppearanceLookup {
    const val NAME = "Image search"
    val SOURCES = listOf(OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE)
    data class Lead(val title: String, val pageUrl: String, val imageUrl: String)
    data class SearchBatch(val results: List<Lead>, val detail: String, val checked: Boolean,
        val retryPublicData: Boolean = false)
    data class SourceResult(val source: OnlineSource, val resultsUrl: String, val title: String = "",
        val pageUrl: String? = null, val imageUrl: String? = null, val jpeg: String? = null,
        val detail: String = "", val checked: Boolean = false, val searchEndpoint: String? = null)
    data class Report(val query: String, val sources: List<SourceResult>)

    /** Explicit retry of one failed source; completed source results never run again. */
    suspend fun retrySource(context: Context, previous: Report, source: OnlineSource,
        status: (String?) -> Unit = {},
        brave: (suspend (String, () -> Boolean) -> SearchBatch)? = null,
        browser: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)? = null,
        ownerAllowed: () -> Boolean = { true },
    ): Report {
        require(previous.sources.count { it.source == source } == 1)
        require(previous.sources.single { it.source == source }.jpeg == null)
        if (source !in ImageSearchSettings.sources(context)) throw IOException("This image source is no longer selected. Check Image search sources.")
        val replacement = prepareSources(context, previous.query, status, null, null, brave, browser, null,
            googleOnly = false, ownerAllowed = ownerAllowed, retrySources = listOf(source))
        currentCoroutineContext().ensureActive()
        if (!ownerAllowed()) throw CancellationException("The image result is no longer open")
        return mergeRetry(previous, replacement, source)
    }

    internal fun mergeRetry(previous: Report, replacement: Report, source: OnlineSource): Report {
        require(previous.query == replacement.query && replacement.sources.map { it.source } == listOf(source))
        require(previous.sources.count { it.source == source } == 1)
        require(previous.sources.single { it.source == source }.jpeg == null)
        return previous.copy(sources = previous.sources.map { if (it.source == source) replacement.sources.single() else it })
    }

    private val appearance = Regex("^(?:please\\s+)?(?:(?:can|could|would) you\\s+)?(?:please\\s+)?(?:(?:show me )?what (?:(?:does|do) )?(.+?) looks? like|(?:show|find|get|give)(?: me)? (?:some |a few |a |an )?(?:(?:web|online) )?(?:pictures?|images?|photos?|photographs?) of (.+?)|(?:search for|look up) (?:some |a few |a |an )?(?:(?:web|online) )?(?:pictures?|images?|photos?|photographs?) of (.+?))[?.!]*$", RegexOption.IGNORE_CASE)
    private val compound = Regex("\\b(?:and then|then|and (?:send|save|delete|upload|generate|make|create|change|compare|find|search|show|tell|explain|write)|but|instead|if|suppose|imagine)\\b", RegexOption.IGNORE_CASE)
    private val showSubject = Regex("^(?:please\\s+)?(?:(?:can|could|would) you\\s+)?(?:please\\s+)?show me (?:a |an |some )?(.+?)[?.!]*$", RegexOption.IGNORE_CASE)
    private val nonVisualSubject = Regex("^(?:how|why|what|which|who|when|where|whether|if|my|your|our|this|that|these|those|the (?:code|steps|answer|solution|proof|calculation)|code|steps?|instructions?|examples?|answers?|solutions?|proofs?|calculations?|lists?|tables?|summar(?:y|ies)|results?|ways?|methods?|commands?|errors?|logs?)(?:\\b|$)", RegexOption.IGNORE_CASE)
    // A bare "show me" can also request prose, code or private records. Keep those
    // in ordinary chat; explicit "show me a photo of ..." still supports broad subjects.
    private val nonVisualTask = Regex("\\b(?:poems?|poetry|stor(?:y|ies)|essays?|jokes?|recipes?|scripts?|programs?|functions?|algorithms?|queries|query|sql|code|passwords?|credentials?|accounts?|addresses|emails?|messages?|chats?|conversations?|logs?|calculations?|equations?|sequences?|numbers?|formulas?|proofs?|solutions?|instructions?|examples?|plans?|summar(?:y|ies)|reports?|translations?|explanations?|comparisons?|lists?)\\b", RegexOption.IGNORE_CASE)
    private fun extractTopic(text: String, allowBare: Boolean = true): String? {
        appearance.matchEntire(text)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.let { return it }
        if (!allowBare) return null
        val subject = showSubject.matchEntire(text)?.groupValues?.get(1)?.trim() ?: return null
        return subject.takeUnless { nonVisualSubject.containsMatchIn(it) || nonVisualTask.containsMatchIn(it) ||
            it.split(Regex("\\s+")).size > 6 || it.any { char -> char in "=+*/{}" } }
    }
    /** Inspect only the latest original user turn; never recover an older intent or quoted selection. */
    fun query(original: List<LumoMessage>): String? = query(original, explicitOnly = false)

    /** Exact standalone photo/image command only; no history, bare topic or crop inference. */
    fun explicitPhotoQuery(text: String): String? {
        val plain = text.trim().takeIf { it.length in 1..400 && it.none(Char::isISOControl) } ?: return null
        // A single conversational prefix does not supply the named subject.
        // Later compound actions and deictic subjects still fail query validation.
        val direct = plain.replaceFirst(Regex("^(?:then|also)\\s+", RegexOption.IGNORE_CASE), "")
        // The first appearance alternative asks for an explanation ("what does ...
        // look like"). Only the explicit photo/image alternatives authorize this
        // additional query; generic image intent handling below is unchanged.
        val explicit = appearance.matchEntire(direct)?.groupValues?.drop(2)?.any { it.isNotEmpty() } == true
        return if (explicit) query(listOf(LumoMessage("user", direct)), explicitOnly = true) else null
    }

    /** Latest typed Google turn only; named appearance requests use the established image policy. */
    fun googlePhotoQuery(text: String): String? {
        val direct = googlePhotoCommand(text) ?: return null
        if (contextualGooglePhotoRequest(text)) return null
        val normalized = direct.replaceFirst(Regex("\\bsend(?= (?:me )?(?:some |a few |a |an )?(?:(?:web|online) )?(?:pictures?|images?|photos?|photographs?))", RegexOption.IGNORE_CASE), "show")
        return query(listOf(LumoMessage("user", normalized)))?.takeUnless { contextualPhotoSubject(it) || privatePhotoSubject(it) }
    }

    /** A photo request without a named subject asks Google to resolve its own existing image context. */
    fun contextualGooglePhotoRequest(text: String): Boolean {
        val direct = googlePhotoCommand(text) ?: return false
        if (direct.any { it in "\"`<>\n\r" } || direct.startsWith("'") || compound.containsMatchIn(direct)) return false
        val photo = Regex("^(?:please\\s+)?(?:(?:can|could|would) you\\s+)?(?:please\\s+)?(?:show|find|get|give|send)(?: me)? (?:some |a few |a |an |another |more )?(?:(?:web|online) )?(?:pictures?|images?|photos?|photographs?)(?: of (.+?))?[?.!]*$", RegexOption.IGNORE_CASE).matchEntire(direct)
        if (photo != null) return photo.groupValues[1].trim().trimEnd('?', '.', '!').let { it.isBlank() || contextualPhotoSubject(it) }
        val appearanceTopic = appearance.matchEntire(direct)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: return false
        return contextualPhotoSubject(appearanceTopic)
    }

    private fun googlePhotoCommand(text: String): String? {
        val direct = text.trim().takeIf { it.length in 1..400 && it.none(Char::isISOControl) } ?: return null
        val command = direct.replaceFirst(Regex("^(?:then|also)\\s+", RegexOption.IGNORE_CASE), "")
            .replaceFirst(Regex("^(?:i said|i asked for|i meant)\\s+", RegexOption.IGNORE_CASE), "")
            .replaceFirst(Regex("\\s+please[?.!]*$", RegexOption.IGNORE_CASE), "")
        return if (Regex("^(?:some |a few |a |an |another |more )?(?:(?:web|online) )?(?:pictures?|images?|photos?|photographs?)(?: of .+)?[?.!]*$", RegexOption.IGNORE_CASE).matches(command))
            "Show me $command" else command
    }

    private fun contextualPhotoSubject(topic: String): Boolean = Regex(
        "^(?:(?:this|that|these|those|it|them|another|other|same)(?:\\s+.{1,80})?|(?:the\\s+)?(?:selected|circled|attached|uploaded)(?:\\s+.{1,80})?|(?:the\\s+)?(?:screenshot|selection|crop))$",
        RegexOption.IGNORE_CASE).matches(topic.trim().trimEnd('?', '.', '!'))

    private fun privatePhotoSubject(topic: String): Boolean = Regex(
        "^(?:my|your|our|his|her|their)\\b|\\b(?:passwords?|credentials?|accounts?|addresses|emails?|messages?|chats?|conversations?|bank statements?|medical records?)\\b",
        RegexOption.IGNORE_CASE).containsMatchIn(topic)

    private fun query(original: List<LumoMessage>, explicitOnly: Boolean): String? {
        val last = original.lastOrNull()?.takeIf { it.role == "user" && !it.selectedTextReference && !it.responseRegeneration } ?: return null
        val text = last.displayText?.trim()?.takeIf { it.length in 1..400 && it.none(Char::isISOControl) } ?: return null
        if (text.any { it in "\"`<>\n\r" } || text.startsWith("'") || compound.containsMatchIn(text)) return null
        val requestedTopic = extractTopic(text, allowBare = !explicitOnly && last.attachments.isEmpty()) ?: run {
            if (explicitOnly) return null
            val previous = original.dropLast(1).lastOrNull { it.role == "user" } ?: return null
            if (previous.selectedTextReference || previous.responseRegeneration || previous.attachments.isNotEmpty() ||
                extractTopic(previous.displayText?.trim() ?: return null) == null) return null
            val requested = OnlineLookupIntent.task(original) ?: return null
            if (requested == text) return null
            extractTopic(requested) ?: return null
        }
        val topic = requestedTopic.trim().trimEnd('?', '.', '!').trim()
        if (topic.length !in 2..240 || topic.contains(';') || topic.contains("http", true) ||
            topic.lowercase(Locale.ROOT) in setOf("this", "that", "it", "these", "those", "my photo", "my picture", "my image", "the attached image", "the attachment") ||
            Regex("\\b(?:attached|attachment|screenshot|above|earlier|previous|last (?:photo|image|picture)|my (?:photo|image|picture))\\b", RegexOption.IGNORE_CASE).containsMatchIn(topic)) return null
        return topic
    }

    fun resultsUrl(source: OnlineSource, query: String): String = when (source) {
        OnlineSource.BRAVE -> "https://search.brave.com/images?q=${Uri.encode(query)}"
        OnlineSource.DUCKDUCKGO -> "https://duckduckgo.com/?q=${Uri.encode(query)}&iax=images&ia=images"
        OnlineSource.GOOGLE -> "https://www.google.com/search?q=${Uri.encode(query)}&udm=2"
        else -> error("Unsupported image source")
    }

    suspend fun prepare(context: Context, query: String, status: (String?) -> Unit = {},
        fetch: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)? = null,
        thumbnail: (suspend (String, () -> Boolean) -> String)? = null,
        brave: (suspend (String, () -> Boolean) -> SearchBatch)? = null,
        browser: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)? = null,
        publicData: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)? = null,
        ownerAllowed: () -> Boolean = { true },
    ): Report = prepareSources(context, query, status, fetch, thumbnail, brave, browser, publicData,
        googleOnly = false, ownerAllowed = ownerAllowed)

    /** Same Google source only; does not broaden or rewrite saved source/privacy preferences. */
    suspend fun prepareGoogle(context: Context, query: String, status: (String?) -> Unit = {},
        browser: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)? = null,
        fetch: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)? = null,
        thumbnail: (suspend (String, () -> Boolean) -> String)? = null,
        publicData: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)? = null,
        ownerAllowed: () -> Boolean = { true },
    ): Report = prepareSources(context, query, status, fetch, thumbnail, null, browser, publicData,
        googleOnly = true, ownerAllowed = ownerAllowed)

    private suspend fun prepareSources(context: Context, query: String, status: (String?) -> Unit,
        fetch: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)?,
        thumbnail: (suspend (String, () -> Boolean) -> String)?,
        brave: (suspend (String, () -> Boolean) -> SearchBatch)?,
        browser: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)?,
        publicData: (suspend (OnlineSource, String, () -> Boolean) -> SearchBatch)?,
        googleOnly: Boolean, ownerAllowed: () -> Boolean, retrySources: List<OnlineSource>? = null,
    ): Report {
        require(query.isNotBlank() && query.length <= 240 && query.none(Char::isISOControl))
        val owner = currentCoroutineContext()
        val ghost = GhostOnlinePolicy.active()
        val selectedSources = ImageSearchSettings.sources(context)
        val sources = retrySources?.also { require(it.isNotEmpty() && it.distinct() == it && it.all { source -> source in selectedSources }) }
            ?: if (googleOnly) listOf(OnlineSource.GOOGLE) else selectedSources
        val searxng = if (OnlineSource.SEARXNG in sources) SearxngSettings.snapshot(context) else null
        val imageFingerprint = ImageSearchSettings.fingerprint(context)
        val fingerprint = OnlineSourceSettings.fingerprint(context)
        val localOnly = ChatRoutingSettings.localOnly(context)
        val googleEnabled = EngineSupport.enabled(context, "Google")
        fun unchanged() = ownerAllowed() && (searxng == null || SearxngSettings.current(context, searxng)) &&
            (!googleOnly || EngineSupport.enabled(context, "Google") == googleEnabled) && ChatRoutingSettings.localOnly(context) == localOnly && OnlineSourceSettings.fingerprint(context) == fingerprint &&
            ImageSearchSettings.fingerprint(context) == imageFingerprint
        fun checkpoint() { owner.ensureActive(); if (!unchanged()) throw CancellationException("Image search settings changed") }
        var ghostFailure: String? = null
        if (ghost && (!googleOnly || OnlineSource.GOOGLE in selectedSources) && sources.any { GhostOnlinePolicy.allowsSource(it) && OnlineSourceSettings.allowed(context, it, ghost = true) }) {
            try { GhostOnlinePolicy.requireImageSearch(context, query, sources.filter { GhostOnlinePolicy.allowsSource(it) }); checkpoint() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: IOException) { ghostFailure = "Not approved; nothing was sent online" }
        }
        val panels = mutableListOf<SourceResult>()
        try {
            for (source in sources) {
                checkpoint()
                // Each selected source gets its own bounded opportunity. A slow earlier
                // source must not consume Google's entire budget merely because it is last.
                // Sources remain within the conversation owner's 90-second tool limit.
                val deadline = System.nanoTime() + 18_000_000_000L
                fun remaining(maximum: Long) = minOf(maximum, maxOf(0L, (deadline - System.nanoTime()) / 1_000_000))
                val configuredEndpoint = if (source == OnlineSource.SEARXNG) searxng?.endpoint?.let(SearxngSettings::canonicalEndpoint) else null
                val url = if (source == OnlineSource.SEARXNG) {
                    if (configuredEndpoint != null) runCatching { SearxngSearch.resultsUrl(requireNotNull(searxng), query, SearxngSearch.Category.IMAGES) }.getOrDefault("") else ""
                } else resultsUrl(source, query)
                val endpoint = configuredEndpoint?.takeIf { url.isNotBlank() }
                val blocked = when {
                    localOnly -> "Local only is on; nothing was sent online"
                    googleOnly && OnlineSource.GOOGLE !in selectedSources -> "Google Images is not selected in Image search sources; nothing was sent online"
                    ghost && !GhostOnlinePolicy.allowsSource(source) -> "Unavailable in Ghost chats"
                    source == OnlineSource.SEARXNG && !SearxngSettings.imagesReady(context) -> "Configure and test SearXNG image results in Web sources; nothing was sent online"
                    source == OnlineSource.SEARXNG && url.isBlank() -> "The SearXNG image query is too long for this endpoint; nothing was sent online"
                    source == OnlineSource.GOOGLE && !EngineSupport.enabled(context, "Google") -> "Enable Google in Search & browser → Search engines to use Google Images"
                    !OnlineSourceSettings.allowed(context, source, ghost) -> "${source.title} is disabled in Search & browser → Web search sources"
                    ghostFailure != null -> ghostFailure
                    else -> null
                }
                if (blocked != null) { panels += SourceResult(source, url, detail = blocked, searchEndpoint = endpoint); continue }
                val allowed = { owner.isActive && unchanged() && !ChatRoutingSettings.localOnly(context) && OnlineSourceSettings.allowed(context, source, ghost) }
                status("Checking ${source.title} images…")
                val batch = try {
                    val renderedAlternative = source in setOf(OnlineSource.GOOGLE, OnlineSource.DUCKDUCKGO) && browser != null
                    withTimeoutOrNull(remaining(if (renderedAlternative) 14_000 else 10_000)) {
                        if (fetch != null) fetch(source, query, allowed)
                        else if (source == OnlineSource.SEARXNG) {
                            val response = SearxngSearch.search(requireNotNull(searxng), query, SearxngSearch.Category.IMAGES, allowed)
                            SearchBatch(response.images.map { Lead(it.title, it.pageUrl, it.imageUrl) }, response.detail, response.checked)
                        }
                        else if (source in RenderedImagePage.SOURCES && browser != null) {
                            val rendered = browser(source, query, allowed)
                            // A failed DOM reader is not the source's image API. Try its
                            // existing query-only data reader once, within this same18s budget.
                            // Challenges, foreign pages, pause and permission loss never opt in.
                            if (renderedAlternative && rendered.retryPublicData && !rendered.checked && rendered.results.isEmpty()) {
                                checkpoint()
                                if (!allowed()) throw CancellationException("Image source settings changed")
                                publicData?.invoke(source, query, allowed) ?: fetchSource(source, query, allowed)
                            } else rendered
                        }
                        else if (source == OnlineSource.BRAVE) brave?.invoke(query, allowed)
                            ?: SearchBatch(emptyList(), "Brave Images needs the current chat browser; open image results", false)
                        else fetchSource(source, query, allowed)
                    } ?: SearchBatch(emptyList(), "Image lookup timed out; try another source", false)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { SearchBatch(emptyList(), PublicWebReader.failureReason(failure), false) }
                checkpoint()
                val leads = batch.results.asSequence().take(6).mapNotNull(::validatedLead).toList()
                if (leads.isEmpty() || !batch.checked) {
                    panels += SourceResult(source, url, detail = batch.detail.take(300), checked = batch.checked, searchEndpoint = endpoint)
                    continue
                }
                var lead = leads.first()
                var jpeg: String? = null
                var failure: String? = null
                for (candidate in leads) {
                    checkpoint()
                    try {
                        jpeg = withTimeoutOrNull(remaining(8_000)) { (thumbnail ?: ::fetchThumbnail)(candidate.imageUrl, allowed) }
                        if (jpeg != null) { lead = candidate; break }
                        failure = "Image lookup timed out; try another source"
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failed: Exception) { failure = PublicWebReader.failureReason(failed) }
                }
                checkpoint()
                panels += SourceResult(source, url, lead.title, lead.pageUrl, lead.imageUrl, jpeg,
                    if (jpeg == null) "Image result found; thumbnail unavailable: ${failure.orEmpty()}" else "Thumbnail fetched from this source result", true, endpoint)
            }
            checkpoint()
            return Report(query, panels.toList())
        } finally { status(null) }
    }

    private fun validatedLead(lead: Lead): Lead? {
        val page = PublicWebReader.safeUrl(lead.pageUrl) ?: return null
        val image = PublicWebReader.safeUrl(lead.imageUrl) ?: return null
        return Lead(lead.title.filterNot(Char::isISOControl).trim().take(240).ifBlank { "Image result" }, page, image)
    }

    /** Public-search formats are data only. Challenges/JS walls are returned honestly, never bypassed. */
    internal suspend fun fetchSource(source: OnlineSource, query: String, allowed: () -> Boolean,
        read: suspend (String, Boolean, () -> Boolean) -> PublicWebDocument = { url, json, permit ->
            if (json) PublicWebReader.fetchDuckImageJson(url, permit) else PublicWebReader.fetch(url, permit)
        },
    ): SearchBatch {
        currentCoroutineContext().ensureActive()
        if (!allowed()) throw CancellationException("Image source settings changed")
        // A source ID alone cannot select an instance. The configured route above
        // binds its endpoint snapshot and permission through SearxngSearch instead.
        if (source == OnlineSource.SEARXNG) return SearchBatch(emptyList(), "Configure and test SearXNG image results in Web search sources", false)
        if (source.retired) return SearchBatch(emptyList(), "This source has been removed", false)
        val url = resultsUrl(source, query)
        val document = read(url, false, allowed)
        currentCoroutineContext().ensureActive()
        if (!allowed()) throw CancellationException("Image source settings changed")
        if (!RenderedImagePage.owns(document.url, source, query))
            return SearchBatch(emptyList(), "Image source changed its query page; open image results", false)
        if (document.status != 200) return SearchBatch(emptyList(), "HTTP ${document.status}", false)
        if (document.body.length > PublicWebReader.MAX_BYTES) return SearchBatch(emptyList(), "Response too large", false)
        if (PublicWebReader.challenge(document.body)) return SearchBatch(emptyList(), "Challenge requires opening the source", true)
        // Actual bounded image links/token data can coexist with a generic noscript
        // notice. The source challenge check above always takes precedence.
        if (source == OnlineSource.GOOGLE) {
            val leads = parseGoogle(document.body)
            return SearchBatch(leads, if (leads.isEmpty()) "No readable image results; open the source" else "Image result links checked", true)
        }
        if (source != OnlineSource.DUCKDUCKGO) return SearchBatch(emptyList(), "Unsupported source", false)
        val token = duckToken(document.body) ?: return SearchBatch(emptyList(), "No readable image results; open the source", true)
        val jsonUrl = "https://duckduckgo.com/i.js?l=us-en&o=json&q=${Uri.encode(query)}&vqd=${Uri.encode(token)}&p=1"
        val json = read(jsonUrl, true, allowed)
        currentCoroutineContext().ensureActive()
        if (!allowed()) throw CancellationException("Image source settings changed")
        if (json.url != jsonUrl) return SearchBatch(emptyList(), "Image data left the exact query endpoint; open image results", false)
        if (json.status != 200 && json.status != 202) return SearchBatch(emptyList(), "HTTP ${json.status}", true)
        if (json.body.length > PublicWebReader.MAX_BYTES || json.body.toByteArray(Charsets.UTF_8).size > PublicWebReader.MAX_BYTES)
            return SearchBatch(emptyList(), "Response too large", true)
        if (PublicWebReader.challenge(json.body))
            return SearchBatch(emptyList(), "Challenge requires opening the source", true)
        val record = try { JSONObject(json.body) } catch (_: org.json.JSONException) {
            return SearchBatch(emptyList(), "Unreadable image response (HTTP ${json.status}); open the source", true)
        }
        if (record.has("challenge")) return SearchBatch(emptyList(), "Challenge requires opening the source", true)
        val leads = parseJson(json.body, OnlineSource.DUCKDUCKGO)
        return SearchBatch(leads, if (leads.isNotEmpty()) "Image result links checked"
            else if (json.status == 202) "HTTP 202 without readable image results; open the source"
            else "No readable image results; open the source", true)
    }

    internal fun duckToken(html: String): String? {
        if (html.length > PublicWebReader.MAX_BYTES || PublicWebReader.challenge(html)) return null
        return Regex("\\bvqd\\s*[:=]\\s*['\"]([A-Za-z0-9-]{1,160})['\"]").find(html)?.groupValues?.get(1)
    }

    internal fun parseJson(body: String, source: OnlineSource, checkpoint: () -> Unit = {}): List<Lead> {
        if (source != OnlineSource.DUCKDUCKGO) return emptyList()
        if (body.length > PublicWebReader.MAX_BYTES || body.toByteArray(Charsets.UTF_8).size > PublicWebReader.MAX_BYTES) return emptyList()
        val root = JSONObject(body)
        if (root.has("challenge")) return emptyList()
        val rows = root.optJSONArray("results") ?: return emptyList()
        val leads = mutableListOf<Lead>()
        for (index in 0 until minOf(rows.length(), 200)) {
            checkpoint()
            val row = rows.optJSONObject(index) ?: continue
            val page = row.optString("url")
            val image = listOf(row.optString("thumbnail"), row.optString("image"))
                .firstNotNullOfOrNull { PublicWebReader.safeUrl(it) } ?: continue
            validatedLead(Lead(row.optString("title"), page, image))?.let { lead ->
                if (leads.none { it.imageUrl == lead.imageUrl }) leads += lead
            }
            if (leads.size == 6) break
        }
        return leads
    }

    internal fun parseGoogle(html: String, checkpoint: () -> Unit = {}): List<Lead> {
        if (html.length > PublicWebReader.MAX_BYTES || PublicWebReader.challenge(html)) return emptyList()
        return BoundedHtml.imageLinks(html, checkpoint).mapNotNull { link ->
            checkpoint()
            val raw = when {
                link.href.startsWith("/imgres?") -> "https://www.google.com${link.href}"
                link.href.startsWith("https://www.google.com/imgres?") -> link.href
                else -> return@mapNotNull null
            }
            val uri = Uri.parse(raw)
            val page = uri.getQueryParameter("imgrefurl") ?: return@mapNotNull null
            val image = PublicWebReader.safeUrl(link.src) ?: uri.getQueryParameter("imgurl") ?: return@mapNotNull null
            validatedLead(Lead(link.title, page, image))
        }.distinctBy { it.imageUrl }.take(6)
    }

    private suspend fun fetchThumbnail(url: String, allowed: () -> Boolean): String = withContext(Dispatchers.IO) {
        val owner = currentCoroutineContext()
        fun checkpoint() { owner.ensureActive(); if (!allowed()) throw CancellationException("Image source settings changed") }
        checkpoint()
        val response = PublicWebReader.fetchImage(url, allowed)
        if (response.status != 200) throw IOException("Image HTTP ${response.status}")
        try { jpeg(response.bytes, ::checkpoint) } finally { response.bytes.fill(0) }
    }

    /** Decode only bounded raster bytes, then store a small owned JPEG. Never execute SVG or remote content. */
    internal fun jpeg(bytes: ByteArray, checkpoint: () -> Unit = {}): String {
        require(bytes.size in 1..PublicWebReader.MAX_IMAGE_BYTES)
        checkpoint()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..8192 && bounds.outHeight in 1..8192 && bounds.outWidth.toLong() * bounds.outHeight <= 16_777_216)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        var result: ByteArray? = null
        try {
            checkpoint()
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw IOException("Invalid image")
            decoded = bitmap
            checkpoint()
            val factor = minOf(1.0, 512.0 / max(bitmap.width, bitmap.height))
            val small = if (factor < 1) Bitmap.createScaledBitmap(bitmap, maxOf(1, (bitmap.width * factor).toInt()), maxOf(1, (bitmap.height * factor).toInt()), true) else bitmap
            scaled = small
            val output = ByteArrayOutputStream()
            require(small.compress(Bitmap.CompressFormat.JPEG, 82, output))
            val encoded = output.toByteArray()
            result = encoded
            require(encoded.size <= PublicWebReader.MAX_IMAGE_BYTES)
            checkpoint()
            return Base64.encodeToString(encoded, Base64.NO_WRAP)
        } finally {
            result?.fill(0)
            if (scaled !== decoded) scaled?.recycle()
            decoded?.recycle()
        }
    }
}
