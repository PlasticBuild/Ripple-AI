package com.plasticbuild.ripple

/** Invocation-scoped voice work. No timers, microphone, model or network ownership lives here. */
internal class AssistantVoiceSession(autoListen: Boolean) {
    private var launchPending = autoListen
    private var pendingSpeech: String? = null
    private var beforeReply: Set<String>? = null

    fun claimLaunch(ready: Boolean, foreground: Boolean): Boolean {
        if (!launchPending || !ready || !foreground) return false
        launchPending = false
        return true
    }

    /** An explicit control takes precedence over a delayed initial microphone start. */
    fun cancelLaunch() { launchPending = false }
    fun discardPendingSpeech() { launchPending = false; pendingSpeech = null }

    fun recognized(text: String): Boolean {
        val value = text.trim().take(4000)
        if (value.isBlank() || pendingSpeech != null) return false
        pendingSpeech = value
        return true
    }

    val waitingForReply get() = beforeReply != null
    val hasPendingSpeech get() = pendingSpeech != null

    fun takeSpeech(ready: Boolean, foreground: Boolean, captureReady: Boolean = true): String? {
        if (!ready || !foreground || beforeReply != null) return null
        val spoken = pendingSpeech ?: return null
        if (!captureReady && AssistantScreenRequest.requested(spoken)) return null
        pendingSpeech = null
        return spoken
    }

    fun awaitingReply(existingIds: Set<String>) { beforeReply = existingIds }
    fun forgetReply() { beforeReply = null }

    fun completedReply(busy: Boolean, error: String?, completedId: String?, messages: List<LumoMessage>): String? {
        val before = beforeReply ?: return null
        if (busy) return null
        beforeReply = null
        if (error != null || completedId == null) return null
        return messages.lastOrNull { it.role == "assistant" && it.id == completedId && it.id !in before }
            ?.displayText?.takeIf { it.isNotBlank() }
    }

    /** Pause cancels pending automatic work; resume never replays speech or restarts listening. */
    fun cancel() { launchPending = false; pendingSpeech = null; beforeReply = null }
}

/** Prepared text-search route. Local only requires Send before opening online. Never carries a screenshot. */
data class AssistantSearchNavigation(val id: String, val engine: String, val url: String)
