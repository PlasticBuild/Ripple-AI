package com.plasticbuild.ripple.ui

import android.net.Uri
import android.os.Looper
import com.plasticbuild.ripple.BrowserPrivacy
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BrowserPhotoPickerPreparationTest {
    private class Copy { var closed = 0 }
    private val selected = arrayOf(Uri.parse("content://test/original-photo.jpg"))
    private fun waitUntil(check: () -> Boolean) = runBlocking {
        withTimeout(10_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
    }

    @Test fun successfulCopiesOutliveCallbackAndAreReleasedOnlyWithTheirBrowser() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val first = Any(); val other = Any(); val copy = Copy(); var delivered = false
        val helper = BrowserPhotoPickerPreparation(scope, { candidates ->
            assertArrayEquals(selected, candidates); copy
        }, { it.closed++ })
        try {
            helper.start(first, selected, { true }) { result ->
                assertSame(copy, result); assertEquals(0, copy.closed); delivered = true
            }
            waitUntil { delivered }
            helper.release(other); assertEquals(0, copy.closed)
            helper.release(first); assertEquals(1, copy.closed)
            helper.release(first); assertEquals(1, copy.closed)
        } finally { helper.close(); scope.cancel() }
    }

    @Test fun disposedOwnerNeverReceivesResultAndItsPreparedCopyIsDeleted() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val ready = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
        val copy = Copy(); var owns = true; var deliveries = 0
        val helper = BrowserPhotoPickerPreparation(scope, { _ -> entered.complete(Unit); ready.await(); copy }, { it.closed++ })
        try {
            helper.start(Any(), selected, { owns }) { deliveries++ }
            waitUntil { entered.isCompleted }; owns = false; ready.complete(Unit)
            waitUntil { copy.closed == 1 }; assertEquals(0, deliveries)
        } finally { helper.close(); scope.cancel() }
    }

    @Test fun cancelledPreparationThatFinishesLateStillDiscardsItsPrivateCopy() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val ready = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
        val copy = Copy(); var deliveries = 0
        val helper = BrowserPhotoPickerPreparation(scope, { _ ->
            entered.complete(Unit)
            withContext(NonCancellable) { ready.await() }
            copy
        }, { it.closed++ })
        try {
            helper.start(Any(), selected, { true }) { deliveries++ }
            waitUntil { entered.isCompleted }; helper.cancelPending(); ready.complete(Unit)
            waitUntil { copy.closed == 1 }; assertEquals(0, deliveries)
        } finally { helper.close(); scope.cancel() }
    }

    @Test fun replacementRequestCannotReceiveAnOlderPreparedPhoto() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val oldReady = CompletableDeferred<Unit>(); val oldEntered = CompletableDeferred<Unit>()
        val oldCopy = Copy(); val newCopy = Copy(); val received = mutableListOf<Copy?>(); var calls = 0
        val helper = BrowserPhotoPickerPreparation(scope, { _ ->
            if (calls++ == 0) {
                oldEntered.complete(Unit)
                withContext(NonCancellable) { oldReady.await() }
                oldCopy
            } else newCopy
        }, { it.closed++ })
        try {
            helper.start(Any(), selected, { true }) { received += it }
            waitUntil { oldEntered.isCompleted }
            helper.start(Any(), selected, { true }) { received += it }
            waitUntil { received.size == 1 }; assertSame(newCopy, received.single())
            oldReady.complete(Unit); waitUntil { oldCopy.closed == 1 }
            assertEquals(1, received.size); assertEquals(0, newCopy.closed)
            helper.close(); assertEquals(1, newCopy.closed)
        } finally { helper.close(); scope.cancel() }
    }

    @Test fun sanitationFailureReportsNullOnceAndNeverReturnsOriginalUris() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var deliveries = 0
        val helper = BrowserPhotoPickerPreparation<Copy>(scope, { _ -> throw IOException("Unreadable image") }, { it.closed++ })
        try {
            helper.start(Any(), selected, { true }) { assertNull(it); deliveries++ }
            waitUntil { deliveries == 1 }; helper.cancelPending(); assertEquals(1, deliveries)
        } finally { helper.close(); scope.cancel() }
    }

    @Test fun closedBrowserDiscardsAllDeliveredCopiesWithoutDeletingOtherOwners() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val first = Any(); val second = Any(); val copies = mutableListOf<Copy>(); var delivered = 0
        val helper = BrowserPhotoPickerPreparation(scope, { _ -> Copy().also(copies::add) }, { it.closed++ })
        try {
            helper.start(first, selected, { true }) { delivered++ }; waitUntil { delivered == 1 }
            helper.start(second, selected, { true }) { delivered++ }; waitUntil { delivered == 2 }
            helper.release(first); assertEquals(1, copies[0].closed); assertEquals(0, copies[1].closed)
            helper.close(); assertEquals(1, copies[0].closed); assertEquals(1, copies[1].closed)
        } finally { helper.close(); scope.cancel() }
    }

    @Test fun capabilityRevokedOffMainVetoesSuspendedSanitationBeforeViewPredicateChanges() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val entered = CompletableDeferred<Unit>(); val ready = CompletableDeferred<Unit>()
        val copy = Copy(); val token = BrowserPrivacy.openGhostSession(); var delivered = 0
        val stillVisibleAndCurrentView = true // Cleanup has not changed the UI ownership predicates.
        val helper = BrowserPhotoPickerPreparation(scope, { _ ->
            entered.complete(Unit); ready.await(); copy
        }, { it.closed++ })
        try {
            helper.start(Any(), selected,
                { stillVisibleAndCurrentView && BrowserPrivacy.isSessionActive(token) }) { delivered++ }
            waitUntil { entered.isCompleted }
            Thread { BrowserPrivacy.closeGhostSession(token) }.apply { start(); join() }
            assertFalse(BrowserPrivacy.isSessionActive(token))
            ready.complete(Unit)
            waitUntil { copy.closed == 1 }
            assertEquals(0, delivered); assertTrue(stillVisibleAndCurrentView)
            helper.close(); assertEquals(1, copy.closed)
        } finally { BrowserPrivacy.closeGhostSession(token); helper.close(); scope.cancel() }
    }

}
