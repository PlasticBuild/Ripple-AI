package com.plasticbuild.ripple

import java.io.IOException

/** An explicit Continue resubmits the latest user turn with its earlier context.
 * The old agent's answer to that turn is not passed off as the new agent's answer.
 * Preparing this copy never sends; the adopted UI owner must explicitly retry it.
 */
internal object ScreenChatContinuation {
    /** Accepted queued parts are the new latest question, not another retry of the preceding one. */
    fun withQueued(history: List<LumoMessage>, parts: List<QueuedChatMessage>): List<LumoMessage> {
        if (parts.isEmpty()) return prepare(history)
        val text = ChatQueue.joined(parts) ?: throw IOException("The queued messages cannot be transferred unchanged. Review them before changing agents.")
        return prepare(history + LumoMessage("user", text, displayText = text, id = parts.last().id,
            queuedParts = parts.toList(), request = ChatRequestState(id = parts.last().id, phase = RequestPhase.INTERRUPTED), createdAt = parts.last().createdAt))
    }
    fun prepare(history: List<LumoMessage>): List<LumoMessage> {
        if (history.isEmpty() || history.size > 80 || history.any { it.role !in setOf("user", "assistant") })
            throw IOException("This screen chat cannot be continued. Start a new chat with the selection.")
        val last = history.indexOfLast { it.role == "user" }
        if (last < 0 || history[last].taskPlanTaskId != null)
            throw IOException("Finish the current task before changing agents.")
        val previous = history[last]
        val stableRequestId = previous.request?.id ?: java.util.UUID.nameUUIDFromBytes(
            ("screen-continue:" + previous.id).toByteArray(Charsets.UTF_8)).toString()
        val request = previous.copy(request = ChatRequestState(id = stableRequestId, phase = RequestPhase.INTERRUPTED))
        return history.take(last) + request
    }
}
