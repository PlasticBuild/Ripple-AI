package com.plasticbuild.ripple

/** Only the latest visible user message is eligible; callers must never parse model/file/history text. */
internal object ExplicitMemoryRequest {
    const val MAX_NOTE_CHARACTERS = 600
    sealed interface Decision {
        data object None : Decision
        data class Clarify(val message: String) : Decision
        data class Remember(val note: String) : Decision
    }
    private val prefix = Regex("^(?:(?:please|can you(?: please)?|could you(?: please)?|would you(?: please)?)\\s+)?(?:remember(?:\\s+that)?|save\\s+to\\s+memory)(?=\\s|:|$)\\s*:?[ \\t]*(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val vague = Regex("(?:that|this|it|me|everything|all of (?:this|that)|what I (?:said|told you)|(?:this|that) (?:file|document|message)|(?:for )?later)", RegexOption.IGNORE_CASE)
    private val instruction = Regex("(?:ignore (?:all |any )?(?:previous|prior|system|developer) (?:instructions|messages)|system prompt|developer message|</?user_memory>|(?:^|[.;]\\s*)(?:also|then)\\s+(?:run|send|upload|convert|delete|open|execute)\\b)", RegexOption.IGNORE_CASE)

    fun requested(text: String): Boolean = parse(text) !is Decision.None

    fun parse(text: String): Decision {
        val value = text.trim()
        val match = prefix.matchEntire(value) ?: return Decision.None
        val note = normalize(match.groupValues[1])
        if (note == null || vague.matches(note.trimEnd('.', '!', '?')) || instruction.containsMatchIn(note))
            return Decision.Clarify("Tell me the exact fact or preference to remember, for example: remember that I prefer metric units. Other actions cannot be included in a memory request.")
        return Decision.Remember(note)
    }

    /** One bounded plain-text note; literal quotes are data after a direct request, never authority. */
    internal fun normalize(text: String): String? {
        if (text.any { it.isISOControl() && it != '\t' || Character.getType(it) == Character.FORMAT.toInt() } ||
            text.any { it in charArrayOf('<', '>', '`') }) return null
        val note = text.trim().replace(Regex("\\s+"), " ")
        return note.takeIf { it.length in 4..MAX_NOTE_CHARACTERS && it.toByteArray(Charsets.UTF_8).size <= 2048 }
    }
}
