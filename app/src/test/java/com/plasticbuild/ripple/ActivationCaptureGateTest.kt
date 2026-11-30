package com.plasticbuild.ripple

import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ActivationCaptureGateTest {
    private val gate = ActivationCaptureGate(Handler(Looper.getMainLooper()))
    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Test fun completedBottomHoldCapturesBeforeReleaseWithoutTouchHandoff() {
        var captures = 0
        gate.down(true)
        gate.capture(completedHold = true) { captures++ }
        assertTrue(gate.retainsTouch)
        assertEquals(1, captures)
        idle(5_000); assertEquals(1, captures)
        gate.up(); idle(1_000); assertEquals(1, captures)
    }

    @Test fun completedHoldClaimsOneCaptureBeforeAnEventualCancellation() {
        var captures = 0
        gate.down(true)
        gate.capture(completedHold = true) { captures++ }
        gate.capture(completedHold = true) { captures++ }
        gate.touchCancelled()
        gate.up(); idle(1_000); assertEquals(1, captures)
        assertFalse(gate.retainsTouch)
    }

    @Test fun detachedOrReplacedHoldRejectsItsOldThresholdTimer() {
        var captures = 0
        gate.down(true); gate.whenHoldReady { gate.capture(true) { captures++ } }
        gate.cancel(); gate.down(false)
        idle(ActivationCaptureGate.LONG_HOLD_MS); assertEquals(0, captures)
        gate.capture(true) { captures++ }; assertEquals(1, captures)
    }

    @Test fun fingerDriftCancelsPendingHoldButDoesNotDisableAssignedSwipe() {
        var captures = 0
        gate.down(true); gate.whenHoldReady { gate.capture(true) { captures++ } }
        gate.cancelHold()
        idle(ActivationCaptureGate.LONG_HOLD_MS)
        assertEquals(0,captures)
        gate.capture { captures++ }; gate.up()
        idle(ActivationCaptureGate.NAVIGATION_SETTLE_MS); assertEquals(1, captures)
        gate.up(); idle(1_000); assertEquals(1, captures)
    }

    @Test fun otherBottomGesturesKeepTheirReleaseAndNavigationSettleDelay() {
        var captures = 0
        gate.down(true)
        gate.capture { captures++ }
        idle(5_000)
        assertEquals(0, captures)
        gate.up()
        idle(ActivationCaptureGate.NAVIGATION_SETTLE_MS - 1)
        assertEquals(0, captures)
        idle(1)
        assertEquals(1, captures)
    }

    @Test fun completedBottomHoldDoesNotWaitForReleaseAndNeverRepeatsOnUp() {
        var captures = 0
        gate.down(true)
        gate.capture(completedHold = true) { captures++ }
        assertEquals(1, captures)
        idle(5_000)
        assertEquals(1, captures)
        gate.capture(completedHold = true) { captures++ }
        gate.up()
        assertFalse(gate.retainsTouch)
        idle(ActivationCaptureGate.NAVIGATION_SETTLE_MS)
        assertEquals(1, captures)
    }

    @Test fun cancelledCompletedHoldReleasesOwnershipWithoutLaunchingAgain() {
        var captures = 0
        gate.down(true)
        gate.whenHoldReady { gate.capture(completedHold = true) { captures++ } }
        gate.cancel()
        assertFalse(gate.retainsTouch)
        gate.whenHoldReady { gate.capture(completedHold = true) { captures++ } }
        gate.up()
        idle(1_000)
        assertEquals(0, captures)
    }

    @Test fun releaseBeforeHoldThresholdRejectsALateCallback() {
        var captures = 0
        gate.down(true)
        gate.up()
        gate.capture(completedHold = true) { captures++ }
        assertFalse(gate.retainsTouch)
        idle(1_000)
        assertEquals(0, captures)
    }

    @Test fun duplicateOrdinaryCaptureCallbacksClaimOnlyOneAction() {
        var captures = 0
        gate.down(false)
        gate.capture { captures++ }
        gate.capture { captures++ }
        gate.up()
        assertEquals(1, captures)
        assertFalse(gate.retainsTouch)
    }

    @Test fun nextGestureCanCaptureAfterAnImmediateHoldWasReleased() {
        var captures = 0
        gate.down(false)
        gate.capture(completedHold = true) { captures++ }
        assertTrue(gate.retainsTouch)
        gate.up()
        gate.down(false)
        gate.capture(completedHold = true) { captures++ }
        assertEquals(2, captures)
        gate.cancel()
        assertFalse(gate.retainsTouch)
    }

    @Test fun cancelledOrStolenSystemGestureNeverCapturesOnRelease() {
        var captures = 0
        gate.down(true)
        gate.capture { captures++ }
        gate.cancel()
        gate.capture { captures++ }
        gate.up()
        idle(1_000)
        assertEquals(0, captures)
    }

    @Test fun startingAnotherGestureCancelsAnUnsettledCapture() {
        var captures = 0
        gate.down(true)
        gate.capture { captures++ }
        gate.up()
        gate.down(true)
        idle(1_000)
        assertEquals(0, captures)
        gate.capture { captures++ }
        gate.up()
        idle(1_000)
        assertEquals(1, captures)
    }

    @Test fun ordinaryOverlayPlacementKeepsImmediateActivation() {
        var captures = 0
        gate.down(false)
        gate.capture { captures++ }
        assertEquals(1, captures)
        gate.up()
        idle(1_000)
        assertEquals(1, captures)
    }

    @Test fun releaseWithoutAnAssignedCaptureDoesNoWork() {
        gate.down(true)
        gate.up()
        assertTrue(shadowOf(Looper.getMainLooper()).isIdle)
    }

    @Test fun holdAboveNavigationBandFiresAtThresholdAndNeverAgainOnRelease() {
        var captures = 0
        gate.down(false)
        gate.capture(completedHold = true) { captures++ }
        assertEquals(1, captures)
        assertTrue(gate.retainsTouch)
        gate.up()
        idle(1_000)
        assertEquals(1, captures)
        assertFalse(gate.retainsTouch)
    }

    @Test fun cancellationDuringNavigationSettlePreventsCapture() {
        var captures = 0
        gate.down(true)
        gate.capture { captures++ }
        gate.up()
        idle(100)
        gate.cancel()
        idle(1_000)
        assertEquals(0, captures)
    }

    @Test fun actualDisplayInsetsDoNotExpandToTheConservativeFallbackBand() {
        assertEquals(84, ActivationCaptureGate.navigationBand(84, 0, 3f))
        assertEquals(0, ActivationCaptureGate.navigationBand(0, 0, 3f))
        assertEquals(144, ActivationCaptureGate.navigationBand(null, 0, 3f))
        assertEquals(170, ActivationCaptureGate.navigationBand(null, 170, 3f))
    }

    @Test fun ctsHoldUsesItsThresholdAndRunsWhileFingerIsStillDown() {
        var captures = 0
        gate.down(true)
        idle(500) // Android recognizes a hold before CTS's deliberate threshold.
        gate.whenHoldReady { gate.capture(true) { captures++ } }
        gate.whenHoldReady { gate.capture(true) { captures++ } }
        idle(ActivationCaptureGate.LONG_HOLD_MS - 501)
        assertEquals(0,captures)
        idle(1)
        assertEquals(1,captures);assertTrue(gate.retainsTouch)
        gate.up();idle(1_000);assertEquals(1,captures)
    }

    @Test fun releaseBetweenAndroidAndCtsThresholdCancelsThePendingCapture() {
        var captures = 0
        gate.down(true);idle(500)
        gate.whenHoldReady { gate.capture(true) { captures++ } }
        idle(300);gate.up();idle(2_000)
        assertEquals(0,captures);assertFalse(gate.retainsTouch)
    }

    @Test fun bottomHoldShowsPreviewWhileHeldButActivityWaitsForNavigationToSettle() {
        var preview = 0
        var launches = 0
        gate.down(true)
        gate.whenHoldReady {
            gate.capture(true) {
                assertTrue(gate.needsHeldPreview)
                preview++
                assertTrue(gate.afterHeldRelease { launches++ })
            }
        }
        idle(ActivationCaptureGate.LONG_HOLD_MS)
        assertEquals(1,preview);assertEquals(0,launches)
        idle(5_000);assertEquals(0,launches)
        gate.up()
        assertFalse(gate.needsHeldPreview)
        idle(ActivationCaptureGate.NAVIGATION_SETTLE_MS-1);assertEquals(0,launches)
        idle(1);assertEquals(1,launches)
        gate.up();idle(1_000);assertEquals(1,launches)
    }

    @Test fun aboveNavigationHoldDoesNotNeedAStagingWindowOrDelay() {
        var launches = 0
        gate.down(false)
        gate.capture(true) {
            assertFalse(gate.needsHeldPreview)
            gate.afterHeldRelease { launches++ }
        }
        assertEquals(1,launches)
        gate.up();idle(1_000);assertEquals(1,launches)
    }

    @Test fun screenshotReadyAfterUpWaitsOnlyTheRemainingNavigationSettleTime() {
        var launches = 0
        gate.down(true);gate.capture(true) {}
        gate.up();idle(100)
        assertFalse(gate.needsHeldPreview)
        gate.afterHeldRelease { launches++ }
        idle(ActivationCaptureGate.NAVIGATION_SETTLE_MS-101);assertEquals(0,launches)
        idle(1);assertEquals(1,launches)
    }

    @Test fun aSlowScreenshotAfterNavigationSettledLaunchesImmediately() {
        var launches = 0
        gate.down(true);gate.capture(true) {}
        gate.up();idle(1_000)
        gate.afterHeldRelease { launches++ }
        assertEquals(1,launches)
    }

    @Test fun cancellationCleansThePreviewAndRejectsDelayedScreenshotLaunch() {
        var cleaned = 0
        var launches = 0
        gate.onCapturedHoldCancelled = { cleaned++ }
        gate.down(true);gate.capture(true) {}
        gate.touchCancelled()
        assertFalse(gate.capturedHoldValid)
        assertFalse(gate.afterHeldRelease { launches++ })
        gate.cancel();gate.up();idle(1_000)
        assertEquals(1,cleaned);assertEquals(0,launches)
    }

    @Test fun cancellationOrReplacementDuringSettleCancelsTheRealActivity() {
        var launches = 0
        gate.down(true);gate.capture(true) { gate.afterHeldRelease { launches++ } }
        gate.up();idle(100)
        gate.down(false)
        idle(1_000);assertEquals(0,launches)
        gate.capture(true) { gate.afterHeldRelease { launches++ } }
        assertEquals(1,launches)
    }

    @Test fun duplicateReleaseLaunchRegistrationCannotReplaceTheCapture() {
        var launches = 0
        gate.down(true);gate.capture(true) {}
        assertTrue(gate.afterHeldRelease { launches++ })
        assertFalse(gate.afterHeldRelease { launches+=100 })
        gate.up();idle(1_000)
        assertEquals(1,launches)
    }
}
