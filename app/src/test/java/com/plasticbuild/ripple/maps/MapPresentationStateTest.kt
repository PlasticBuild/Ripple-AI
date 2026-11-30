package com.plasticbuild.ripple.maps

import org.junit.Assert.*
import org.junit.Test

class MapPresentationStateTest {
    @Test fun sharedPinIntentSurvivesRotationBeforeNativeMapExists() {
        val original = MapCameraIntent().apply { restore(true) }
        val recreated = MapCameraIntent().apply { restore(original.pending) }
        assertNotNull(recreated.begin())
    }
    @Test fun rotationDuringInitialAnimationRetriesTheIntendedPlace() {
        val original = MapCameraIntent().apply { request() }
        assertNotNull(original.begin())
        val saved = original.pending
        original.pause()
        val recreated = MapCameraIntent().apply { restore(saved) }
        assertTrue(recreated.pending)
        assertNotNull(recreated.begin())
    }
    @Test fun completedCameraDoesNotForceRecenterAfterRotation() {
        val original = MapCameraIntent().apply { request() }
        original.completed(requireNotNull(original.begin()))
        val recreated = MapCameraIntent().apply { restore(original.pending) }
        assertFalse(recreated.pending)
        assertNull(recreated.begin())
    }
    @Test fun userPanOrZoomTakesPrecedenceOverPendingSelection() {
        val state = MapCameraIntent().apply { request() }
        val old = requireNotNull(state.begin())
        state.userOverride()
        state.cancelled(old)
        state.completed(old)
        assertFalse(state.pending)
        assertNull(state.begin())
    }
    @Test fun selectingAnotherPlaceInvalidatesOldCompletion() {
        val state = MapCameraIntent().apply { request() }
        val first = requireNotNull(state.begin())
        state.request()
        val second = requireNotNull(state.begin())
        state.completed(first)
        assertTrue(state.pending)
        state.completed(second)
        assertFalse(state.pending)
    }
    @Test fun cancelledAnimationRemainsPendingWithoutStartingARetryLoop() {
        val state = MapCameraIntent().apply { request() }
        val ticket = requireNotNull(state.begin())
        state.cancelled(ticket)
        assertTrue(state.pending)
        val resumed = requireNotNull(state.begin())
        assertNotEquals(ticket, resumed)
        assertNull("Repeated style/resume notification cannot stack animations", state.begin())
    }
    @Test fun pauseRejectsQueuedCompletionFromOldAttempt() {
        val state = MapCameraIntent().apply { request() }
        val old = requireNotNull(state.begin())
        state.pause()
        state.completed(old)
        assertTrue(state.pending)
        val resumed = requireNotNull(state.begin())
        state.cancelled(old)
        assertNull(state.begin())
        state.completed(resumed)
        assertFalse(state.pending)
    }
    @Test fun normalBrowseLaunchHasNoPlaceToCenter() {
        val state = MapCameraIntent().apply { restore(false) }
        assertNull(state.begin())
    }
    @Test fun styleCompletionDoesNotPretendCityTilesAreRendered() {
        val loaded = MapLoadState().styleLoaded()
        assertTrue(loaded.styleReady)
        assertTrue(loaded.detailsPending)
        assertTrue(loaded.pending)
    }
    @Test fun oldRenderDuringStylePreparationCannotHideStatus() {
        val preparing = MapLoadState()
        assertSame(preparing, preparing.rendered(true))
        assertTrue(preparing.pending)
    }
    @Test fun actualFullRenderHidesStatusAndPartialRenderRestoresIt() {
        val complete = MapLoadState().styleLoaded().rendered(true)
        assertFalse(complete.pending)
        assertTrue(complete.rendered(false).pending)
        assertFalse(complete.rendered(false).rendered(true).pending)
    }
    @Test fun repeatedRenderStateReturnsSameInstanceRatherThanRecomposing() {
        val complete = MapLoadState().styleLoaded().rendered(true)
        assertSame(complete, complete.rendered(true))
        val partial = complete.cameraChanged()
        assertSame(partial, partial.rendered(false))
        assertTrue(partial.pending)
    }
    @Test fun paletteReloadNeedsItsOwnStyleAndRenderedDetails() {
        val complete = MapLoadState().styleLoaded().rendered(true)
        val next = complete.styleLoading()
        assertFalse(next.styleReady)
        assertTrue(next.rendered(true).pending)
        assertTrue(next.styleLoaded().pending)
        assertFalse(next.styleLoaded().rendered(true).pending)
    }
}
