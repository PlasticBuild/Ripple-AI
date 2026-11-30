package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

/** A controllable elapsed clock verifies finite background consumption and irreversible expiry. */
class BackgroundResponseTimeoutTest {
    @Test fun visibleWorkDoesNotSpendTheBackgroundBudget() {
        val lease = BackgroundResponseLease(150_000)
        assertTrue(lease.active(900_000))
        assertEquals(150_000L, lease.background(900_000))
        assertTrue(lease.active(1_049_999))
        assertFalse(lease.active(1_050_000))
    }

    @Test fun repeatedForegroundReturnsPauseRatherThanReplenishTheBudget() {
        val lease = BackgroundResponseLease(150_000)
        assertEquals(150_000L, lease.background(0))
        assertTrue(lease.foreground(60_000))
        assertTrue(lease.active(960_000))
        assertEquals(90_000L, lease.background(960_000))
        assertTrue(lease.foreground(1_000_000))
        assertEquals(50_000L, lease.background(2_000_000))
        assertTrue(lease.active(2_049_999))
        assertFalse(lease.active(2_050_000))
    }

    @Test fun returnAtAnElapsedDeadlineCannotReviveADelayedExpiryCallback() {
        val lease = BackgroundResponseLease(150_000)
        lease.background(100)
        assertFalse(lease.foreground(150_100))
        assertFalse(lease.active(150_101))
        assertNull(lease.background(200_000))
    }

    @Test fun stoppingOneResponseDoesNotShareOrResetAnotherResponsesBudget() {
        val older = BackgroundResponseLease(150_000)
        older.background(0)
        older.foreground(100_000)
        val newer = BackgroundResponseLease(150_000)
        assertEquals(50_000L, older.background(200_000))
        assertEquals(150_000L, newer.background(200_000))
        older.revoke()
        assertFalse(older.foreground(200_001))
        assertTrue(newer.active(349_999))
        assertFalse(newer.active(350_000))
    }
}
