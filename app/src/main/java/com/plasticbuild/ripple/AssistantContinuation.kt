package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Only actual terminal fields may produce OUTPUT_LIMIT. Text shape and token counts cannot. */
internal enum class AssistantCompletionReason {
    COMPLETED, OUTPUT_LIMIT, UNKNOWN;
    companion object {
        fun fromOpenAi(value: String?): AssistantCompletionReason = when (value) {
            "length" -> OUTPUT_LIMIT
            "stop" -> COMPLETED
            else -> UNKNOWN
        }
        fun fromWorker(value: String): AssistantCompletionReason = when (value) {
            "length" -> OUTPUT_LIMIT
            "stop", "eos", "stop_sequence" -> COMPLETED
            else -> UNKNOWN
        }
    }
}

/** Scoped to one primary segment, never a classifier, tool, or reasoning channel. */
internal class AssistantCompletionCapture : AbstractCoroutineContextElement(Key) {
    var reason = AssistantCompletionReason.UNKNOWN; private set
    private var received = false
    fun record(value: AssistantCompletionReason) {
        // Conflicting terminals are not permission to repeat a request.
        reason = if (received && value != reason) AssistantCompletionReason.UNKNOWN else value
        received = true
    }
    companion object Key : CoroutineContext.Key<AssistantCompletionCapture>
}

internal enum class AssistantContinuationPause(val message: String) {
    WORK_LIMIT("The reply reached its continuation limit. The partial reply is kept; ask to continue from its last line."),
    NO_PROGRESS("The assistant repeated its reply instead of continuing. The partial reply is kept; ask it to continue from its last line."),
    MEDIA_SCOPE("The reply reached its output limit. Continuing would resend attachments, so the partial reply is kept; review the attachments before asking to continue."),
    REQUEST_LIMIT("The reply could not continue within this request's context or resource limits. The partial reply is kept; ask to continue from its last line."),
    UNKNOWN_FINISH("The provider did not report how the continuation ended. The partial reply is kept; ask to continue if needed.")
}

/** One accepted turn owns this state. No private prompt or response is stored in it. */
internal class AssistantTurnCompletion : AbstractCoroutineContextElement(Key) {
    var pause: AssistantContinuationPause? = null; private set
    fun paused(value: AssistantContinuationPause) { pause = value }
    companion object Key : CoroutineContext.Key<AssistantTurnCompletion>
}

/** Captured primary route, reused only inside its original structured Job/consent/background scope. */
internal class AssistantContinuationRoute : AbstractCoroutineContextElement(Key) {
    var route: ResolvedLocalModel? = null
    var preparedHistory: List<LumoMessage>? = null
    var concrete: RustInferenceWorkerModel? = null
    var backend: RustInferenceWorkerBackend? = null
    var provider: LocalNpuProvider? = null
    var cache: RustInferenceWorkerCache? = null
    /** Only a failed, unanswered primary can cross to another admitted Fusion model. */
    fun resetFailedPrimaryForFallback() {
        concrete = null
        backend = null
        provider = null
        cache = null
    }
    companion object Key : CoroutineContext.Key<AssistantContinuationRoute>
}

/**
 * A segment is a transport/native request; the chain is still one accepted response.
 * It inherits Stop, privacy revocation, queue ownership and the original background permit.
 * No errors are retried. The original history is never shortened to make another segment fit.
 */
internal object AssistantContinuation {
    const val MAX_SEGMENTS = 8
    const val MAX_CHARACTERS = 256_000
    const val CONTINUE = "Continue the same answer exactly from its last character. Do not restart, summarize, repeat earlier text, or add a continuation preamble. Complete the remaining scope of the original request."

    fun history(original: List<LumoMessage>, accepted: String): List<LumoMessage> =
        if (accepted.isEmpty()) original else original + listOf(
            LumoMessage("assistant", accepted), LumoMessage("user", CONTINUE))

