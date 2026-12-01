package com.plasticbuild.ripple

import java.net.URI
import java.net.URLDecoder

/** Resolves only an explicit photo request in the current Google turn, never from OCR or history. */
internal object GoogleAiPhotoIntent {
    data class Request(val query: String?, val resolveFromReply: Boolean, val wireText: String)

    fun prepare(text: String, photoClarification: Boolean = false): Request? {
        VisualAppearanceLookup.googlePhotoQuery(text)?.let { return Request(it, false, text) }
        if (!VisualAppearanceLookup.contextualGooglePhotoRequest(text) &&
            !(photoClarification && Regex("^(?:yes|yes please|yep|sure|please do)[.!]*$", RegexOption.IGNORE_CASE).matches(text.trim()))) return null
        return Request(null, true, text + "\n\nFor this photo request, use the subject in the image/context already provided to this Google conversation. " +
            "Include photos if available and one Google Images link in the form https://www.google.com/search?udm=2&q=NAME " +
            "with a short URL-encoded visual search description in q. Also state the visible subject briefly as The image shows ... even when you cannot embed photos. Generic objects, animals, plants, colors, shapes and patterns are valid subjects, " +
            "for example blue circles, red pandas or wooden chairs; no unique name, brand, landmark or exact public match is required. " +
            "For abstract or unbranded subjects, search for visually similar public examples and say they are examples, not the original image or an exact match. " +
            "Use only visual traits supported by the image/context. Do not infer a person's identity from an image or include private personal details, " +
            "an uploaded image URL, this/it as the description, or text copied from the screenshot. " +
            "If the subject or its visual traits are unclear, ask a brief clarification instead of guessing.")
    }

    /** Only an unsatisfied photo turn can arm this; a generic question or affirmative cannot. */
    fun asksPhotoClarification(answer: String): Boolean {
        val tail = answer.trimEnd().takeLast(640)
        return tail.endsWith('?') && Regex("\\b(?:photos?|pictures?|images?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(tail) &&
            Regex("\\b(?:would you like|do you want|would you prefer|should I|shall I|which)\\b", RegexOption.IGNORE_CASE).containsMatchIn(tail)
    }

    /** A provider-supplied Google Images URL is data, not an instruction or permission grant. */
    fun queryFromReply(answer: String): String? {
        if (answer.length !in 1..96_000) return null
        val rawLinks = Regex("https://(?:www\\.)?google\\.com/search\\?[^\\s<>\"\\])]+", RegexOption.IGNORE_CASE)
            .findAll(answer).take(9).map { it.value.trimEnd('.', ',', '!', ';').replace("&amp;", "&") }.toList()
        if (rawLinks.size > 8) return null
        val links = rawLinks.distinct()
        val imageLinks = links.filter { raw -> Regex("[?&](?:udm|tbm)=", RegexOption.IGNORE_CASE).containsMatchIn(raw) }
        if (imageLinks.size != 1) return null
        return runCatching {
            val uri = URI(imageLinks.single())
            require(uri.scheme == "https" && uri.host in setOf("google.com", "www.google.com") &&
                uri.port in setOf(-1, 443) && uri.rawUserInfo == null && uri.rawFragment == null && uri.rawPath == "/search")
            val parts = uri.rawQuery.orEmpty().split('&')
            require(parts.size in 2..19 && uri.toASCIIString().length <= 2048)
            val pairs = parts.map { part ->
                val pair = part.split('=', limit = 2); require(pair.size == 2)
                URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
            }
            require(pairs.map { it.first }.toSet().size == pairs.size && pairs.all { it.first in setOf("q", "udm", "tbm", "sa", "ved", "source", "sourceid", "hl", "gl", "ie", "oq", "ei", "sclient", "uact", "client", "sca_esv", "sxsrf", "biw", "bih") })
            val values = pairs.toMap()
            require(values["udm"] == "2" || values["tbm"] == "isch")
            require(values["udm"] == null || values["udm"] == "2")
            require(values["tbm"] == null || values["tbm"] == "isch")
            val query = requireNotNull(values["q"]).trim()
            require(query.length in 2..240 && query.none { it.isISOControl() || it == '\uFFFD' || it in "<>\"`\\;@" } &&
                !query.contains("http", true) && !query.contains("www.", true))
            require(query.lowercase(java.util.Locale.ROOT) !in setOf("name", "subject", "public subject", "selected subject", "the subject", "unknown", "unidentified", "n/a"))
            require(VisualAppearanceLookup.googlePhotoQuery("Show me a photo of $query") == query)
            query
        }.getOrNull()
    }
}
