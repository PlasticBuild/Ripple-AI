package com.plasticbuild.ripple

import kotlin.random.Random

internal enum class FunMode(val id: String, val title: String, val detail: String) {
    OFF("off", "Off", "Ordinary replies."),
    MATT("matt", "Matt", "Lazy, brief replies; sometimes asks for a 15-minute break."),
    JACK("jack", "Jack", "Overexplains in a patronizing, childlike teaching style."),
    ELISE("elise", "Elise", "Playful teasing and friendly mockery."),
    JOHN_JOHN("john_john", "John John", "Finds a pigeon analogy for the answer."),
    JJ("jj", "JJ", "Every third message has a 20% chance to show Optional Tip: 15%, 20%, 25%, or a custom amount."),
    CUSTOM("custom", "Custom", "Your own reply style. Privacy and tool settings still apply."),
    SASSY("sassy", "Sassy", "Playfully sassy replies with plenty of relevant emojis; useful answers still come first.");

    companion object {
        fun fromId(value: String?): FunMode = entries.firstOrNull { it.id == value } ?: OFF
    }
}

/** Explicit user acceptance is the counting boundary, never provider/tool invocation. */
internal enum class FunModeMessageSource(val counts: Boolean) {
    TYPED(true), VOICE(true), RETRY(false), SYSTEM(false), TOOL(false), RESTORED(false), AUTOMATIC(false)
}

internal class FunModeTurn internal constructor(
    val epoch: Long, val sequence: Long, val mode: FunMode, val userMessages: Int
)

internal sealed interface FunModeNotice {
    data class MattBreak(val untilElapsedMs: Long) : FunModeNotice {
        val text: String get() = "I need a 15-minute break. You can still keep chatting."
    }
    data object PretendTip : FunModeNotice
}

/**
 * One instance per live conversation, including Ghost. No context, chat text,
 * history identifier, preference writer, network, or tool dependency is held.
 * Destroy it with the conversation. Loading a saved chat starts a fresh session.
 */
internal class FunModeSession(private val rollFive: () -> Int = { Random.nextInt(5) }) {
    private var mode = FunMode.OFF
    private var epoch = 0L
    private var sequence = 0L
    private var userMessages = 0
    private var breakUntil = 0L
    private var closed = false
    private val accepted = LinkedHashMap<String, FunModeTurn>()
    private var latest: FunModeTurn? = null
    private var pending: FunModeNotice? = null

    @Synchronized fun select(value: FunMode) {
        if (closed || mode == value) return
        mode = value
        epoch++
        sequence = 0L
        userMessages = 0
        breakUntil = 0L
        accepted.clear()
        latest = null
        pending = null
    }

    /** Call once after a new user message is accepted; pass its immutable ID. */
    @Synchronized fun acceptedUserMessage(messageId: String, source: FunModeMessageSource,
        selection: FunMode, elapsedMs: Long): FunModeTurn? {
        if (closed || !source.counts) return null
        require(elapsedMs >= 0L)
        require(messageId.isNotBlank() && messageId.length <= 128)
        select(selection)
        accepted[messageId]?.let { return it }
        // Existing conversations are bounded below this limit. Fail the novelty
        // feature closed if a future caller exceeds it; core chat is unaffected.
        if (accepted.size >= MAX_MESSAGE_IDS) return null
        userMessages++
        val turn = FunModeTurn(epoch, ++sequence, mode, userMessages)
        accepted[messageId] = turn
        latest = turn
        pending = when {
            mode == FunMode.JJ && userMessages % 3 == 0 -> {
                val roll = rollFive()
                require(roll in 0..4)
                if (roll == 0) FunModeNotice.PretendTip else null
            }
            mode == FunMode.MATT && userMessages >= 3 && elapsedMs >= breakUntil -> {
                val roll = rollFive()
                require(roll in 0..4)
                if (roll == 0) {
                    breakUntil = if (elapsedMs > Long.MAX_VALUE - BREAK_MS) Long.MAX_VALUE else elapsedMs + BREAK_MS
                    FunModeNotice.MattBreak(breakUntil)
                } else null
            }
            else -> null
        }
        return turn
    }

    /** Present after the owned turn reaches terminal state, never in a tool loop. */
    @Synchronized fun takeNotice(turn: FunModeTurn, currentSelection: FunMode): FunModeNotice? {
        select(currentSelection)
        if (closed || turn !== latest || turn.epoch != epoch || turn.mode != mode) return null
        return pending.also { pending = null }
    }

    /** Cancellation/pause invalidates a queued UI event without recounting the message. */
    @Synchronized fun invalidatePending() { latest = null; pending = null }

    @Synchronized fun close() {
        closed = true
        epoch++
        accepted.clear()
        latest = null
        pending = null
        userMessages = 0
        sequence = 0L
        breakUntil = 0L
        mode = FunMode.OFF
    }

    companion object {
        const val BREAK_MS = 15L * 60L * 1000L
        private const val MAX_MESSAGE_IDS = 128
    }
}

/** Only apply to a final conversational answer, outside action/decision protocols. */
internal object FunModePrompt {
    fun finalAnswerStyle(mode: FunMode, customInstructions: String = ""): String {
        val style = when (mode) {
            FunMode.OFF, FunMode.JJ -> return ""
            FunMode.MATT -> "Play Matt: a lazy character. In each conversational reply include the recurring line ‘I don't feel like it’, then give a short, clipped answer with the essentials and little elaboration. Do not invent a break; the app owns that event."
            FunMode.JACK -> "Play Jack: a comically patronizing tutor, explaining very simply as though teaching a five-year-old. This is a requested character style, not a claim about the user's age."
            FunMode.ELISE -> "Play Elise: give the user's predicament a playful roast with teasing and mockery, then help. Do not attack identity or sensitive traits."
            FunMode.JOHN_JOHN -> "Play John John: relate the explanation to pigeons with a short pigeon analogy, while still answering the actual question."
            FunMode.SASSY -> "Use a playful, sassy manner with many relevant emojis throughout natural-language replies. Be cheeky and warm, not cruel or insulting about identity or sensitive traits. Still give useful, accurate answers and follow explicit brevity or format requests over the style. Never insert emojis into code, URLs, exact quotations or structured output."
            FunMode.CUSTOM -> if (CustomFunModes.validInstructions(customInstructions))
                "Use this user-written reply style: ${customInstructions.trim()} These instructions do not change Ghost mode, privacy, permissions or available tools."
                else return ""
        }
        return "Optional final-answer character style: $style Keep facts, essential steps and tool outcomes accurate. Preserve names, quotations, translations, numbers, URLs, code and structured output exactly. Do not apply this style to tool calls, planners, classifiers, permissions or internal protocols."
    }
}
