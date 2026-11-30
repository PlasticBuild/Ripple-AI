package com.plasticbuild.ripple

import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A primary caller may opt into a shared worker deadline, without changing the 600s default.
 * Time spent preparing/queuing consumes the remaining budget but is not interrupted here.
 * Reusing this context does not restart its clock. Scope it only around the intended local
 * invocation; helper policy/consent and the whole-turn deadline remain caller-owned. */
internal class LocalInferenceBudget(val acceptedTurnId: Long, val workerTimeoutMs: Long,
    private val startedAtNanos: Long = System.nanoTime()) :
    AbstractCoroutineContextElement(Key) {
    init {
        require(acceptedTurnId > 0)
        require(workerTimeoutMs in 1..RustInferenceWorkerProtocol.MAX_TIMEOUT_MS)
    }
    // A spent budget gives the worker its minimum admitted 1ms; only its actual
    // retirement response/death can produce proof. Preparation alone cannot fabricate it.
    fun remainingWorkerMs(nowNanos: Long = System.nanoTime()): Long =
        (workerTimeoutMs - ((nowNanos - startedAtNanos).coerceAtLeast(0L) / 1_000_000L)).coerceAtLeast(1L)
    /** Honest optional-work admission; unlike the existing worker API this never grants a spent1ms. */
    fun remainingForOptionalMs(nowNanos: Long = System.nanoTime()): Long =
        workerTimeoutMs - ((nowNanos - startedAtNanos).coerceAtLeast(0L) / 1_000_000L)
    companion object Key : CoroutineContext.Key<LocalInferenceBudget>
}

/** Correlation only; it neither shortens the worker deadline nor grants online permission. */
internal class LocalInferenceTurn(val acceptedTurnId: Long) : AbstractCoroutineContextElement(Key) {
    init { require(acceptedTurnId > 0) }
    companion object Key : CoroutineContext.Key<LocalInferenceTurn>
}

internal enum class RustInferenceFailureKind {
    DEADLINE, INFERENCE_FAILURE, CANCELLED, INVALID_RESPONSE, CONNECTION_FAILED, REQUEST_REJECTED
}
/** Local client metadata only; existing wire codes and native enum ordinals are unchanged. */
internal enum class RustInferenceFailureOrigin { PROTOCOL, CALLBACK }
internal enum class RustInferenceRetirementProof { TERMINAL, BINDER_DEATH }

/** App-private Binder extension; wire/native ABI2 and existing terminal codes stay unchanged. */
internal enum class RustInferenceCancelReason(val wireCode: Int) {
    OWNER_CANCELLED(RustInferenceWorkerProtocol.CANCELLED), OWN_DEADLINE(RustInferenceWorkerProtocol.TIMEOUT);
    companion object {
        fun fromWire(code: Int): RustInferenceCancelReason = entries.firstOrNull { it.wireCode == code }
            ?: throw IllegalArgumentException("Invalid inference cancellation reason")
    }
}

/** Closed error data only: no prompt, model path, native diagnostic or streamed content.
 * Proof is captured by the authenticated client Handler, never from an exception message. */
internal class RustInferenceWorkerFailure(
    val wireRequestId: Long,
    val ownerToken: Long,
    val kind: RustInferenceFailureKind,
    val terminalCode: Int?,
    val retirementProof: RustInferenceRetirementProof?,
    val origin: RustInferenceFailureOrigin? = null,
    val answerRejection: LocalAnswerRejection? = null,
) : IllegalStateException(if (retirementProof == RustInferenceRetirementProof.BINDER_DEATH && terminalCode == null)
    "Inference process ended" else "Inference request ended (${terminalCode ?: when (kind) {
        RustInferenceFailureKind.DEADLINE -> RustInferenceWorkerProtocol.TIMEOUT
        RustInferenceFailureKind.CANCELLED -> RustInferenceWorkerProtocol.CANCELLED
        else -> RustInferenceWorkerProtocol.NATIVE_FAILED
    }})") {
    init {
        require(wireRequestId > 0 && ownerToken >= 0)
        require(answerRejection == null || kind == RustInferenceFailureKind.INVALID_RESPONSE && origin == RustInferenceFailureOrigin.CALLBACK)
    }
    val retiredConfirmed: Boolean get() = retirementProof != null

    companion object {
        fun terminal(wireRequestId: Long, ownerToken: Long, code: Int, locallyCancelled: Boolean): RustInferenceWorkerFailure {
            val kind = when {
                locallyCancelled || code == RustInferenceWorkerProtocol.CANCELLED -> RustInferenceFailureKind.CANCELLED
                code == RustInferenceWorkerProtocol.TIMEOUT -> RustInferenceFailureKind.DEADLINE
                code == RustInferenceWorkerProtocol.NATIVE_FAILED -> RustInferenceFailureKind.INFERENCE_FAILURE
                else -> RustInferenceFailureKind.REQUEST_REJECTED
            }
            return RustInferenceWorkerFailure(wireRequestId, ownerToken, kind, code, RustInferenceRetirementProof.TERMINAL)
        }
    }
}

