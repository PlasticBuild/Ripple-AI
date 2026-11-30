package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class ChatJumpControlStateTest {
    @Test fun firstActualUpwardPixelLatchesDespitePreMeasureBottomSnapshot() {
        val state = ChatJumpControlState()
        state.consumed(.1f, atBottom = true)
        assertTrue(state.active)
    }
    @Test fun partialDownwardOrNoScrollDoesNotRemoveTheLatchedControl() {
        val state = ChatJumpControlState()
        state.consumed(1f, atBottom = false)
        listOf(-.1f, -100f, 0f, Float.NaN, Float.POSITIVE_INFINITY).forEach {
            state.consumed(it, atBottom = false)
            assertTrue(state.active)
        }
    }
    @Test fun onlyObservedRealBottomResetsThenAnotherUpwardGestureCanLatch() {
        val state = ChatJumpControlState()
        listOf(-1f, 0f, Float.NaN).forEach { state.consumed(it, atBottom = false); assertFalse(state.active) }
        state.consumed(1f, atBottom = false)
        state.reachedBottom()
        assertFalse(state.active)
        state.consumed(1f, atBottom = false)
        state.consumed(-1f, atBottom = true)
        assertFalse(state.active)
        state.consumed(.1f, atBottom = false)
        assertTrue(state.active)
    }
}
