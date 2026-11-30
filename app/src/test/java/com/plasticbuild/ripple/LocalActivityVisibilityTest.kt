package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LocalActivityVisibilityTest {
    @Test fun pauseHandoffBelongsOnlyToTheExactLastStartedHost() {
        val visibility = LocalActivityVisibility()
        val first = Any(); val second = Any()
        assertFalse(visibility.only(first))
        visibility.start(first)
        assertTrue(visibility.only(first)); assertFalse(visibility.only(second))
        visibility.start(second)
        assertFalse(visibility.only(first)); assertFalse(visibility.only(second))
        assertFalse(visibility.stop(first, false))
        assertTrue(visibility.only(second))
    }
    @Test fun lateRegistrationCannotSubtractANewerVisibleOverlay() {
        val visibility = LocalActivityVisibility()
        val mainStartedBeforeRegistration = Any()
        val overlay = Any()
        visibility.start(overlay)
        assertFalse(visibility.stop(mainStartedBeforeRegistration, false))
        assertTrue(visibility.stop(overlay, false))
    }
    @Test fun appExitStillWorksWhenInitializationHappenedAfterStart() {
        assertTrue(LocalActivityVisibility().stop(Any(), false))
    }
    @Test fun rotationAndOverlappingHostsDoNotCancelLiveWork() {
        val visibility = LocalActivityVisibility()
        val old = Any(); val replacement = Any(); val overlay = Any()
        visibility.start(old)
        assertFalse(visibility.stop(old, true))
        visibility.start(replacement)
        visibility.start(overlay)
        assertFalse(visibility.stop(replacement, false))
        assertTrue(visibility.stop(overlay, false))
    }
}
