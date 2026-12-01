package com.plasticbuild.ripple

import java.io.IOException

/** An optional review is bound to an exact transcript. It never edits the source conversation. */
class AgentTransferReview internal constructor(
    private val expected: List<LumoMessage>,
    private val question: String,
    private val summary: String,
    private val included: Set<String>,
) {
    internal fun apply(history: List<LumoMessage>): List<LumoMessage> {
        if (!sameTranscript(expected, history)) throw IOException("The conversation changed while you reviewed it. Open the preview again; your original messages are kept.")
        val latest = history.indexOfLast { it.role == "user" }
        if (latest < 0 || question.isBlank() || question.length > 16000 || summary.length > 8000)
            throw IOException("Add a question within the preview limits before continuing.")
        val edited = question != (history[latest].displayText ?: history[latest].text) || summary.isNotBlank()
        // The destination composer has one shared limit, including the inserted context label.
        val reviewedText = if (edited) {
            (question.trim() + if (summary.isBlank()) "" else "\n\nContext summary supplied for this handoff:\n${summary.trim()}")
                .also { if (it.length > 16000) throw IOException("Keep the edited question and context summary together within 16,000 characters.") }
        } else null
        val result = (if (edited) history.take(latest + 1) else history).map { message ->
            val attachments = message.attachments.filterIndexed { index, _ -> key(message.id, index) in included }
            if (edited && message.id == history[latest].id) {
                val text = requireNotNull(reviewedText)
                message.copy(text = text, displayText = text, attachments = attachments,
                    queuedParts = emptyList(), request = message.request?.interrupted())
            } else message.copy(attachments = attachments)
        }
        return result
    }

    companion object {
        /** Parking may mark the same request interrupted; no content, attachment or queue change is ignored. */
        internal fun sameTranscript(before: List<LumoMessage>, after: List<LumoMessage>): Boolean =
            before.size == after.size && before.zip(after).all { (old, current) ->
                old == current || old.request?.phase == RequestPhase.RUNNING && current.request == old.request.interrupted() &&
                    old == current.copy(request = old.request)
            }
        internal fun key(messageId: String, index: Int) = "$messageId:$index"
        internal fun attachments(history: List<LumoMessage>) = history.flatMap { message ->
            message.attachments.mapIndexed { index, attachment -> key(message.id, index) to attachment.name }
        }
    }
}
