package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class CaptureImeHandoffStateTest {
    @Test fun slowWindowStartupDoesNotSpendTheFocusedKeyboardBudget() {
        val deadline = CaptureImeHandoffDeadline(1_000L)
        assertEquals(7_000L, deadline.remainingMillis(4_000L))
        assertTrue(deadline.startHide(4_000L))
        assertEquals(5_000L, deadline.remainingMillis(4_000L))
        assertEquals(3_400L, deadline.remainingMillis(5_600L))
    }

    @Test fun aWindowThatNeverBecomesReadyHasABoundedStartup() {
        val deadline = CaptureImeHandoffDeadline(1_000L)
        assertEquals(1L, deadline.remainingMillis(10_999L))
        assertEquals(0L, deadline.remainingMillis(11_000L))
        assertFalse(deadline.startHide(11_000L))
        assertFalse(deadline.startHide(20_000L))
    }

    @Test fun focusOrInsetCallbacksCannotKeepExtendingTheHideBudget() {
        val deadline = CaptureImeHandoffDeadline(0L)
        assertTrue(deadline.startHide(3_200L))
        assertFalse(deadline.startHide(4_000L))
        assertEquals(1L, deadline.remainingMillis(8_199L))
        assertEquals(0L, deadline.remainingMillis(8_200L))
        assertFalse(deadline.startHide(9_000L))
    }

    @Test fun hiddenDrawsCanFinishAfterTheOldCreationDeadline() {
        val deadline = CaptureImeHandoffDeadline(0L)
        val state = CaptureImeHandoffState()
        val animation = Any()
        state.onFocus(true)
        state.onInsets(true)
        assertTrue(state.requestHideIfReady())
        assertTrue(deadline.startHide(3_200L))
        state.onAnimationPrepared(animation)
        assertNull(state.onDraw(false))
        state.onAnimationEnded(animation)
        assertTrue(deadline.remainingMillis(5_000L) > 0L)
        assertNull(state.onDraw(false))
        assertEquals(CaptureImeHandoffState.Outcome.READY, state.onDraw(false))
    }

    @Test fun aFocusedKeyboardThatNeverSettlesStillBlocks() {
        val deadline = CaptureImeHandoffDeadline(0L)
        val state = CaptureImeHandoffState()
        state.onFocus(true)
        state.onInsets(true)
        assertTrue(state.requestHideIfReady())
        assertTrue(deadline.startHide(9_999L))
        assertNull(state.onDraw(true))
        assertEquals(0L, deadline.remainingMillis(14_999L))
        assertEquals(CaptureImeHandoffState.Outcome.BLOCKED, state.onTimeout())
        assertNull(state.onDraw(false))
    }

    @Test fun keyboardClosingKeepsTheCoverThroughHiddenEndStateInsets() {
        val state = CaptureImeHandoffState()
        val closing = Any()
        state.onFocus(true)
        state.onInsets(true)
        assertTrue(state.requestHideIfReady())
        state.onAnimationPrepared(closing)
        state.onInsets(false)
        repeat(3) { assertNull(state.onDraw(false)) }
        state.onAnimationEnded(closing)
        assertNull(state.onDraw(false))
        assertEquals(CaptureImeHandoffState.Outcome.READY, state.onDraw(false))
    }

    @Test fun alreadyHiddenKeyboardUncoversAfterTheExplicitHideAndSettledDraws() {
        val state = CaptureImeHandoffState()
        state.onFocus(true)
        state.onInsets(false)
        assertNull(state.onDraw(false))
        assertTrue(state.requestHideIfReady())
        assertFalse(state.requestHideIfReady())
        assertNull(state.onDraw(false))
        assertEquals(CaptureImeHandoffState.Outcome.READY, state.onDraw(false))
        assertNull(state.onDraw(false))
        assertNull(state.onTimeout())
    }

    @Test fun missingInsetsOrFocusCannotUncoverTheCapture() {
        val state = CaptureImeHandoffState()
        state.onFocus(true)
        assertFalse(state.requestHideIfReady())
        assertNull(state.onDraw(null))
        state.onFocus(false)
        state.onInsets(false)
        assertFalse(state.requestHideIfReady())
        repeat(3) { assertNull(state.onDraw(false)) }
        assertEquals(CaptureImeHandoffState.Outcome.BLOCKED, state.onTimeout())
    }

    @Test fun visibleOrUnfinishedKeyboardTimesOutWithoutExposingTheToolbar() {
        for (animating in listOf(false, true)) {
            val state = CaptureImeHandoffState()
            state.onFocus(true)
            state.onInsets(true)
            assertTrue(state.requestHideIfReady())
            if (animating) state.onAnimationPrepared(Any())
            repeat(3) { assertNull(state.onDraw(!animating)) }
            assertEquals(CaptureImeHandoffState.Outcome.BLOCKED, state.onTimeout())
            assertNull(state.onDraw(false))
            assertNull(state.onTimeout())
        }
    }

    @Test fun interruptedHideAndFocusLossRequireNewSettledDraws() {
        val state = CaptureImeHandoffState()
        val first = Any()
        val second = Any()
        state.onFocus(true)
        state.onInsets(true)
        assertTrue(state.requestHideIfReady())
        state.onAnimationPrepared(first)
        state.onAnimationPrepared(second)
        state.onAnimationEnded(first)
        assertNull(state.onDraw(false))
        state.onAnimationEnded(second)
        assertNull(state.onDraw(false))
        state.onFocus(false)
        state.onFocus(true)
        assertNull(state.onDraw(false))
        state.onInsets(true)
        assertNull(state.onDraw(true))
        assertNull(state.onDraw(false))
        assertEquals(CaptureImeHandoffState.Outcome.READY, state.onDraw(false))
    }

    @Test fun retirementRejectsLateInsetsAnimationAndTimeoutCallbacks() {
        val state = CaptureImeHandoffState()
        val animation = Any()
        state.onFocus(true)
        state.onInsets(true)
        assertTrue(state.requestHideIfReady())
        state.onAnimationPrepared(animation)
        state.close()
        state.onAnimationEnded(animation)
        state.onFocus(true)
        state.onInsets(false)
        assertFalse(state.requestHideIfReady())
        assertNull(state.onDraw(false))
        assertNull(state.onTimeout())
    }
}
