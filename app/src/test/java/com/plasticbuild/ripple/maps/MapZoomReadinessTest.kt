package com.plasticbuild.ripple.maps

import org.junit.Assert.*
import org.junit.Test

class MapZoomReadinessTest {
    @Test fun earlyZoomTapPreservesSelectedPlaceAcrossRecreation() {
        val original = MapCameraIntent().apply { restore(true) }
        var zoomCalls = 0
        original.userOverride<Any>(null) { zoomCalls++ }
        assertEquals(0, zoomCalls)
        assertTrue("An unavailable camera has not honored a user zoom", original.pending)

        val recreated = MapCameraIntent().apply { restore(original.pending) }
        val ticket = requireNotNull(recreated.begin())
        recreated.completed(ticket)
        assertFalse(recreated.pending)
    }

    @Test fun unavailableOwnerDoesNotCancelAnAlreadyRunningCenter() {
        val intent = MapCameraIntent().apply { request() }
        val running = requireNotNull(intent.begin())
        intent.userOverride<Any>(null) { fail("Missing native owner must not receive an action") }
        assertTrue(intent.pending)
        assertNull("The original center remains in flight", intent.begin())
        intent.completed(running)
        assertFalse("Its original completion is still accepted", intent.pending)
    }

    @Test fun readyCameraReceivesOneActionAfterInvalidatingPriorCenterCallbacks() {
        val intent = MapCameraIntent().apply { request() }
        val old = requireNotNull(intent.begin())
        val camera = Any()
        var zoomCalls = 0
        intent.userOverride(camera) { actual ->
            zoomCalls++
            assertSame(camera, actual)
            assertFalse("Explicit user zoom takes precedence before native callback reentry", intent.pending)
            intent.cancelled(old)
            intent.completed(old)
            assertFalse(intent.pending)
        }
        assertEquals(1, zoomCalls)
        assertNull(intent.begin())

        intent.request()
        val next = requireNotNull(intent.begin())
        intent.completed(old)
        assertTrue("Old native callback must not acknowledge a newer selection", intent.pending)
        intent.completed(next)
        assertFalse(intent.pending)
    }
}
