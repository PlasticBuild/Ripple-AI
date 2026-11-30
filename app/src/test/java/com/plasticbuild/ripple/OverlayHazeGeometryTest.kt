package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class OverlayHazeGeometryTest {
    @Test fun portraitReachesSideCentresBeforeTopAndCorners() {
        assertTrue(OverlayHazeGeometry.revealAt(0f, 200f, 240f, 400f, .65f) > 0f)
        assertEquals(0f, OverlayHazeGeometry.revealAt(120f, 0f, 240f, 400f, .65f), 0f)
        assertEquals(0f, OverlayHazeGeometry.revealAt(0f, 0f, 240f, 400f, .95f), 0f)
        assertEquals(1f, OverlayHazeGeometry.revealAt(0f, 0f, 240f, 400f, 1f), 0f)
    }

    @Test fun landscapeReachesNearestEdgeCentresBeforeCorners() {
        assertTrue(OverlayHazeGeometry.revealAt(200f, 0f, 400f, 240f, .65f) > 0f)
        assertEquals(0f, OverlayHazeGeometry.revealAt(0f, 120f, 400f, 240f, .65f), 0f)
        assertEquals(0f, OverlayHazeGeometry.revealAt(400f, 240f, 400f, 240f, .95f), 0f)
    }

    @Test fun everyPointOutsideTheCurrentWaveIsUnrevealed() {
        val width = 360f; val height = 800f
        for (p in listOf(.01f, .2f, .5f, .9f)) for (x in 0..360 step 30) for (y in 0..800 step 40) {
            val distance = kotlin.math.hypot(x - width / 2, y - height / 2)
            if (distance >= OverlayHazeGeometry.radius(width, height, p))
                assertEquals("($x,$y) at $p", 0f, OverlayHazeGeometry.revealAt(x.toFloat(), y.toFloat(), width, height, p), 0f)
        }
    }

    @Test fun edgeRevealHasAFeatherInsideItsBoundary() {
        val radius = OverlayHazeGeometry.radius(400f, 400f, .5f)
        val at = { fraction: Float -> OverlayHazeGeometry.revealAt(200f + radius * fraction, 200f, 400f, 400f, .5f) }
        assertEquals(1f, at(.8f), 0f)
        assertEquals(.5f, at(.94f), .0001f)
        assertEquals(0f, at(1f), 0f)
    }

    @Test fun edgeBandIsThinAndCannotFillTheCentreOnSmallWindows() {
        assertEquals(36f, OverlayHazeGeometry.edgeDepth(400f, 800f, 1f), 0f)
        assertEquals(12f, OverlayHazeGeometry.edgeDepth(100f, 200f, 3f), 0f)
        assertTrue(OverlayHazeGeometry.edgeDepth(8f, 8f, 3f) < 4f)
        assertEquals(0f, OverlayHazeGeometry.edgeDepth(0f, 800f, 1f), 0f)
    }

    @Test fun invalidGeometryCannotCreateAnUnboundedRadius() {
        assertEquals(0f, OverlayHazeGeometry.radius(Float.NaN, 400f, .5f), 0f)
        assertEquals(0f, OverlayHazeGeometry.radius(400f, Float.POSITIVE_INFINITY, .5f), 0f)
        assertEquals(0f, OverlayHazeGeometry.radius(-1f, 400f, .5f), 0f)
        assertEquals(OverlayHazeGeometry.radius(400f, 400f, 1f), OverlayHazeGeometry.radius(400f, 400f, Float.NaN), 0f)
    }

    @Test fun handoverAndRotationKeepTheSameAbsoluteEntrance() {
        val held = CaptureEffectSession(1_000L)
        val interactive = CaptureEffectSession(held.startUptimeMillis)
        assertEquals(0f, held.progress(1_000L, 900), 0f)
        assertEquals(.5f, interactive.progress(1_450L, 900), 0f)
        assertEquals(1f, interactive.progress(1_900L, 900), 0f)
        assertEquals(1f, CaptureEffectSession(1_000L).progress(20_000L, 900), 0f)
    }

    @Test fun invalidFutureAndAncientTimestampsFinishWithoutReplaying() {
        assertEquals(1f, CaptureEffectSession(0L).progress(500L, 900), 0f)
        assertEquals(1f, CaptureEffectSession(-1L).progress(500L, 900), 0f)
        assertEquals(1f, CaptureEffectSession(501L).progress(500L, 900), 0f)
        assertEquals(1f, CaptureEffectSession(Long.MAX_VALUE).progress(500L, 900), 0f)
        assertEquals(1f, CaptureEffectSession(1L).progress(Long.MAX_VALUE, 900), 0f)
    }

    @Test fun durationBoundsApplyEvenToUntrustedIntentOrPreferenceValues() {
        assertEquals(.5f, CaptureEffectSession(1_000L).progress(1_050L, -1), 0f)
        assertEquals(.5f, CaptureEffectSession(1_000L).progress(3_500L, Int.MAX_VALUE), 0f)
    }

    @Test fun coldUnfocusedOwnerKeepsItsEntranceWhileItsClockIsPaused() {
        val configured = OverlayHazeMotionPolicy.entranceAllowed(true, true, false, 1f)
        assertTrue(configured)
        assertFalse(OverlayHazeMotionPolicy.clockAllowed(configured, false, true))
        assertFalse(OverlayHazeMotionPolicy.clockAllowed(configured, true, false))
        assertEquals(.5f, CaptureEffectSession(1_000L).progress(1_450L, 900), 0f)
        assertTrue(OverlayHazeMotionPolicy.clockAllowed(configured, true, true))
    }

    @Test fun reducedMotionConfigurationDisablesEntranceAndClock() {
        assertFalse(OverlayHazeMotionPolicy.entranceAllowed(false, true, false, 1f))
        assertFalse(OverlayHazeMotionPolicy.entranceAllowed(true, false, false, 1f))
        assertFalse(OverlayHazeMotionPolicy.entranceAllowed(true, true, true, 1f))
        for (scale in listOf(0f, -1f, Float.NaN))
            assertFalse(OverlayHazeMotionPolicy.entranceAllowed(true, true, false, scale))
        assertFalse(OverlayHazeMotionPolicy.clockAllowed(false, true, true))
    }
}
