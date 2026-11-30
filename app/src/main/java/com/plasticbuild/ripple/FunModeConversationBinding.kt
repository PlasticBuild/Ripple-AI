package com.plasticbuild.ripple

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A fresh UI identity even when the payload (JJ's PretendTip) is a singleton. */
internal class FunModeUiEvent(val notice: FunModeNotice)

internal object FunModeAnswerPolicy {
    // Language/structured transformations must preserve their output contract.
    private val exactOutput = Regex("(?i)\\b(?:translate|translation|transcribe|transcription|copy|verbatim|json|csv|xml|code|respond exactly|reply exactly|say exactly)\\b")
    fun style(mode: FunMode, question: String): String =
        if (exactOutput.containsMatchIn(question)) "" else FunModePrompt.finalAnswerStyle(mode)

    fun style(selection: FunModeSelection, question: String): String =
        if (exactOutput.containsMatchIn(question)) ""
        else FunModePrompt.finalAnswerStyle(selection.mode, selection.instructions)
}

/** Carries only the accepted turn's optional style, never the app system prompt. */
internal class WebsiteFinalAnswerStyle(val text: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WebsiteFinalAnswerStyle> {
        fun append(text: String, style: String): String = if (style.isBlank()) text else text + "\n\n" + style

        /** Outbound/review copies may be styled; canonical correlation keeps the unstyled history. */
        fun history(history: List<LumoMessage>, style: String): List<LumoMessage> {
            if (style.isBlank()) return history
            val latest = history.lastOrNull() ?: return history
            require(latest.role == "user") { "Website style requires a current user message." }
            val visible = requireNotNull(latest.displayText) { "Website style requires visible current text." }
            require(visible.isNotBlank()) { "Website style requires visible current text." }
            val styled = append(visible, style)
            return history.dropLast(1) + latest.copy(text = styled, displayText = styled)
        }
    }
}
