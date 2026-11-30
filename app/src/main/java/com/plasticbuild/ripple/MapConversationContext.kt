package com.plasticbuild.ripple

import com.plasticbuild.ripple.maps.AssistantPlaceLookup

/** Resolve explicit corrections only against the immediately preceding app-owned Maps turn. */
internal object MapConversationContext {
    private val correction = Regex("^(?:(?:oh|sorry|actually|no)[, ]+)?(?:I meant|I mean|it(?:'s| is)|the (?:name|spelling) is|that should be)\\s+(.+?)\\s*[.!?]*$", RegexOption.IGNORE_CASE)
    private val area = Regex("\\s+((?:in|near|around)\\s+.+|near me|nearby|around me)$", RegexOption.IGNORE_CASE)
    private val newTask = Regex("^(?:please\\s+)?(?:tell me (?:a|an|the|about|how|why|what)\\b|" +
        "explain (?:the|this|that|a|an|how|why|what)\\b|" +
        "(?:translate|summari[sz]e|write|rewrite|describe) (?:the|this|that|a|an)\\b)", RegexOption.IGNORE_CASE)

    fun query(text: String?, previous: List<LumoMessage>): String? {
        AssistantPlaceLookup.query(text)?.let { return it }
        val replacement = correction.matchEntire(text?.trim().orEmpty())?.groupValues?.get(1)?.trim()
            ?.takeIf { it.length in 1..350 && it.none(Char::isISOControl) } ?: return null
        if (newTask.containsMatchIn(replacement)) return null
        val last = previous.lastOrNull() ?: return null
        val user = if (last.role == "assistant" && "Maps" in last.tools) previous.dropLast(1).lastOrNull()
            else last.takeIf { it.role == "user" && it.request?.events?.any { event -> event.name == "Maps" } == true }
        if (user?.role != "user" || user.attachments.isNotEmpty()) return null
        val userIndex = previous.indexOfLast { it === user }
        val original = AssistantPlaceLookup.query(user.displayText)
            ?: query(user.displayText, previous.take(userIndex.coerceAtLeast(0))) ?: return null
        // Parse the new words with the normal safety checks. Neither assistant prose nor
        // screenshots can supply a destination, consent, or an executable tool request.
        // Quotes can delimit the corrected venue without turning a quoted task
        // into Maps authority. Keep an explicit area outside those delimiters.
        val quoteEnd = when (replacement.firstOrNull()) { '"' -> '"'; '\'' -> '\''; '“' -> '”'; '‘' -> '’'; else -> null }
        val end = quoteEnd?.let { replacement.indexOf(it, 1) } ?: -1
        val unquoted = if (end > 1) replacement.substring(1, end) + replacement.substring(end + 1) else replacement
        if (newTask.containsMatchIn(unquoted)) return null
        val named = AssistantPlaceLookup.query("where is $unquoted") ?: return null
        val suffix = area.find(original)?.groupValues?.get(1)
        return if (suffix != null && !area.containsMatchIn(named)) "$named $suffix" else named
    }
}