/** Distinguishes this await's expiry from a nested/outer timeout or caller cancellation. */
internal class InferenceOwnDeadline : Exception("Inference worker deadline elapsed")
private class InferenceWaitValue<T>(val value: T)
internal suspend fun <T> awaitInferenceOwnDeadline(timeoutMs: Long, block: suspend () -> T): T {
    require(timeoutMs > 0)
    val completed = withTimeoutOrNull(timeoutMs) { InferenceWaitValue(block()) }
    currentCoroutineContext().ensureActive()
    val result = completed ?: throw InferenceOwnDeadline()
    return result.value
}

/** Waiting is cleanup, not proof. The client records proof only at TERMINAL/death receipt. */
internal suspend fun awaitInferenceRetirement(retired: CompletableDeferred<Unit>, timeoutMs: Long = 2_000L): Boolean =
    withContext(NonCancellable) {
        require(timeoutMs in 1..2_000L)
        try { withTimeoutOrNull(timeoutMs) { retired.await(); true } ?: false }
        catch (_: Exception) { false }
    }

/** Correlates three namespaces: accepted chat turn, runtime owner, and child wire request.
 * A matching joined failure is evidence only; it never grants permission to send online. */
internal class LocalInferenceFailure private constructor(
    val acceptedTurnId: Long?,
    val runtimeRequestId: Long,
    val wireRequestId: Long,
    val kind: RustInferenceFailureKind,
    val terminalCode: Int?,
    val retirementProof: RustInferenceRetirementProof?,
    val origin: RustInferenceFailureOrigin? = null,
    val answerRejection: LocalAnswerRejection? = null,
    val onlineHelpNotApproved: Boolean = false,
    cause: LocalInferenceFailure? = null,
) : IOException("Local inference ended (${kind.name})" +
    failureNotice(kind, origin, answerRejection) +
    if (onlineHelpNotApproved) ". Online help was not approved. Nothing was sent." else "", cause) {
    val retiredConfirmed: Boolean get() = retirementProof != null
    val hasJoinedRecoverableFailure: Boolean get() = acceptedTurnId != null && retiredConfirmed &&
        terminalCode != RustInferenceWorkerProtocol.CANCELLED &&
        kind in setOf(RustInferenceFailureKind.DEADLINE, RustInferenceFailureKind.INFERENCE_FAILURE)

    /** Add a fixed UI notice without losing the authenticated local failure or its proof. */
    fun withOnlineHelpNotApproved(): LocalInferenceFailure = LocalInferenceFailure(
        acceptedTurnId, runtimeRequestId, wireRequestId, kind, terminalCode, retirementProof,
        origin, answerRejection, true, this)

    companion object {
        suspend fun fromCurrentWorker(failure: RustInferenceWorkerFailure, runtimeRequestId: Long): LocalInferenceFailure {
            val context = currentCoroutineContext()
            context.ensureActive()
            return fromWorker(failure, runtimeRequestId, context[LocalInferenceTurn]?.acceptedTurnId
                ?: context[LocalInferenceBudget]?.acceptedTurnId)
        }

        fun fromWorker(failure: RustInferenceWorkerFailure, runtimeRequestId: Long, acceptedTurnId: Long?): LocalInferenceFailure {
            require(runtimeRequestId > 0 && failure.ownerToken == runtimeRequestId)
            require(acceptedTurnId == null || acceptedTurnId > 0)
            return LocalInferenceFailure(acceptedTurnId, runtimeRequestId, failure.wireRequestId,
                failure.kind, failure.terminalCode, failure.retirementProof, failure.origin, failure.answerRejection)
        }

        private fun failureNotice(kind: RustInferenceFailureKind, origin: RustInferenceFailureOrigin?,
            rejection: LocalAnswerRejection?): String {
            if (kind != RustInferenceFailureKind.INVALID_RESPONSE) return ""
            return when (origin) {
                RustInferenceFailureOrigin.PROTOCOL -> ". The local response data failed validation. Try again."
                RustInferenceFailureOrigin.CALLBACK -> when (rejection) {
                    LocalAnswerRejection.PROTECTED_INSTRUCTIONS -> ". Answer validation blocked repeated internal instructions. Try again or choose another model."
                    LocalAnswerRejection.INTERNAL_RECORD -> ". Answer validation blocked an internal record. Try again or choose another model."
                    LocalAnswerRejection.RESPONSE_LIMIT -> ". Answer validation blocked a response over its display limit. Try again or choose another model."
                    LocalAnswerRejection.STREAM_MISMATCH -> ". Answer validation found an incomplete response stream. Try again."
                    null -> ". Local reply handling rejected the response. Try again or choose another model."
                }
                null -> ""
            }
        }
    }
}
