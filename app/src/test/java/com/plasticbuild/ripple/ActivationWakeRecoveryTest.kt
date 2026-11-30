package com.plasticbuild.ripple

import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.plasticbuild.ripple.RippleAccessibilityService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ActivationWakeRecoveryTest {
    private val handler get() = Handler(Looper.getMainLooper())
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Test fun normalReadyWakeRestoresImmediatelyWithoutPolling() {
        var restores = 0
        val recovery = ActivationWakeRecovery(handler, { true }) { restores++; true }
        recovery.request()
        assertEquals(1, restores); assertFalse(recovery.hasPendingRetry)
        advance(60_000)
        assertEquals(1, restores)
    }

    @Test fun delayedUnlockReadinessRecoversWithoutAnotherBroadcastOrGeometryChange() {
        var unlockedAndConnected = false
        var restores = 0
        val recovery = ActivationWakeRecovery(handler, { unlockedAndConnected }) { restores++; true }
        recovery.request(); advance(120)
        assertEquals(0, restores); assertTrue(recovery.hasPendingRetry)
        unlockedAndConnected = true
        advance(279); assertEquals(0, restores)
        advance(1); assertEquals(1, restores); assertFalse(recovery.hasPendingRetry)
        advance(60_000); assertEquals(1, restores)
    }

    @Test fun lockCancellationInvalidatesPendingWakeAndLaterUnlockCanStartFresh() {
        var ready = false
        var restores = 0
        val recovery = ActivationWakeRecovery(handler, { ready }) { restores++; true }
        recovery.request(); recovery.cancel()
        assertFalse(recovery.hasPendingRetry)
        ready = true; advance(60_000); assertEquals(0, restores)
        recovery.request(); assertEquals(1, restores)
    }

    @Test fun repeatedWakeReplacesOnePendingAttemptInsteadOfAccumulatingCallbacks() {
        var ready = false
        var restores = 0
        var checks = 0
        val recovery = ActivationWakeRecovery(handler, { checks++; ready }) { restores++; true }
        recovery.request(); advance(100); recovery.request()
        ready = true
        advance(20); assertEquals(0, restores) // The first generation's deadline was cancelled.
        advance(99); assertEquals(0, restores)
        advance(1); assertEquals(1, restores); assertEquals(3, checks)
        assertFalse(recovery.hasPendingRetry); advance(60_000); assertEquals(1, restores)
    }

    @Test fun unavailableServiceExhaustsSixAttemptsWithinThreeSecondsAndStops() {
        var checks = 0
        var restores = 0
        var ready = false
        val recovery = ActivationWakeRecovery(handler, { checks++; ready }) { restores++; true }
        recovery.request(); advance(3_000)
        assertEquals(6, checks); assertEquals(0, restores); assertFalse(recovery.hasPendingRetry)
        ready = true; advance(60_000); assertEquals(6, checks); assertEquals(0, restores)
        recovery.request(); assertEquals(1, restores) // A later USER_PRESENT is a new bounded request.
    }

    @Test fun transientWindowRestoreFailureRetriesUntilAttachedThenStops() {
        var restores = 0
        val recovery = ActivationWakeRecovery(handler, { true }) { ++restores >= 2 }
        recovery.request(); assertEquals(1, restores); assertTrue(recovery.hasPendingRetry)
        advance(120); assertEquals(2, restores); assertFalse(recovery.hasPendingRetry)
        advance(60_000); assertEquals(2, restores)
    }

    @Test fun cancellationDuringRestoreCannotRescheduleAnOldGeneration() {
        var restores = 0
        lateinit var recovery: ActivationWakeRecovery
        recovery = ActivationWakeRecovery(handler, { true }) { restores++; recovery.cancel(); false }
        recovery.request(); assertFalse(recovery.hasPendingRetry)
        advance(60_000); assertEquals(1, restores)
    }

    @Test fun serviceScreenOffAndDestructionCancelRecoveryWhileAccessibilityIsNotReady() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(RippleAccessibilityService::class.java).create()
        val recovery = ReflectionHelpers.getField<ActivationWakeRecovery>(controller.get(), "wakeRecovery")
        try {
            app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT)); shadowOf(Looper.getMainLooper()).idle()
            assertTrue(recovery.hasPendingRetry)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); shadowOf(Looper.getMainLooper()).idle()
            assertFalse(recovery.hasPendingRetry)
            app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT)); shadowOf(Looper.getMainLooper()).idle()
            assertTrue(recovery.hasPendingRetry)
        } finally { controller.destroy() }
        assertFalse(recovery.hasPendingRetry); advance(60_000); assertFalse(recovery.hasPendingRetry)
    }
}
