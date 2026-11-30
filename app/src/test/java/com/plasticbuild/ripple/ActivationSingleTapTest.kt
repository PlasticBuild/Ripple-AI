package com.plasticbuild.ripple

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import com.plasticbuild.ripple.data.ActionType
import com.plasticbuild.ripple.data.GestureType
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ActivationSingleTapTest {
    private val handler = Handler(Looper.getMainLooper())
    private var singles = 0
    private var doubles = 0
    private var holds = 0
    private var downAt = 0L
    private var downX = 100f
    private lateinit var single: ActivationSingleTap
    private lateinit var detector: GestureDetector
    private lateinit var listener: GestureDetector.SimpleOnGestureListener
    private val gate = ActivationCaptureGate(handler)

    private fun setup(gestures: Map<GestureType, ActionType>) {
        single = ActivationSingleTap(gestures) { singles++ }
        listener = object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent) = single.up(e)
            override fun onSingleTapConfirmed(e: MotionEvent) = single.confirmed(e)
            override fun onDoubleTap(e: MotionEvent): Boolean { doubles++; return true }
        }
        detector = GestureDetector(RuntimeEnvironment.getApplication(), listener, handler)
    }

    @Test fun longPressOnlyShortTapForwardsAtUpWithoutDoubleTapTimeout() {
        setup(mapOf(GestureType.LONG_PRESS to ActionType.CTS_AUTO))
        down(); idle(40); send(MotionEvent.ACTION_UP)
        assertEquals("Release must dispatch before Android's confirmation timer", 1, singles)
        idle(1000)
        assertEquals(1, singles); assertEquals(0, holds); assertEquals(0, doubles)
    }

    @Test fun twoNormalTapsRemainTwoImmediateTapsWhenMultiTapIsUnassigned() {
        setup(mapOf(GestureType.LONG_PRESS to ActionType.CTS_AUTO, GestureType.DOUBLE_TAP to ActionType.NONE))
        repeat(2) { down(); idle(40); send(MotionEvent.ACTION_UP); assertEquals(it + 1, singles); idle(60) }
        idle(1000)
        assertEquals(2, singles); assertEquals(0, doubles); assertEquals(0, holds)
    }

    @Test fun assignedDoubleTapStillClaimsBothTapsWithoutForwardingSingle() {
        setup(mapOf(GestureType.DOUBLE_TAP to ActionType.CTS_AUTO))
        down(); idle(40); send(MotionEvent.ACTION_UP)
        assertEquals(0, singles)
        idle(60); down(); idle(40); send(MotionEvent.ACTION_UP); idle(1000)
        assertEquals(1, doubles); assertEquals(0, singles)
    }

    @Test fun isolatedTapWithAssignedDoubleTapWaitsForConfirmationExactlyOnce() {
        setup(mapOf(GestureType.DOUBLE_TAP to ActionType.CTS_AUTO))
        down(); idle(40); send(MotionEvent.ACTION_UP)
        assertEquals(0, singles)
        idle(1000)
        assertEquals(1, singles); assertEquals(0, doubles)
    }

    @Test fun separatelyConfirmedTapsWithAssignedDoubleTapBothForwardExactlyOnce() {
        setup(mapOf(GestureType.DOUBLE_TAP to ActionType.CTS_AUTO))
        down(x = 100f); idle(40); send(MotionEvent.ACTION_UP)
        assertEquals(0, singles)
        idle(1000)
        assertEquals(1, singles)
        // AOSP replaces a pending confirmation when a new far-away DOWN is
        // still inside its double-tap window. Preserve those framework semantics;
        // this test exercises two real confirmed streams and their identities.
        down(x = 800f)
        assertEquals(1, singles)
        idle(40); send(MotionEvent.ACTION_UP); idle(1000)
        assertEquals(2, singles); assertEquals(0, doubles)
    }

    @Test fun assignedTripleTapAlsoKeepsTheConfirmationWindow() {
        setup(mapOf(GestureType.TRIPLE_TAP to ActionType.CTS_AUTO))
        down(); idle(40); send(MotionEvent.ACTION_UP)
        assertEquals(0, singles)
        idle(1000); assertEquals(1, singles)
    }

    @Test fun verifiedNativeHomeShortTapIsImmediateEvenWithAssignedMultiTap() {
        setup(mapOf(GestureType.DOUBLE_TAP to ActionType.CTS_AUTO, GestureType.TRIPLE_TAP to ActionType.CTS_AUTO))
        repeat(2) { down(native = true); idle(40); send(MotionEvent.ACTION_UP); assertEquals(it + 1, singles); idle(60) }
        idle(1000)
        assertEquals(2, singles); assertEquals(0, doubles); assertEquals(0, holds)
    }

    @Test fun completedCustomHoldNeverForwardsHomeOnRelease() {
        setup(mapOf(GestureType.LONG_PRESS to ActionType.CTS_AUTO))
        down(native = true)
        gate.whenHoldReady(350) {
            send(MotionEvent.ACTION_CANCEL)
            gate.capture(true) { holds++ }
        }
        idle(350); assertEquals(1, holds)
        send(MotionEvent.ACTION_UP); idle(1000)
        assertEquals(1, holds); assertEquals(0, singles)
    }

    @Test fun releaseAfterSystemLongPressButBeforeCustomThresholdStillForwardsHomeAtUp() {
        setup(mapOf(GestureType.LONG_PRESS to ActionType.CTS_AUTO))
        down(native = true)
        gate.whenHoldReady(2_000) { gate.capture(true) { holds++ } }
        idle(800)
        assertEquals(0, holds); assertEquals(0, singles)
        send(MotionEvent.ACTION_UP)
        assertEquals(1, singles)
        idle(2_000)
        assertEquals(1, singles); assertEquals(0, holds)
    }

    @Test fun customLongHoldStillFiresAfterAndroidLongPressTimeout() {
        setup(mapOf(GestureType.LONG_PRESS to ActionType.CTS_AUTO))
        down(native = true)
        gate.whenHoldReady(2_000) {
            send(MotionEvent.ACTION_CANCEL)
            gate.capture(true) { holds++ }
        }
        idle(1_999); assertEquals(0, holds)
        idle(1); assertEquals(1, holds)
        send(MotionEvent.ACTION_UP); idle(1_000)
        assertEquals(1, holds); assertEquals(0, singles)
    }

    @Test fun cancelledTouchNeverForwardsOrLaunchesLater() {
        setup(mapOf(GestureType.LONG_PRESS to ActionType.CTS_AUTO))
        down(native = true); idle(40); send(MotionEvent.ACTION_CANCEL); gate.cancel(); idle(1000)
        assertEquals(0, singles); assertEquals(0, holds)
    }

    private fun down(native: Boolean = false, x: Float = 100f) {
        downAt = SystemClock.uptimeMillis()
        downX = x
        gate.down(native)
        single.down(native, detector, listener)
        send(MotionEvent.ACTION_DOWN)
    }

    private fun send(action: Int) {
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, downX, 100f, 0)
        try { detector.onTouchEvent(event) } finally { event.recycle() }
        if (action == MotionEvent.ACTION_UP) gate.up()
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
}
