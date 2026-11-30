package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object LocalAnswerStreaming {
    const val KEY = "local_answer_streaming"
    /**
     * Build 60: on by default. The key is written only by the explicit switch, so a stored false is a user's
     * earlier Off choice and is respected; reading never writes. A malformed stored value stays off.
     */
    fun enabled(context: Context): Boolean = try {
        context.getSharedPreferences("circle_custom", 0).getBoolean(KEY, true)
    } catch (_: ClassCastException) { false }
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
    }

    /** Receives genuine answer deltas only; classifiers and the thinking channel never enter this path. */
    suspend fun generate(systemPrompt: String, update: (String) -> Unit,
        replyPolicy: LocalReplyPolicy? = null,
        generate: suspend ((String) -> Unit) -> String): String {
        val stream = GuardedLocalAnswerStream(systemPrompt, update, replyPolicy)
        val preview = currentCoroutineContext()[LocalRecoveryPreview]
        preview?.offer("")
        try {
            val answer = generate(stream::offer)
            currentCoroutineContext().ensureActive()
            return withContext(Dispatchers.Main.immediate) { stream.finish(answer) }
        } catch (failure: Throwable) {
            // A failed/revoked request must not leave an unverified partial answer
            // visible or available to the conversation's ordinary save mechanism.
            withContext(NonCancellable + Dispatchers.Main.immediate) { update("") }
            // Build 60: a joined deadline/inference failure may still be answered by one online
            // recovery helper. Its completed, already-guarded sentences become only a candidate for
            // a separate display-only preview, which the recovery path shows while that helper runs.
            if (recoverable(failure)) preview?.offer(stream.completedSentences())
            throw failure
        }
    }

    internal fun recoverable(failure: Throwable): Boolean =
        failure is LocalInferenceFailure && failure.hasJoinedRecoverableFailure
}

/**
 * Build 60: display-only text from a failed local answer, shown only while one online recovery helper runs.
 * It is never an update to the reply stream, so it cannot enter history, periodic saves, Stop, handoff,
 * chat transfer or the final reply. The owner installs one per turn; [display] receives "" to clear.
 */
internal class LocalRecoveryPreview(private val display: (String) -> Unit) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    private val candidate = java.util.concurrent.atomic.AtomicReference("")
    /** Records (does not show) completed, guard-verified sentences from the latest failed local stream. */
    fun offer(text: String) { candidate.set(text) }
    /** Shows the candidate; called only once a recovery helper has really been admitted. */
    fun publish() { candidate.get().takeIf { it.isNotBlank() }?.let(display) }
    /** Hides and forgets it: helper answer published, helper failed, cancelled, revoked or declined. */
    fun clear() { candidate.set(""); display("") }
    companion object Key : kotlin.coroutines.CoroutineContext.Key<LocalRecoveryPreview>
}

/**
 * Keep possible protected eight-word spans, unfinished words, partial internal
 * markers and structured records private. Ordinary completed words can publish
 * immediately. This is generation-driven, with no timer/typewriter.
 */
internal class GuardedLocalAnswerStream(systemPrompt: String,
    private val update: (String) -> Unit, private val replyPolicy: LocalReplyPolicy? = null,
    compileInstructions: (String) -> AssistantOutputGuard.CompiledInstructionIndex = AssistantOutputGuard::compile) {
    private val answer = StringBuilder()
    private val instructions = compileInstructions(systemPrompt)
    private val echoGuard = AssistantOutputGuard.StreamingEchoGuard(instructions)
    private val latencyToken = QaLocalAnswerLatency.token()
    private var shown = 0
    private var terminal = false
    /** The last text actually published; every character already passed the echo/marker/structure guards. */
    private var published = ""

    /** Published text cut back to its last completed sentence; an unfinished sentence is never kept. */
    fun completedSentences(): String = Companion.completedSentences(published)

    fun offer(delta: String) {
        check(!terminal)
        if (delta.isEmpty()) return
        if (answer.length.toLong() + delta.length > RustInferenceWorkerProtocol.MAX_RESPONSE_BYTES)
            throw LocalAnswerRejected(LocalAnswerRejection.RESPONSE_LIMIT)
        answer.append(delta)
        val value = answer.toString()
        checked(value)
        val safeWords = echoGuard.safeEnd(value)
        val structure = value.indexOfAny(charArrayOf('{', '[', '<', '`')).let { if (it < 0) value.length else it }
        val protocol = PROTOCOL.find(value)?.range?.first ?: value.length
        val end = minOf(safeWords, structure, protocol, partialMarkerEnd(value))
        if (end > shown) {
            shown = end
            val visible = value.substring(0, end)
            val checkedVisible = replyPolicy?.apply(visible) ?: visible
            if (latencyToken != 0L && checkedVisible.isNotBlank())
                QaLocalAnswerLatency.mark(latencyToken, QaLocalAnswerLatency.Stage.GUARDED_FIRST_UPDATE)
            published = checkedVisible
            update(checkedVisible)
        }
    }

    fun finish(result: String): String {
        check(!terminal)
        terminal = true
        if (result != answer.toString()) throw LocalAnswerRejected(LocalAnswerRejection.STREAM_MISMATCH)
        checked(result)
        // A visible ANSWER phase can still produce an app tool proposal. Return
        // its fully checked text to the existing router, never to the transcript.
        val visible = if (PROTOCOL.containsMatchIn(result)) result else replyPolicy?.apply(result) ?: result
        if (PROTOCOL.containsMatchIn(result)) update("") else {
            if (latencyToken != 0L && visible.isNotBlank())
                QaLocalAnswerLatency.mark(latencyToken, QaLocalAnswerLatency.Stage.GUARDED_FIRST_UPDATE)
            update(visible)
        }
        answer.setLength(0)
        return visible
    }

    private fun checked(value: String) {
        AssistantOutputGuard.checked(value, instructions)
        if (CONTROL.containsMatchIn(value))
            throw LocalAnswerRejected(LocalAnswerRejection.INTERNAL_RECORD)
    }

    private fun partialMarkerEnd(value: String): Int {
        var end = value.length
        for (marker in MARKERS) {
            for (length in 1..minOf(marker.length, value.length)) {
                if (marker.startsWith(value.substring(value.length - length), ignoreCase = true))
                    end = minOf(end, value.length - length)
            }
        }
        return end
    }

    internal companion object {
        private val SENTENCE_END = Regex("[.!?。！？](?=[\\s\"'”’)\\]]*(?:\\s|$))|\\n")
        internal fun completedSentences(text: String): String {
            val end = SENTENCE_END.findAll(text).lastOrNull()?.range?.last ?: return ""
            return text.substring(0, end + 1).trimEnd()
        }
        private val MARKERS = listOf(AssistantHelpProtocol.MARKER, "local_attachment_summary",
            LocalAssistantCapabilities.REMINDER_MARKER, "ripple_")
        val PROTOCOL = Regex("ripple_[a-z]", RegexOption.IGNORE_CASE)
        val CONTROL = Regex("local_attachment_summary|</?(?:think|analysis|reasoning)(?:[\\s>])|\\[(?:analysis|reasoning)\\]", RegexOption.IGNORE_CASE)
    }
}
