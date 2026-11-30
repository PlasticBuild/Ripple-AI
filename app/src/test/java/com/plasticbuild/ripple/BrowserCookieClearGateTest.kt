package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class BrowserCookieClearGateTest {
    @Test fun clearBlocksEveryAliasUntilItsOwnCallbackCompletes() {
        val gate = BrowserCookieClearGate()
        val attempt = requireNotNull(gate.begin(listOf("chat_a", "chat_b")))
        assertTrue(gate.blocked("chat_a")); assertTrue(gate.blocked("chat_b"))
        assertFalse(gate.blocked("ghost")); assertFalse(gate.blocked("default"))
        assertTrue(gate.completed(attempt, "chat_a")); assertFalse(gate.blocked("chat_a"))
        assertTrue(gate.blocked("chat_b")); assertTrue(gate.completed(attempt, "chat_b"))
        assertTrue(gate.finish(attempt))
    }
    @Test fun timeoutRetainsUnresolvedBarrierAndLateCallbackCannotReleaseIt() {
        val gate = BrowserCookieClearGate(); val first = requireNotNull(gate.begin(listOf("chat")))
        gate.timedOut(first)
        assertTrue(gate.blocked("chat")); assertFalse(gate.completed(first, "chat"))
        val retry = requireNotNull(gate.begin(listOf("chat")))
        assertFalse(gate.completed(first, "chat")); assertTrue(gate.blocked("chat"))
        assertTrue(gate.completed(retry, "chat")); assertTrue(gate.finish(retry)); assertFalse(gate.blocked("chat"))
    }
    @Test fun failedProfileStaysBlockedWhileSuccessfulProfilesBecomeUsable() {
        val gate = BrowserCookieClearGate(); val attempt = requireNotNull(gate.begin(listOf("a", "b")))
        gate.failed(attempt, "a"); gate.completed(attempt, "b")
        assertFalse(gate.finish(attempt)); assertTrue(gate.blocked("a")); assertFalse(gate.blocked("b"))
    }
    @Test fun persistedNamesRestoreTheBarrierInANewProcessUntilAnExplicitRetryCompletes() {
        val first = BrowserCookieClearGate(); first.begin(listOf("a"))
        val restarted = BrowserCookieClearGate(); restarted.restore(listOf("a"))
        assertTrue(restarted.blocked("a")); assertFalse(restarted.blocked("b"))
        val retry = requireNotNull(restarted.begin(listOf("a")))
        assertTrue(restarted.owns(retry, "a")); restarted.completed(retry, "a")
        assertFalse(restarted.owns(retry, "a")); assertTrue(restarted.finish(retry))
    }
    @Test fun absentProfilesCanBeReconciledWithoutRemovingAnActiveClearBarrier() {
        val gate = BrowserCookieClearGate(); gate.restore(listOf("deleted", "retained"))
        gate.reconcileExisting(setOf("retained"))
        assertFalse(gate.blocked("deleted")); assertTrue(gate.blocked("retained"))
        val attempt = requireNotNull(gate.begin(listOf("retained")))
        gate.reconcileExisting(emptySet()); assertTrue(gate.blocked("retained"))
        gate.completed(attempt, "retained"); assertTrue(gate.finish(attempt))
    }
    @Test fun overlappingClearCannotReplaceThePendingGeneration() {
        val gate = BrowserCookieClearGate(); val attempt = requireNotNull(gate.begin(listOf("a")))
        assertNull(gate.begin(listOf("b"))); assertFalse(gate.blocked("b"))
        assertFalse(gate.completed(attempt, "unknown")); assertTrue(gate.blocked("a"))
        assertTrue(gate.completed(attempt, "a")); assertFalse(gate.completed(attempt, "a"))
        assertTrue(gate.finish(attempt)); assertFalse(gate.finish(attempt))
    }
}
