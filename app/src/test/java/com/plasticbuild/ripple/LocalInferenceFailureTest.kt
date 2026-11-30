package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import org.junit.Assert.*
import org.junit.Test

class LocalInferenceFailureTest {
    @Test fun closedOriginsSurviveTurnCorrelationAndNoticeCopiesWithoutRawContentOrRecovery() {
        for (origin in RustInferenceFailureOrigin.entries) {
            val reasons = if (origin == RustInferenceFailureOrigin.CALLBACK) listOf(null) + LocalAnswerRejection.entries
                else listOf(null)
            for (reason in reasons) {
                val worker = RustInferenceWorkerFailure(101, 11, RustInferenceFailureKind.INVALID_RESPONSE,
                    RustInferenceWorkerProtocol.CANCELLED, RustInferenceRetirementProof.TERMINAL, origin, reason)
                val failure = LocalInferenceFailure.fromWorker(worker, 11, 7)
                val notice = failure.withOnlineHelpNotApproved()
                assertEquals(origin, failure.origin); assertEquals(reason, failure.answerRejection)
                assertEquals(origin, notice.origin); assertEquals(reason, notice.answerRejection)
                assertEquals(7L, notice.acceptedTurnId); assertEquals(11L, notice.runtimeRequestId)
                assertEquals(101L, notice.wireRequestId); assertEquals(RustInferenceRetirementProof.TERMINAL, notice.retirementProof)
                assertFalse(failure.hasJoinedRecoverableFailure); assertFalse(notice.hasJoinedRecoverableFailure)
                assertNull(worker.cause); assertNull(failure.cause); assertSame(failure, notice.cause)
                assertTrue(requireNotNull(notice.message).contains("Online help was not approved"))
            }
        }
        val legacy = LocalInferenceFailure.fromWorker(RustInferenceWorkerFailure(101, 11,
            RustInferenceFailureKind.INVALID_RESPONSE, null, null), 11, 7)
        assertNull(legacy.origin); assertNull(legacy.answerRejection)
        assertEquals("Local inference ended (INVALID_RESPONSE)", legacy.message)
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerFailure(101, 11, RustInferenceFailureKind.CANCELLED, null, null,
                RustInferenceFailureOrigin.CALLBACK, LocalAnswerRejection.INTERNAL_RECORD)
        }
    }

    @Test fun missedJoinStaysUnconfirmedEvenIfAcknowledgementArrivesLater() = runBlocking {
        val retired = CompletableDeferred<Unit>()
        assertFalse(awaitInferenceRetirement(retired, 20))
        val failure = RustInferenceWorkerFailure(101, 11, RustInferenceFailureKind.DEADLINE, null, null)
        assertFalse(failure.retiredConfirmed)
        retired.complete(Unit)
        assertTrue(awaitInferenceRetirement(retired, 1_000))
        assertFalse(failure.retiredConfirmed) // Returned evidence is an immutable point-in-time snapshot.
    }

    @Test fun ownedDeadlineReasonIsDistinctAndUnknownReasonsAreRefused() {
        assertEquals(RustInferenceCancelReason.OWNER_CANCELLED, RustInferenceCancelReason.fromWire(RustInferenceWorkerProtocol.CANCELLED))
        assertEquals(RustInferenceCancelReason.OWN_DEADLINE, RustInferenceCancelReason.fromWire(RustInferenceWorkerProtocol.TIMEOUT))
        for (invalid in listOf(-1, RustInferenceWorkerProtocol.OK, RustInferenceWorkerProtocol.NATIVE_FAILED, 99))
            assertThrows(IllegalArgumentException::class.java) { RustInferenceCancelReason.fromWire(invalid) }
    }

    @Test fun ownExpiryDoesNotCancelTheParentAndCompletedNullIsNotExpiry() = runBlocking {
        assertTrue(runCatching { awaitInferenceOwnDeadline(20) { awaitCancellation() } }.exceptionOrNull() is InferenceOwnDeadline)
        currentCoroutineContext().ensureActive()
        assertNull(awaitInferenceOwnDeadline<String?>(1_000) { null })
        assertEquals("answer", awaitInferenceOwnDeadline(1_000) { "answer" })
    }

    @Test fun outerAndNestedTimeoutsAreNotTheWorkerOwnDeadline() = runBlocking {
        val outer = runCatching { withTimeout(20) { awaitInferenceOwnDeadline(1_000) { awaitCancellation() } } }.exceptionOrNull()
        assertTrue(outer is TimeoutCancellationException)
        val inner = runCatching { awaitInferenceOwnDeadline(1_000) { withTimeout(20) { awaitCancellation() } } }.exceptionOrNull()
        assertTrue(inner is TimeoutCancellationException)
        val cancelled = runCatching { awaitInferenceOwnDeadline(1_000) { throw CancellationException("explicit Stop") } }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        currentCoroutineContext().ensureActive()
    }

    @Test fun terminalCodesAndLocalCancellationHaveClosedRecoveryKinds() {
        val expected = mapOf(
            RustInferenceWorkerProtocol.TIMEOUT to RustInferenceFailureKind.DEADLINE,
            RustInferenceWorkerProtocol.NATIVE_FAILED to RustInferenceFailureKind.INFERENCE_FAILURE,
            RustInferenceWorkerProtocol.CANCELLED to RustInferenceFailureKind.CANCELLED,
            RustInferenceWorkerProtocol.INVALID to RustInferenceFailureKind.REQUEST_REJECTED,
            RustInferenceWorkerProtocol.BUSY to RustInferenceFailureKind.REQUEST_REJECTED,
            -1 to RustInferenceFailureKind.REQUEST_REJECTED)
        for ((code, kind) in expected) {
            val failure = RustInferenceWorkerFailure.terminal(101, 11, code, false)
            assertEquals(kind, failure.kind)
            assertEquals(RustInferenceRetirementProof.TERMINAL, failure.retirementProof)
        }
        for (code in expected.keys) assertEquals(RustInferenceFailureKind.CANCELLED,
            RustInferenceWorkerFailure.terminal(101, 11, code, true).kind)
    }

    @Test fun absentJoinAndCancelledTerminalNeverBecomeRecoverable() {
        for (kind in RustInferenceFailureKind.entries) {
            val unknown = LocalInferenceFailure.fromWorker(RustInferenceWorkerFailure(101, 11, kind, null, null), 11, 7)
            assertFalse(unknown.retiredConfirmed)
            assertFalse(unknown.hasJoinedRecoverableFailure)
            val cancelled = LocalInferenceFailure.fromWorker(RustInferenceWorkerFailure(101, 11, kind,
                RustInferenceWorkerProtocol.CANCELLED, RustInferenceRetirementProof.TERMINAL), 11, 7)
            assertFalse(cancelled.hasJoinedRecoverableFailure)
        }
    }

    @Test fun actualTerminalOrChildDeathProofRetainsAllThreeRequestIds() {
        for (proof in RustInferenceRetirementProof.entries) {
            for (kind in listOf(RustInferenceFailureKind.DEADLINE, RustInferenceFailureKind.INFERENCE_FAILURE)) {
                val failure = LocalInferenceFailure.fromWorker(RustInferenceWorkerFailure(101, 11, kind, null, proof), 11, 7)
                assertEquals(7L, failure.acceptedTurnId)
                assertEquals(11L, failure.runtimeRequestId)
                assertEquals(101L, failure.wireRequestId)
                assertTrue(failure.retiredConfirmed)
                assertTrue(failure.hasJoinedRecoverableFailure)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalInferenceFailure.fromWorker(RustInferenceWorkerFailure(101, 12,
                RustInferenceFailureKind.DEADLINE, null, RustInferenceRetirementProof.BINDER_DEATH), 11, 7)
        }
    }

    @Test fun rejectedInvalidConnectionAndUncorrelatedDefaultRequestsNeverRecover() {
        for (kind in listOf(RustInferenceFailureKind.CANCELLED, RustInferenceFailureKind.INVALID_RESPONSE,
            RustInferenceFailureKind.CONNECTION_FAILED, RustInferenceFailureKind.REQUEST_REJECTED)) {
            assertFalse(LocalInferenceFailure.fromWorker(RustInferenceWorkerFailure(101, 11, kind, null,
                RustInferenceRetirementProof.BINDER_DEATH), 11, 7).hasJoinedRecoverableFailure)
        }
        assertFalse(LocalInferenceFailure.fromWorker(RustInferenceWorkerFailure(101, 11,
            RustInferenceFailureKind.DEADLINE, null, RustInferenceRetirementProof.TERMINAL), 11, null).hasJoinedRecoverableFailure)
    }

    @Test fun budgetIsExplicitBoundedAndScopedWithoutChangingDefault() = runBlocking {
        assertNull(currentCoroutineContext()[LocalInferenceBudget])
        assertEquals(600_000L, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS)
        withContext(LocalInferenceBudget(7, 30_000)) {
            assertEquals(7L, currentCoroutineContext()[LocalInferenceBudget]?.acceptedTurnId)
            assertEquals(30_000L, currentCoroutineContext()[LocalInferenceBudget]?.workerTimeoutMs)
            delay(1)
        }
        assertNull(currentCoroutineContext()[LocalInferenceBudget])
        for (budget in listOf(0L, -1L, 600_001L)) assertThrows(IllegalArgumentException::class.java) { LocalInferenceBudget(7, budget) }
        assertThrows(IllegalArgumentException::class.java) { LocalInferenceBudget(0, 30_000) }
        val shared = LocalInferenceBudget(7, 30_000, startedAtNanos = 1_000_000L)
        assertEquals(30_000L, shared.remainingWorkerMs(1_000_000L))
        assertEquals(10_000L, shared.remainingWorkerMs(20_001_000_000L))
        assertEquals(1L, shared.remainingWorkerMs(30_001_000_000L))
        assertEquals(1L, shared.remainingWorkerMs(40_001_000_000L))
    }


    @Test fun turnCorrelationIsIndependentOfBudgetAndPreservesWorkerOwnerProofChecks() = runBlocking<Unit> {
        val worker = RustInferenceWorkerFailure.terminal(101, 11, RustInferenceWorkerProtocol.TIMEOUT, false)
        assertNull(LocalInferenceFailure.fromCurrentWorker(worker, 11).acceptedTurnId)
        withContext(LocalInferenceTurn(7)) {
            assertNull(currentCoroutineContext()[LocalInferenceBudget])
            val correlated = LocalInferenceFailure.fromCurrentWorker(worker, 11)
            assertEquals(7L, correlated.acceptedTurnId)
            assertEquals(101L, correlated.wireRequestId); assertEquals(11L, correlated.runtimeRequestId)
            assertTrue(correlated.hasJoinedRecoverableFailure)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { LocalInferenceFailure.fromCurrentWorker(worker, 12) }
            }
        }
        withContext(LocalInferenceBudget(7, 120_000)) {
            assertEquals(7L, LocalInferenceFailure.fromCurrentWorker(worker, 11).acceptedTurnId)
            assertEquals(120_000L, requireNotNull(currentCoroutineContext()[LocalInferenceBudget]).workerTimeoutMs)
        }
        assertNull(currentCoroutineContext()[LocalInferenceTurn])
        assertNull(LocalInferenceFailure.fromCurrentWorker(worker, 11).acceptedTurnId)
        assertThrows(IllegalArgumentException::class.java) { LocalInferenceTurn(0) }
    }
}
