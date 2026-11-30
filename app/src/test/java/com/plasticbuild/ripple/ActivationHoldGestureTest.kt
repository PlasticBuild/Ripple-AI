package com.plasticbuild.ripple

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

/** Real Android GestureDetector timeout/cancellation with the production capture gate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ActivationHoldGestureTest {
    private val handler = Handler(Looper.getMainLooper())
    private val gate = ActivationCaptureGate(handler)
    private lateinit var detector: GestureDetector
    private var downAt = 0L
    private var holds = 0
    private var doubles = 0
    private var singles = 0
    private var downX = 0f
    private var downY = 0f
    private var threshold = ActivationCaptureGate.LONG_HOLD_MS

    @Before fun prepareDetector() {
        detector = GestureDetector(RuntimeEnvironment.getApplication(), object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true
            override fun onLongPress(event: MotionEvent) {
                // Custom timer owns hold recognition.
            }
            override fun onDoubleTap(event: MotionEvent): Boolean {
                gate.capture { doubles++ }
                return true
            }
            override fun onSingleTapConfirmed(event: MotionEvent): Boolean { singles++; return true }
        }, handler)
    }

    @Test fun customShortHoldPreemptsSystemTimeoutWithoutForwardingASingleTap() {
        threshold = 200L
        send(MotionEvent.ACTION_DOWN)
        idle(199); assertEquals(0, holds)
        idle(1); assertEquals(1, holds)
        send(MotionEvent.ACTION_UP); idle(1000)
        assertEquals(0, singles); assertEquals(1, holds)
    }

    @Test fun stationaryBottomHoldLaunchesAtThresholdWithoutRelease() {
        send(MotionEvent.ACTION_DOWN)
        idle(threshold - 1)
        assertEquals(0, holds)
        idle(1)
        assertEquals("A completed CTS hold must not wait for finger release", 1, holds)
        assertTrue(gate.retainsTouch)
        idle(2_000)
        assertEquals(1, holds)
        send(MotionEvent.ACTION_UP)
        idle(ActivationCaptureGate.NAVIGATION_SETTLE_MS - 1)
        assertEquals(1, holds)
        idle(1)
        assertEquals(1, holds)
        idle(1_000)
        assertEquals("Release and delayed callbacks must not duplicate the capture", 1, holds)
        assertEquals(0, singles)
        assertFalse(gate.retainsTouch)
    }

    @Test fun stationaryHoldAboveNavigationFiresAtThresholdBeforeUp() {
        send(MotionEvent.ACTION_DOWN, inNavigationArea = false)
        idle(threshold - 1)
        assertEquals(0, holds)
        idle(1)
        assertEquals(1, holds)
        assertTrue(gate.retainsTouch)
        idle(2_000)
        send(MotionEvent.ACTION_UP)
        idle(1_000)
        assertEquals(1, holds)
        assertEquals(0, singles)
        assertFalse(gate.retainsTouch)
    }

    @Test fun bottomConfiguredAreaKeepsItsPositionAndNavigationProtection() {
        val screen = 2400
        val inset = 84
        val height = 120
        val top = screen - height
        // The target reaches the bottom, while its upper margin supports an
        // immediate hold without changing the saved position or its dimensions.
        val upperFinger = top + 8f
        send(MotionEvent.ACTION_DOWN, y = upperFinger, inNavigationArea = upperFinger >= screen - inset)
        idle(threshold)
        assertEquals(1, holds)
        assertTrue(gate.retainsTouch)
        send(MotionEvent.ACTION_UP, y = upperFinger)
        idle(1_000)
        assertEquals(1, holds)

        // A held touch inside Android's navigation band keeps the same window owner.
        val bottomFinger = screen - 1f
        send(MotionEvent.ACTION_DOWN, y = bottomFinger, inNavigationArea = bottomFinger >= screen - inset)
        idle(threshold)
        assertEquals(2, holds)
        assertTrue(gate.retainsTouch)
        send(MotionEvent.ACTION_UP, y = bottomFinger)
        idle(ActivationCaptureGate.NAVIGATION_SETTLE_MS)
        assertEquals(2, holds)
        assertEquals(screen, top + height)
    }

    @Test fun movingOutsideTouchSlopBeforeThresholdCancelsHold() {
        send(MotionEvent.ACTION_DOWN)
        idle(50)
        val slop = ViewConfiguration.get(RuntimeEnvironment.getApplication()).scaledTouchSlop
        send(MotionEvent.ACTION_MOVE, x = 20f + slop + 30f)
        idle(threshold + 1)
        send(MotionEvent.ACTION_UP, x = 20f + slop + 30f)
        idle(1_000)
        assertEquals(0, holds)
        assertFalse(gate.retainsTouch)
    }

    @Test fun movingAfterAndroidRecognizesHoldStillCancelsTheLaterCtsThreshold() {
        send(MotionEvent.ACTION_DOWN)
        idle(ViewConfiguration.getLongPressTimeout().toLong() + 50)
        assertEquals(0,holds)
        val slop=ViewConfiguration.get(RuntimeEnvironment.getApplication()).scaledTouchSlop
        send(MotionEvent.ACTION_MOVE,x=20f+slop+30f)
        idle(threshold);send(MotionEvent.ACTION_UP,x=20f+slop+30f);idle(1_000)
        assertEquals(0,holds);assertFalse(gate.retainsTouch)
    }

    @Test fun cancelledOrEarlyReleasedGestureDoesNotRunDelayedHold() {
        send(MotionEvent.ACTION_DOWN)
        idle(50)
        send(MotionEvent.ACTION_CANCEL)
        idle(threshold + 1)
        assertEquals(0, holds)
        send(MotionEvent.ACTION_DOWN)
        idle(50)
        send(MotionEvent.ACTION_UP)
        idle(threshold + 1)
        assertEquals(0, holds)
        assertEquals("Ordinary taps still reach the existing single-tap path", 1, singles)
        assertFalse(gate.retainsTouch)
    }

    @Test fun slightFingerJitterRecognizesBottomHoldAndCancellationCannotRepeatIt() {
        send(MotionEvent.ACTION_DOWN)
        idle(50)
        send(MotionEvent.ACTION_MOVE, x = 21f, y = 21f)
        idle(threshold - 50)
        assertEquals(1, holds)
        send(MotionEvent.ACTION_CANCEL)
        send(MotionEvent.ACTION_UP)
        idle(1_000)
        assertEquals(1, holds)
        assertFalse(gate.retainsTouch)
    }

    @Test fun aboveNavigationJitterKeepsImmediateHoldAndCancelCannotRepeatIt() {
        send(MotionEvent.ACTION_DOWN, inNavigationArea = false)
        idle(50)
        send(MotionEvent.ACTION_MOVE, x = 21f, y = 21f)
        idle(threshold - 50)
        assertEquals(1, holds)
        send(MotionEvent.ACTION_CANCEL)
        send(MotionEvent.ACTION_UP)
        idle(1_000)
        assertEquals(1, holds)
        assertFalse(gate.retainsTouch)
    }

    @Test fun doubleTapStillWaitsForReleaseAndNavigationSettle() {
        send(MotionEvent.ACTION_DOWN)
        idle(40)
        send(MotionEvent.ACTION_UP)
        idle(60)
        send(MotionEvent.ACTION_DOWN)
        assertEquals(0, doubles)
        idle(40)
        send(MotionEvent.ACTION_UP)
        idle(ActivationCaptureGate.NAVIGATION_SETTLE_MS - 1)
        assertEquals(0, doubles)
        idle(1)
        assertEquals(1, doubles)
        assertEquals(0, holds)
        assertEquals(0, singles)
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun send(action: Int, x: Float = 20f, y: Float = 20f, inNavigationArea: Boolean = true) {
        if (action == MotionEvent.ACTION_DOWN) {
            downAt = SystemClock.uptimeMillis();downX=x;downY=y;gate.down(inNavigationArea)
            gate.whenHoldReady(threshold) {
                val cancel = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                try { detector.onTouchEvent(cancel) } finally { cancel.recycle() }
                gate.capture(completedHold = true) { holds++ }
            }
        }
        if(action==MotionEvent.ACTION_MOVE) {
            val slop=ViewConfiguration.get(RuntimeEnvironment.getApplication()).scaledTouchSlop.toFloat()
            val dx=x-downX;val dy=y-downY
            if(dx*dx+dy*dy>slop*slop)gate.cancelHold()
        }
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            detector.onTouchEvent(event)
            when (action) {
                MotionEvent.ACTION_UP -> gate.up()
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> gate.cancel()
            }
        } finally { event.recycle() }
    }
}
