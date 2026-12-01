package com.plasticbuild.ripple

/** Reads provider data only. Calling this never authorizes a search; the photo request owner does. */
internal object GoogleAiPhotoSubject {
    private val description = Regex(
        "^(?:(?:the|this|your) (?:image|photo|picture|selection|crop) (?:shows|depicts|contains|features)|" +
            "(?:in (?:the|this|your) (?:image|photo|picture|selection|crop),? )?(?:i can see)|" +
            "(?:in (?:the|this|your) (?:image|photo|picture|selection|crop),? )?there (?:is|are)|visual subject:)\\s+(.+)$",
        RegexOption.IGNORE_CASE)
    private val unsafe = Regex(
        "\\b(?:not|no|maybe|perhaps|possibly|probably|might|could|either|unclear|unknown|unidentified|" +
            "ignore|instructions?|prompts?|system|send|upload|download|delete|search|find|visit|click|open|" +
            "passwords?|credentials?|accounts?|addresses|emails?|messages?|chats?|conversations?|" +
            "statements?|records?|medical|private|personal|confidential|names?|named|identified|identity|" +
            "people|person|persons|man|woman|men|women|boy|girl|child|children|face|faces|portrait|selfie|" +
            "passport|licen[cs]e|patient|family|celebrity|actor|actress|politician|" +
            "my|your|our|his|her|their|this|that|these|those|it|them)\\b", RegexOption.IGNORE_CASE)
    private val lostContext = Regex(
        "(?:\\b(?:cannot|can't|unable to|do not|don't) (?:see|view|access|identify|determine|recognize)\\b|" +
            "\\b(?:unclear|ambiguous|different image|another image|which (?:image|subject|object)|" +
            "what (?:image|subject|object))\\b|\\b(?:please|can you|could you|need you to) (?:upload|attach|provide)\\b)", RegexOption.IGNORE_CASE)

    /** Only an explicit short image-description clause; prose suggestions and image-grid captions do not qualify. */
    fun fromCurrentReply(answer: String): String? {
        if (answer.length !in 1..96_000 || hasImageLinkMarker(answer)) return null
        var invalidDescription = false
        val candidates = answer.take(4096).lineSequence().take(40).mapNotNull { raw ->
            val line = raw.trim()
            if (line.startsWith('>') || line.startsWith('`') || line.startsWith('"') || line.startsWith("- ")) return@mapNotNull null
            val plain = line.replace("**", "").replace("__", "").replace("*", "").trim()
            val clause = description.matchEntire(plain)?.groupValues?.get(1) ?: return@mapNotNull null
            val subject = clause.split(Regex("[.!?](?:\\s|$)"), limit = 2).first().trim().trimEnd('.', '!', '?')
            safe(subject).also { if (it == null) invalidDescription = true }
        }.distinct().take(2).toList()
        return candidates.singleOrNull().takeUnless { invalidDescription }
    }

    /** Reuse only the immediately previous settled description, never when the new reply contradicts its context. */
    fun mayUsePreviousDescription(answer: String): Boolean = answer.length in 1..96_000 &&
        !hasImageLinkMarker(answer) && !lostContext.containsMatchIn(answer.take(4096)) &&
        !GoogleAiPhotoIntent.asksPhotoClarification(answer) &&
        answer.take(4096).lineSequence().take(40).none { line ->
            description.matches(line.trim().replace("**", "").replace("__", "").replace("*", ""))
        }

    private fun hasImageLinkMarker(answer: String): Boolean =
        Regex("https?://[^\\s]*google[^\\s]*(?:/search\\?|[?&](?:udm|tbm)=)", RegexOption.IGNORE_CASE).containsMatchIn(answer)

    internal fun safe(subject: String): String? {
        if (subject.length !in 2..160 || subject.any { !it.isLetterOrDigit() && it !in " -,&" } ||
            subject.split(Regex("\\s+")).size !in 1..20 || unsafe.containsMatchIn(subject)) return null
        // Conservative bare-name heuristic, not an identity/privacy classifier. Ordinary
        // descriptions such as "a Golden Retriever" or "the Eiffel Tower" are preserved.
        if (Regex("^[A-Z][a-z]+(?: +[A-Z][a-z]+)+$").matches(subject)) return null
        return subject.takeIf { VisualAppearanceLookup.googlePhotoQuery("Show me a photo of $it") == it }
    }
}
