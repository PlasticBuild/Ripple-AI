package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** Model-free lifecycle interleavings: hosts can reattach without starting another draft. */
class LauncherDraftRequestsTest {
    @Test fun recreatedHostReattachesToOnePreparationAndCompletedTokenCannotReplay() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val requests = LauncherDraftRequests(scope)
            val gate = CompletableDeferred<String>()
            var preparations = 0
            val launches = mutableListOf<Pair<String, String>>()
            val failures = mutableListOf<Exception>()
            val failed: (Exception) -> Unit = { failures += it }
            requests.begin("saved-token", "camera", { preparations++; gate.await() },
                { action, target -> launches += action to target }, failed)
            assertTrue(requests.inProgress("saved-token"))
            // Recreated MainActivity restores this exact token while the old save is pending.
            requests.begin("saved-token", "camera", { error("Must reuse the pending draft") },
                { _, _ -> error("Must retain the original completion") }, failed)
            gate.complete("ripple://default/fresh-draft")
            assertEquals(1, preparations)
            assertEquals(listOf("camera" to "ripple://default/fresh-draft"), launches)
            assertFalse(requests.inProgress("saved-token"))
            // A state bundle saved before completion may arrive after completion.
            requests.begin("saved-token", "camera", { error("Must not replay a completed token") },
                { _, _ -> error("Must not open a second camera") }, failed)
            assertEquals(1, launches.size)
            assertTrue(failures.isEmpty())
        } finally { scope.cancel() }
    }

    @Test fun replacementIntentRejectsLateOldPreparationAndOldHostCannotCancelReplacement() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val requests = LauncherDraftRequests(scope)
            val oldGate = CompletableDeferred<String>()
            val newGate = CompletableDeferred<String>()
            val launches = mutableListOf<Pair<String, String>>()
            val failures = mutableListOf<Exception>()
            val failed: (Exception) -> Unit = { failures += it }
            requests.begin("old", "camera", { withContext(NonCancellable) { oldGate.await() } },
                { action, target -> launches += action to target }, failed)
            requests.begin("new", "chat", { newGate.await() },
                { action, target -> launches += action to target }, failed)
            assertFalse("Old Activity destruction must not cancel a newer intent", requests.cancel("old"))
            oldGate.complete("ripple://old-target")
            assertTrue(launches.isEmpty())
            assertTrue(requests.inProgress("new"))
            newGate.complete("ripple://new-target")
            assertEquals(listOf("chat" to "ripple://new-target"), launches)
            assertTrue(failures.isEmpty())
        } finally { scope.cancel() }
    }

    @Test fun finalHostDismissalCancelsPreparationWithoutLaunchingOrShowingFailure() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val requests = LauncherDraftRequests(scope)
            val gate = CompletableDeferred<String>()
            var delivered = false
            val failures = mutableListOf<Exception>()
            requests.begin("closing-host", "camera", { gate.await() },
                { _, _ -> delivered = true }, { failures += it })
            assertTrue(requests.cancel("closing-host"))
            gate.complete("ripple://late")
            assertFalse(delivered)
            assertFalse(requests.inProgress("closing-host"))
            assertTrue("Cancellation is not a preparation error", failures.isEmpty())
        } finally { scope.cancel() }
    }

    @Test fun preparationFailureIsReportedOnceAndNeverDeliversACameraTarget() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val requests = LauncherDraftRequests(scope)
            val failure = IOException("History could not be saved")
            val failures = mutableListOf<Exception>()
            requests.begin("failed", "camera", { throw failure },
                { _, _ -> error("Failed reset must not deliver capture") }, { failures += it })
            assertEquals(listOf(failure), failures)
            assertFalse(requests.inProgress("failed"))
            requests.begin("failed", "camera", { error("A recreated failed request must not retry silently") },
                { _, _ -> error("No target") }, { failures += it })
            assertEquals(1, failures.size)
        } finally { scope.cancel() }
    }
}
