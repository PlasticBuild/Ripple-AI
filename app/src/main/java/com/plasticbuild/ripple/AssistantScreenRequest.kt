package com.plasticbuild.ripple

/** Current screen context is opt-in for this turn; ordinary deictic words are insufficient. */
internal object AssistantScreenRequest {
    private val currentScreen = Regex("\\b(?:on (?:my|the|this) screen|(?:my|this|current) screen|what (?:am i|are we) looking at)\\b", RegexOption.IGNORE_CASE)
    fun requested(text: String) = currentScreen.containsMatchIn(text.take(8000))
}
