package com.plasticbuild.ripple

/** One session-owned derived title; never changes content timestamps or save ordering. */
internal class ChatTitleCache {
    private var source: String? = null
    private var result = ""

    // Keep imported/legacy oversized inputs from extending their retained lifetime here.
    internal val retainedSourceCharacters: Int get() = source?.length ?: 0

    fun title(messages: List<LumoMessage>, draft: String, screenSearch: Boolean): String {
        val firstText = messages.firstOrNull { it.role == "user" && !it.displayText.isNullOrBlank() }?.displayText
        val next = firstText ?: if (screenSearch) "Screen search"
            else if (messages.any { it.attachments.isNotEmpty() }) "Snapshot conversation" else draft
        if (next == source) return result
        result = next.replace(WHITESPACE, " ").trim().take(80).ifBlank { "New conversation" }
        source = next.takeIf { it.length <= MAX_SOURCE_CHARACTERS }
        return result
    }

    companion object {
        internal const val MAX_SOURCE_CHARACTERS = 16_000
        private val WHITESPACE = Regex("\\s+")
    }
}
