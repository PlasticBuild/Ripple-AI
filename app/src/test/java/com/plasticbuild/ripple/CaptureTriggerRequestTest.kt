package com.plasticbuild.ripple

import android.os.Handler
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class CaptureTriggerRequestTest {
    private val handler get() = Handler(Looper.getMainLooper())
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Test fun coldServiceCanConnectAfterTheOriginalHalfSecondWithoutLosingOrDuplicatingCapture() {
        var connected = false
        var captures = 0
        var completion: ((CaptureTriggerOutcome) -> Unit)? = null
        val results = mutableListOf<CaptureTriggerOutcome>()
        val request = CaptureTriggerRequest(handler, { true }, { _, callback ->
            if (!connected) CaptureTriggerStatus.WAITING_FOR_SERVICE else {
                captures++; completion = callback; CaptureTriggerStatus.STARTED
            }
        }, { fail("Successful ownership must not be canceled") }, results::add)
        request.start(); request.start()
        advance(499); assertEquals(0, captures)
        advance(201); assertEquals(0, captures); assertTrue(results.isEmpty())
        connected = true
        advance(100); assertEquals(1, captures)
        advance(4_000); assertTrue(results.isEmpty()); assertEquals(1, captures)
        completion!!(CaptureTriggerOutcome.OPENED); completion!!(CaptureTriggerOutcome.FAILED)
        request.close(); advance(60_000)
        assertEquals(listOf(CaptureTriggerOutcome.OPENED), results); assertEquals(1, captures)
    }

    @Test fun unavailableBindingIsBoundedAndCannotCaptureAfterItsOwnerHasFailed() {
        var attempts = 0
        var connected = false
        val results = mutableListOf<CaptureTriggerOutcome>()
        val request = CaptureTriggerRequest(handler, { true }, { _, _ ->
            attempts++; if (connected) CaptureTriggerStatus.STARTED else CaptureTriggerStatus.WAITING_FOR_SERVICE
        }, {}, results::add)
        request.start(); advance(5_000)
        val finalAttempts = attempts
        assertEquals(listOf(CaptureTriggerOutcome.UNAVAILABLE), results)
        connected = true; advance(60_000)
        assertEquals(finalAttempts, attempts)
    }

    @Test fun leavingWhileWaitingCancelsTheOwnerAndNoLaterReadinessCanLaunch() {
        var attempts = 0
        var canceled = 0
        val request = CaptureTriggerRequest(handler, { true }, { _, _ ->
            attempts++; CaptureTriggerStatus.WAITING_FOR_SERVICE
        }, { canceled++ }, { fail("Closed owner must not receive UI completion") })
        request.start(); advance(500); assertEquals(1, attempts)
        request.close(); request.close(); advance(60_000)
        assertEquals(1, attempts); assertEquals(1, canceled)
    }

    @Test fun leavingAfterSubmissionRevokesOnlyTheSubmittedOwnerAndIgnoresLateCompletion() {
        var submittedOwner: Any? = null
        var completion: ((CaptureTriggerOutcome) -> Unit)? = null
        val canceled = mutableListOf<Any>()
        val request = CaptureTriggerRequest(handler, { true }, { owner, callback ->
            submittedOwner = owner; completion = callback; CaptureTriggerStatus.STARTED
        }, canceled::add, { fail("Canceled launch must not finish a replacement Activity") })
        request.start(); advance(500); request.close()
        assertSame(submittedOwner, canceled.single())
        completion!!(CaptureTriggerOutcome.OPENED); advance(60_000)
        assertEquals(1, canceled.size)
    }

    @Test fun backgroundOwnerNeverSubmitsAndBusyIsReportedWithoutRetry() {
        var foreground = false
        var attempts = 0
        val results = mutableListOf<CaptureTriggerOutcome>()
        val request = CaptureTriggerRequest(handler, { foreground }, { _, _ ->
            attempts++; CaptureTriggerStatus.BUSY
        }, {}, results::add)
        request.start(); advance(700); assertEquals(0, attempts)
        foreground = true; advance(100); advance(60_000)
        assertEquals(1, attempts); assertEquals(listOf(CaptureTriggerOutcome.BUSY), results)
    }

    @Test fun tileWaitsForActualWindowFocusThenKeepsColdServiceRetryOwnership() {
        val handoff = TileCaptureWindowHandoff(android.os.SystemClock::uptimeMillis)
        var focused = false
        var connected = false
        var captures = 0
        var completion: ((CaptureTriggerOutcome) -> Unit)? = null
        val results = mutableListOf<CaptureTriggerOutcome>()
        val request = CaptureTriggerRequest(handler, { handoff.ready(focused) }, { _, callback ->
            if (!connected) CaptureTriggerStatus.WAITING_FOR_SERVICE else {
                captures++; completion = callback; CaptureTriggerStatus.STARTED
            }
        }, { fail("Completed owner must not be canceled") }, results::add)
        request.start(); advance(1_000)
        assertEquals(0, captures); assertTrue(results.isEmpty())
        focused = true; handoff.onFocus(true)
        advance(499); assertEquals(0, captures)
        advance(201); assertEquals(0, captures) // Actual focus is ready; the service is still cold.
        connected = true; advance(100)
        assertEquals(1, captures)
        completion!!(CaptureTriggerOutcome.OPENED); request.close(); advance(60_000)
        assertEquals(listOf(CaptureTriggerOutcome.OPENED), results); assertEquals(1, captures)
    }

    @Test fun losingWindowFocusRestartsTheWholeSettleIntervalBeforeScreenshot() {
        val handoff = TileCaptureWindowHandoff(android.os.SystemClock::uptimeMillis)
        var focused = false
        var captures = 0
        val request = CaptureTriggerRequest(handler, { handoff.ready(focused) }, { _, _ ->
            captures++; CaptureTriggerStatus.STARTED
        }, {}, { fail("No terminal callback in this ownership fixture") })
        request.start(); advance(500)
        focused = true; handoff.onFocus(true); advance(300)
        assertEquals(0, captures)
        focused = false; handoff.onFocus(false); advance(100)
        focused = true; handoff.onFocus(true); advance(499)
        assertEquals(0, captures)
        advance(101); assertEquals(1, captures)
        request.close(); advance(60_000); assertEquals(1, captures)
    }

    @Test fun aShadeThatKeepsFocusStillExpiresWithinTheOriginalReadinessDeadline() {
        val handoff = TileCaptureWindowHandoff(android.os.SystemClock::uptimeMillis)
        var focused = false
        var captures = 0
        val results = mutableListOf<CaptureTriggerOutcome>()
        val request = CaptureTriggerRequest(handler, { handoff.ready(focused) }, { _, _ ->
            captures++; CaptureTriggerStatus.STARTED
        }, {}, results::add)
        request.start(); advance(5_000)
        assertEquals(listOf(CaptureTriggerOutcome.UNAVAILABLE), results); assertEquals(0, captures)
        focused = true; handoff.onFocus(true); advance(60_000); request.close()
        assertEquals(0, captures); assertEquals(1, results.size)
    }
}
