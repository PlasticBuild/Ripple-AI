package com.plasticbuild.ripple.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class HistorySwipeTest {
    @Test fun rightSwipeOpensAfterThreshold() {
        val gesture = HistorySwipe(24f)
        assertEquals(HistorySwipe.Result.WAIT, gesture.move(10f, 2f, false))
        assertEquals(HistorySwipe.Result.OPEN, gesture.move(30f, 5f, false))
    }
    @Test fun consumedChildScrollNeverOpensHistoryLater() {
        val gesture = HistorySwipe(24f)
        assertEquals(HistorySwipe.Result.ABORT, gesture.move(10f, 0f, true))
        assertEquals(HistorySwipe.Result.ABORT, gesture.move(100f, 0f, false))
    }
    @Test fun verticalOrLeftScrollingRemainsOwnedByContent() {
        assertEquals(HistorySwipe.Result.ABORT, HistorySwipe(24f).move(5f, 30f, false))
        assertEquals(HistorySwipe.Result.ABORT, HistorySwipe(24f).move(-30f, 0f, false))
    }
    @Test fun DiagonalMotionMustBecomeClearlyHorizontal() {
        val gesture = HistorySwipe(24f)
        assertEquals(HistorySwipe.Result.WAIT, gesture.move(28f, 20f, false))
        assertEquals(HistorySwipe.Result.OPEN, gesture.move(44f, 20f, false))
    }
}
