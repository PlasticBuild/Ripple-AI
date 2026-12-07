package com.plasticbuild.ripple

/** A bounded, text-only fallback for a clearly unresolved Fusion reply. */
internal object LocalLookupFallback {
    private val uncertainty = Regex(
        """^(?:sorry[, .!]+|unfortunately[, ]+)*(?:I (?:don['’]t know|do not know|can['’]t (?:verify|confirm|find|answer)|cannot (?:verify|confirm|find|answer)|don['’]t have (?:enough|the|access)|do not have (?:enough|the|access)|am not sure)|I['’]m not sure)\b""",
        RegexOption.IGNORE_CASE)
    private val localOnly = Regex(
        """\b(?:offline|without (?:the )?(?:internet|web)|do not (?:browse|search|look up)|don['’]t (?:browse|search|look up)|keep (?:this|it) local|my|our|earlier in (?:the|this) chat)\b""",
        RegexOption.IGNORE_CASE)

    private val factualQuestion = Regex(
        """^(?:please\s+)?(?:who|what|when|where|which|does|did|is|are|how (?:much|many|long|old|often|far))\b""",
        RegexOption.IGNORE_CASE)

    fun declined(answer: String): Boolean = uncertainty.containsMatchIn(answer.trimStart())

    fun question(history: List<LumoMessage>): String? {
        if (history.any { it.attachments.isNotEmpty() || SelectedTextSearch.isReference(it) }) return null
        return history.lastOrNull()?.takeIf { it.role == "user" }?.displayText?.trim()?.takeIf {
            it.isNotBlank() && it.length <= AssistantHelpProtocol.MAX_TASK &&
                it.none(Char::isISOControl) && factualQuestion.containsMatchIn(it) && !localOnly.containsMatchIn(it)
        }
    }
}
