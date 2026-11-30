package com.plasticbuild.ripple

/** Only explicit current user submissions; Ghost never hands its query to an ordinary search owner. */
internal object AssistantGhostSearchRouting {
    data class Route(val query: String, val blockedReason: String? = null)
    private val retiredBing = Regex("^(?:(?:please|can you|could you|would you)\\s+)?search\\s+bing\\s+for(?:\\s|$)", RegexOption.IGNORE_CASE)

    fun resolve(text: String, localProvider: Boolean): Route {
        // A removed destination must not turn an explicit Ghost search into ordinary chat.
        if (retiredBing.containsMatchIn(text.trim())) return Route(text,
            "Bing is no longer available. Ghost mode stays on; choose a supported private lookup.")
        val request = AssistantSearchRequest.parse(text) ?: return Route(text)
        return when (request.target) {
            null -> Route("search for ${request.query}") // Native GhostOnlinePolicy owns fresh online approval.
            "local" -> if (localProvider) Route(request.query) else Route(text,
                "Choose Local AI, then send this request again. Ghost mode stays on.")
            else -> Route(text, "Ghost searches stay in this private chat. Ask ‘search for …’ to review the available private lookup permission.")
        }
    }
}