    /** Transport callbacks are incremental; UI callbacks remain cumulative at their existing boundary. */
    suspend fun run(canReplayMedia: Boolean, maxMillis: Long, emit: (String) -> Unit,
        maxSegments: Int = MAX_SEGMENTS, now: () -> Long = { System.nanoTime() / 1_000_000L },
        generate: suspend (accepted: String, delta: (String) -> Unit) -> String): String {
        require(maxMillis > 0 && maxSegments in 1..MAX_SEGMENTS)
        val outer = currentCoroutineContext()
        val outcome = outer[AssistantTurnCompletion]
        val route = AssistantContinuationRoute()
        val began = now()
        val all = StringBuilder()
        var previous = ""
        fun pause(reason: AssistantContinuationPause): String { outcome?.paused(reason); return all.toString() }
        val budget = outer[LocalInferenceBudget] ?: LocalInferenceBudget(
            outer[LocalInferenceTurn]?.acceptedTurnId ?: 1L,
            minOf(maxMillis, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS))
        return withContext(route + budget) {
            for (index in 0 until maxSegments) {
                currentCoroutineContext().ensureActive()
                checkAssistantRecoveryTransport()
                val remaining = minOf(maxMillis - (now() - began).coerceAtLeast(0), budget.remainingForOptionalMs())
                if (remaining <= 0) return@withContext pause(AssistantContinuationPause.WORK_LIMIT)
                val capture = AssistantCompletionCapture()
                val segment = StringBuilder()
                // A repeated previous segment must not enter the visible bubble before detection.
                val repeatPrefix = previous.take(4096)
                var checkingRepeat = index > 0 && repeatPrefix.isNotEmpty()
                var published = 0
                var localPause: AssistantContinuationPause? = null
                fun publish() {
                    if (segment.length > published) {
                        val delta = segment.substring(published)
                        emit(delta)
                        published = segment.length
                    }
                }
                try {
                    val result = withTimeout(remaining) { withContext(capture) {
                        val segmentOwner = currentCoroutineContext()
                        generate(all.toString()) { delta ->
                            currentCoroutineContextForCallback(segmentOwner)
                            if (all.length.toLong() + segment.length + delta.length > MAX_CHARACTERS) {
                                localPause = AssistantContinuationPause.WORK_LIMIT
                                throw ContinuationBoundReached()
                            }
                            segment.append(delta)
                            if (checkingRepeat) {
                                val count = minOf(segment.length, repeatPrefix.length)
                                if (!segment.substring(0, count).equals(repeatPrefix.substring(0, count))) checkingRepeat = false
                                else if (segment.length >= repeatPrefix.length) {
                                    localPause = AssistantContinuationPause.NO_PROGRESS
                                    throw ContinuationRepeated()
                                }
                            }
                            if (!checkingRepeat) publish()
                        }
                    } }
                    currentCoroutineContext().ensureActive()
                    if (segment.isEmpty()) {
                        if (all.length.toLong() + result.length > MAX_CHARACTERS) throw ContinuationBoundReached()
                        segment.append(result)
                    } else if (segment.toString() != result) throw IOException("The continuation stream did not match its result.")
                    if (index > 0 && (result.isBlank() || result == previous || checkingRepeat))
                        throw ContinuationRepeated()
                    publish()
                    all.append(result)
                    previous = result
                    when (capture.reason) {
                        AssistantCompletionReason.COMPLETED -> return@withContext all.toString()
                        AssistantCompletionReason.UNKNOWN -> return@withContext if (index == 0) all.toString()
                            else pause(AssistantContinuationPause.UNKNOWN_FINISH)
                        AssistantCompletionReason.OUTPUT_LIMIT -> {
                            // A truncated tool record is not a request to generate another tool proposal.
                            if (GuardedLocalAnswerStream.PROTOCOL.containsMatchIn(result))
                                return@withContext pause(AssistantContinuationPause.REQUEST_LIMIT)
                            if (result.isBlank()) return@withContext pause(AssistantContinuationPause.NO_PROGRESS)
                            if (!canReplayMedia) return@withContext pause(AssistantContinuationPause.MEDIA_SCOPE)
                        }
                    }
                } catch (failure: Exception) {
                    // Cancellation from Stop, Ghost/New/replacement, or the outer background deadline wins.
                    currentCoroutineContext().ensureActive()
                    if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                    if (all.isEmpty() && published == 0) throw failure
                    // Keep only already-published, guarded partial text. A rejected/withheld piece is excluded.
                    if (published > 0) all.append(segment.substring(0, published))
                    return@withContext pause(localPause ?: when (failure) {
                        is ContinuationRepeated -> AssistantContinuationPause.NO_PROGRESS
                        is ContinuationBoundReached, is TimeoutCancellationException -> AssistantContinuationPause.WORK_LIMIT
                        else -> AssistantContinuationPause.REQUEST_LIMIT
                    })
                }
                // Yielding is not a new request: the parent Job/lease still owns the next dispatch.
                kotlinx.coroutines.yield()
            }
            pause(AssistantContinuationPause.WORK_LIMIT)
        }
    }

    private fun currentCoroutineContextForCallback(owner: CoroutineContext) {
        owner.ensureActive()
        owner[AssistantRecoveryTransportCheck]?.check()
    }
    private class ContinuationBoundReached : IOException("Continuation work limit")
    private class ContinuationRepeated : IOException("Continuation made no progress")
}
