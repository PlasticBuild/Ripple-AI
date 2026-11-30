package com.plasticbuild.ripple.ui

import org.junit.Assert.*
import org.junit.Test

class SlideConfirmationGateTest {
    @Test fun farEndTapOrDragNeverConfirms() {
        val gate = SlideConfirmationGate()
        assertFalse(gate.begin(150f, 48f, 160f, true))
        gate.move(160f, 160f)
        assertFalse(gate.release(160f, true))
    }
    @Test fun thumbTapCannotConfirm() {
        val gate = SlideConfirmationGate()
        assertTrue(gate.begin(24f, 48f, 160f, true))
        assertFalse(gate.release(160f, true))
    }
    @Test fun finalUpMovementCompletesAnAlreadyStartedDrag() {
        val gate = SlideConfirmationGate()
        gate.begin(24f, 48f, 403f, true)
        gate.move(360f, 403f)
        assertTrue(gate.release(403f, true, finalDelta = 61f))
        assertFalse(gate.release(403f, true, finalDelta = 61f))
    }
    @Test fun finalUpCoordinatesCannotTurnATapIntoADrag() {
        val gate = SlideConfirmationGate()
        gate.begin(24f, 48f, 403f, true)
        assertFalse(gate.release(403f, true, finalDelta = 421f))
        assertFalse(gate.begin(350f, 48f, 403f, true))
        assertFalse(gate.release(403f, true, finalDelta = 421f))
    }
    @Test fun finalUpMovementBackFromTheEdgeDoesNotConfirm() {
        val gate = SlideConfirmationGate()
        gate.begin(24f, 48f, 403f, true)
        gate.move(403f, 403f)
        assertFalse(gate.release(403f, true, finalDelta = -40f))
        assertEquals(0f, gate.offset, 0f)
    }
    @Test fun shortAndCancelledDragsReset() {
        val gate = SlideConfirmationGate()
        gate.begin(24f, 48f, 160f, true); gate.move(151f, 160f)
        assertFalse(gate.release(160f, true)); assertEquals(0f, gate.offset, 0f)
        gate.begin(24f, 48f, 160f, true); gate.move(160f, 160f); gate.cancel()
        assertFalse(gate.release(160f, true)); assertEquals(0f, gate.offset, 0f)
        assertTrue(gate.begin(24f, 48f, 160f, true)); gate.move(160f, 160f)
        assertTrue(gate.release(160f, true))
    }
    @Test fun thresholdReachedThenReleasedCommitsOnce() {
        val gate = SlideConfirmationGate()
        gate.begin(24f, 48f, 160f, true); gate.move(152f, 160f)
        assertTrue(gate.release(160f, true))
        assertFalse(gate.release(160f, true)); assertFalse(gate.accessibleConfirm(true))
        assertFalse(gate.begin(24f, 48f, 160f, true))
    }
    @Test fun slidingBackBeforeReleaseDoesNotCommit() {
        val gate = SlideConfirmationGate()
        gate.begin(24f, 48f, 160f, true); gate.move(160f, 160f); gate.move(-40f, 160f)
        assertFalse(gate.release(160f, true))
    }
    @Test fun disabledOrInvalidSizeNeverConfirms() {
        val gate = SlideConfirmationGate()
        assertFalse(gate.begin(24f, 48f, 160f, false)); assertFalse(gate.accessibleConfirm(false))
        assertFalse(gate.begin(24f, 48f, 0f, true))
        gate.begin(24f, 48f, 160f, true); gate.move(160f, 160f)
        assertFalse(gate.release(160f, false))
    }
    @Test fun explicitAccessibleActionIsAvailableWithoutDragAndOneShot() {
        val gate = SlideConfirmationGate()
        assertTrue(gate.accessibleConfirm(true))
        assertFalse(gate.accessibleConfirm(true))
        assertFalse(gate.begin(24f, 48f, 160f, true))
    }
}
