package com.plasticbuild.ripple

/** Only the newest visible, user-authored command may request an online lookup.
 * This classification does not grant permission, read attachments, or invoke a model.
 */
internal object OnlineLookupIntent {
    // Recognize the retired name only to refuse an explicit old-source request.
    // Dropping it here would reinterpret that request as permission for another engine.
    private val polite = Regex("^(?:(?:please|can you|could you|would you|will you|I want you to|I'd like you to|specifically|explicitly)\\s+)+", RegexOption.IGNORE_CASE)
    private val unsafe = Regex("\\b(?:don't|do not|never|pretend|example|unless)\\b|[\\r\\n`;]", RegexOption.IGNORE_CASE)
    private val rejectedPrefix = Regex("^(?:don['’]t|do not|never|pretend|example|unless)\\b", RegexOption.IGNORE_CASE)
    private val prefix = Regex("^(?:check|look|search)(?: (?:it|this|that))? (?:online|on (?:the )?(?:internet|web))(?:\\s+(?:for|about))?(?:[ :]+(.*))?$", RegexOption.IGNORE_CASE)
    private val named = Regex("^(?:search|look up|check|research|find)(?: online)? (?:(?:on|using|through|with) )?(ask brave|brave ai|brave|duckduckgo|duck duck go|google|searxng|searx|lumo)(?: instead)?(?: for)?(?:[ :]+(.*))?$", RegexOption.IGNORE_CASE)
    private val useSource = Regex("^use (?:the )?(ask brave|brave ai|brave|duckduckgo|duck duck go|google|searxng|searx|lumo)(?: (?:tool|search engine))?(?: (?:instead|for (?:that|this|it)))?(?:[ :]+(?:to (?:search|check|look up|find|get)|for) (.+))?$", RegexOption.IGNORE_CASE)
    private val namedSuffix = Regex("^(.+?)[, .!?]+(?:please )?(?:use|check|search)(?: (?:on|with|using))? (?:the )?(ask brave|brave ai|brave|duckduckgo|duck duck go|google|searxng|searx|lumo)(?: (?:tool|search engine))?$", RegexOption.IGNORE_CASE)
    private val taskThenSource = Regex("^(?:search|look up|check|research|find)\\s+(.+?)\\s+(?:on|using|through|with)\\s+(?:the )?(ask brave|brave ai|brave|duckduckgo|duck duck go|google|searxng|searx|lumo)(?: (?:tool|search engine))?(?: instead)?$", RegexOption.IGNORE_CASE)
    private val referThenSource = Regex("^(?:look (?:it|this|that) up|check (?:it|this|that)|search (?:for )?(?:it|this|that)|try)(?:\\s+(?:on|using|through|with))?\\s+(?:the )?(ask brave|brave ai|brave|duckduckgo|duck duck go|google|searxng|searx|lumo)(?: (?:tool|search engine))?(?: instead)?$", RegexOption.IGNORE_CASE)
    private val suffix = Regex("^(.+?)[, ]+(?:please )?(?:check|look|search)(?: (?:it|this|that))? online[.!?]*$", RegexOption.IGNORE_CASE)
    private val general = Regex("^(?:look up|search(?: (?:the )?(?:web|internet|online))? for|research online(?: for| about)?)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val referenceOnly = Regex("^(?:it|this|that|this question|that question|the same question|the previous question|that instead)$", RegexOption.IGNORE_CASE)

    private val followUp = Regex("""\b(?:it|its|them|their|those|the (?:first|second|last|other|previous|same)|(?:that|this) (?:one|model|option|product|place|project|company))\b|^(?:and |what about |how about )""", RegexOption.IGNORE_CASE)

    fun isContextual(query: String, history: List<LumoMessage>): Boolean =
        history.lastOrNull()?.let { !SelectedTextSearch.isReference(it) } == true &&
            (followUp.containsMatchIn(query) || referenceOnly.matches(query) ||
                history.last().displayText?.trim()?.let { visible ->
                    request(command(visible))?.query?.let(referenceOnly::matches) == true
                } == true)

    /** Export only the preceding visible text turn, never its attachments or hidden prompt. */
    fun priorContext(history: List<LumoMessage>, query: String): List<LumoMessage> {
        if (!isContextual(query, history)) return emptyList()
        val previous = history.dropLast(1).takeLast(6)
        val users = previous.filter { it.role == "user" }
        val latest = users.lastOrNull() ?: return emptyList()
        if (visibleContext(latest) == null) return emptyList()
        val topic = users.asReversed().firstNotNullOfOrNull { item ->
            val visible = visibleContext(item) ?: return@firstNotNullOfOrNull null
            val parsed = request(command(visible))
            (parsed?.query ?: visible).takeIf {
                it.isNotBlank() && it != query && !referenceOnly.matches(it) && !followUp.containsMatchIn(it)
            }
        } ?: return emptyList()
        val userTopic = LumoMessage("user", topic)
        // Even a later local reply can quote surrounding OCR from a selected-text search.
        // Check the whole history because the reference may precede the six recent messages.
        if (history.any(SelectedTextSearch::isReference)) return listOf(userTopic)
        val reply = previous.dropWhile { it !== latest }.lastOrNull {
            it.role == "assistant" && it.taskPlanTaskId == null
        }
        return listOfNotNull(userTopic,
            reply?.let(::visibleContext)?.let { LumoMessage("assistant", it) })
    }

    private fun visibleContext(item: LumoMessage): String? = item.displayText?.takeIf {
        item.attachments.all(OnlineEvidenceCard::isCard) && !SelectedTextSearch.isReference(item) &&
            item.taskPlan == null && it.isNotBlank() && it.length <= 700 &&
            it.none { char -> char.isISOControl() && char != '\n' && char != '\t' }
    }

    fun contextualQuery(history: List<LumoMessage>, query: String): String {
        val topic = priorContext(history, query).firstOrNull()?.displayText ?: return query
        return "$query $topic".replace(Regex("""\s+"""), " ").take(AssistantHelpProtocol.MAX_TASK)
    }

    private data class Request(val query: String, val source: String? = null)
    private fun command(visible: String) = polite.replaceFirst(visible, "")
        .trimEnd('.', '!', '?').replace(Regex("\\s+please$", RegexOption.IGNORE_CASE), "").trim()
    private fun request(command: String): Request? = when {
        command.startsWith("Ask online:", true) -> Request(command.substring("Ask online:".length).trim())
        referThenSource.matches(command) -> Request("", referThenSource.matchEntire(command)!!.groupValues[1])
        taskThenSource.matches(command) -> taskThenSource.matchEntire(command)!!.let { Request(it.groupValues[1].trim(), it.groupValues[2]) }
        prefix.matches(command) -> Request(prefix.matchEntire(command)!!.groupValues[1].trim())
        named.matches(command) -> named.matchEntire(command)!!.let { Request(it.groupValues[2].trim(), it.groupValues[1]) }
        useSource.matches(command) -> useSource.matchEntire(command)!!.let { Request(it.groupValues[2].trim(), it.groupValues[1]) }
        namedSuffix.matches(command) -> namedSuffix.matchEntire(command)!!.let { Request(it.groupValues[1].trim().trimEnd('.', '!', '?'), it.groupValues[2]) }
        suffix.matches(command) -> Request(suffix.matchEntire(command)!!.groupValues[1].trim())
        general.matches(command) -> Request(general.matchEntire(command)!!.groupValues[1].trim())
        else -> null
    }
    private fun safe(value: String) = valid(value) && !unsafe.containsMatchIn(value) &&
        !value.startsWith('"') && !value.startsWith('“') && !value.startsWith('\'')
    private fun safeCommand(value: String) = valid(value) && !Regex("[\\r\\n`;]").containsMatchIn(value) &&
        !value.startsWith('"') && !value.startsWith('“') && !value.startsWith('\'') && !rejectedPrefix.containsMatchIn(command(value))

    fun task(history: List<LumoMessage>): String? {
        val latest = history.lastOrNull()?.takeIf { it.role == "user" } ?: return null
        val visible = latest.displayText?.trim()?.takeIf(::safeCommand) ?: return null
        // Only an anchored explicit command qualifies. Negation inside the
        // actual query ("why do not enter signs exist") is ordinary data.
        val requested = request(command(visible))?.query ?: return null
        if (requested.isNotEmpty() && !referenceOnly.matches(requested)) return requested.takeIf(::valid)
        // "Check it online" refers to the preceding visible question, not a
        // private photo/document, assistant output, or an entire earlier chat.
        // Skip earlier routing-only follow-ups: "use Google", then "use Brave"
        // must search the same question, never search the words "use Google".
        val earlier = history.dropLast(1)
        val previous = earlier.indexOfLast { item ->
            item.role == "user" && !item.displayText.isNullOrBlank() && request(command(item.displayText.trim()))?.let {
                it.query.isNotEmpty() && !referenceOnly.matches(it.query)
            } != false
        }
        if (previous < 0) return null
        val prior = earlier[previous].displayText!!.trim()
        return if (request(command(prior)) != null) task(earlier.take(previous + 1)) else prior.takeIf(::safe)
    }

    fun preferredSource(history: List<LumoMessage>): OnlineSource? {
        val latest = history.lastOrNull()?.takeIf { it.role == "user" }?.displayText?.trim() ?: return null
        if (task(history) == null) return null
        val source = request(command(latest))?.source
        return when (source?.lowercase(java.util.Locale.ROOT)) {
            "ask brave", "brave ai" -> OnlineSource.BRAVE_AI
            "brave" -> OnlineSource.BRAVE
            "duckduckgo", "duck duck go" -> OnlineSource.DUCKDUCKGO
            "google" -> OnlineSource.GOOGLE
            "searxng", "searx" -> OnlineSource.SEARXNG
            else -> null
        }
    }

    private fun valid(value: String) = value.isNotBlank() && value.length <= AssistantHelpProtocol.MAX_TASK &&
        value.none(Char::isISOControl) && '`' !in value
}
