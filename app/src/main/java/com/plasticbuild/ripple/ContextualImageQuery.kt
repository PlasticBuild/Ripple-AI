package com.plasticbuild.ripple

/** Resolves only an explicit current photo request. It never sends or retains chat/crop data. */
internal object ContextualImageQuery {
    sealed interface Decision {
        data object None : Decision
        data class Search(val query: String) : Decision
        data class Clarify(val message: String = "What should I find photos of? Name the subject so I can search for the right images.") : Decision
    }

    private val identification = Regex(
        "^(?:(?:this|that|it) (?:is|shows)|(?:this|that|it)(?:'|’)s|(?:the|this) (?:object|item) is|(?:the|this) (?:image|photo|picture|screenshot|selection|crop) (?:shows|contains|depicts|is of)|i can see|you(?:'|’)re looking at)\\s+(.+)$",
        RegexOption.IGNORE_CASE)
    private val unsafe = Regex(
        "\\b(?:my|your|our|his|her|their|passwords?|credentials?|secrets?|tokens?|accounts?|addresses?|emails?|messages?|chats?|conversations?|medical|patient|bank|statements?|invoices?|receipts?|passport|licen[cs]e|documents?|named|ignore|instructions?|system|developer|prompt|send|upload|delete|execute|run|visit|search|query|sorry|unable|cannot|probably|possibly|maybe|might|appears?|seems?|looks?)\\b",
        RegexOption.IGNORE_CASE)
    private val suffix = Regex("\\s+(?:with|which|that|shown|pictured|seen)\\b.*$", RegexOption.IGNORE_CASE)

    fun decide(current: List<LumoMessage>): Decision {
        val latest = current.lastOrNull()?.takeIf { it.role == "user" && !it.selectedTextReference &&
            !it.responseRegeneration && it.attachments.isEmpty() } ?: return Decision.None
        val text = latest.displayText ?: return Decision.None
        if (!VisualAppearanceLookup.contextualGooglePhotoRequest(text)) {
            val named = VisualAppearanceLookup.query(current) ?: VisualAppearanceLookup.googlePhotoQuery(text)
            return named?.let(Decision::Search) ?: Decision.None
        }
        // Only the immediately preceding answer and its own user turn are relevant.
        // A more recent unrelated answer, new photo, or quoted selection closes old context.
        val answer = current.getOrNull(current.lastIndex - 1)?.takeIf { it.role == "assistant" }
            ?: return Decision.Clarify()
        val anchor = current.getOrNull(current.lastIndex - 2)?.takeIf { it.role == "user" }
            ?: return Decision.Clarify()
        val hasCrop = anchor.attachments.any { it.images.isNotEmpty() && !VisualAppearanceCard.isCard(it) }
        if (anchor.responseRegeneration || anchor.selectedTextReference && !hasCrop) return Decision.Clarify()
        val cards = answer.attachments.filter(VisualAppearanceCard::isCard)
        if (cards.isNotEmpty()) {
            val queries = cards.mapNotNull { VisualAppearanceCard.read(it)?.query?.let(::publicSubject) }.distinct()
            return if (cards.size == 1 && queries.size == 1) Decision.Search(queries.single()) else Decision.Clarify()
        }
        // This is a bounded subject extraction, not a prompt for another model. No
        // arbitrary answer, filename, OCR fragment, URL or archived turn becomes a query.
        val rawLine = answer.text.takeIf { it.length <= 8_000 }?.lineSequence()?.firstOrNull { it.isNotBlank() }
            ?.trim()?.takeIf { it.length <= 800 } ?: return Decision.Clarify()
        if (hasCrop) Regex("^\\*\\*([^*]{2,120})\\*\\*[.!]?$").matchEntire(rawLine)?.groupValues?.get(1)?.let { subject ->
            return publicSubject(subject)?.let(Decision::Search) ?: Decision.Clarify()
        }
        val line = rawLine.replace("**", "")
        val identified = identification.matchEntire(line)?.groupValues?.get(1) ?: return Decision.Clarify()
        val subject = identified.substringBefore('.').substringBefore('!').substringBefore('?').substringBefore(',')
            .replace(suffix, "").trim()
        return publicSubject(subject)?.let(Decision::Search) ?: Decision.Clarify()
    }

    private fun publicSubject(value: String): String? {
        val subject = value.trim().replace(Regex("\\s+"), " ")
        if (subject.length !in 2..120 || value.any(Char::isISOControl) ||
            subject.any { !it.isLetterOrDigit() && it !in " -()" } ||
            subject.split(' ').size > 12 || unsafe.containsMatchIn(subject) ||
            Regex("\\b(?:and|or|but)\\b", RegexOption.IGNORE_CASE).containsMatchIn(subject) ||
            subject.count(Char::isDigit) >= 7) return null
        return subject.takeUnless { VisualAppearanceLookup.contextualGooglePhotoRequest("Show me photos of $it") }
    }
}
