package com.plasticbuild.ripple.maps

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.maps.MapLibreMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.plasticbuild.ripple.maps.MapLifecycleTestHarness.Companion.atSelectedPlace
import com.plasticbuild.ripple.maps.MapLifecycleTestHarness.Companion.intent
import com.plasticbuild.ripple.maps.MapLifecycleTestHarness.Companion.map

/**
 * Real Activity/MapLibre lifecycle with a local background-only style, no network sources.
 * Opt in with mapLifecycleLocal=true on an exclusive, unlocked phone emulator supporting rotation.
 * Needs the debug native MapLibre ABI. No model, GPS, snapshot, account or app preference is used.
 */
@RunWith(AndroidJUnit4::class)
class RippleMapLifecycleInstrumentedTest {
    @Test fun rotationBeforeStyleCompletionRetainsTheInitialSharedDestination() {
        requireOptIn()
        MapLifecycleTestHarness(localStyle = true, holdStyle = true).use { fixture ->
            fixture.launch()
            assertTrue("Controlled style preparation must start", fixture.styleReadStarted.await(8, TimeUnit.SECONDS))
            val old = requireNotNull(fixture.firstActivity)
            fixture.onActivity {
                assertTrue("Intent must exist before native style completion", intent(it).pending)
                fixture.requestOtherOrientation(it)
            }
            fixture.awaitRecreated(old)
            fixture.onActivity { assertTrue("Recreated owner must retain the destination", intent(it).pending) }
            fixture.release()
            fixture.awaitCentered()
            evidence("before_style", "rotated_before_style_then_centered")
        }
    }

    @Test fun rotationDuringInitialCameraMovementRestartsOnlyTheUnfinishedDestination() {
        requireOptIn()
        MapLifecycleTestHarness(localStyle = true, holdStyle = true).use { fixture ->
            fixture.launch(); fixture.awaitMap()
            val rotated = CountDownLatch(1)
            val old = AtomicReference<RippleMapActivity>()
            val once = AtomicBoolean()
            val observedBeforeDestination = AtomicBoolean()
            fixture.onActivity { host ->
                val renderer = requireNotNull(map(host))
                renderer.addOnCameraMoveStartedListener { reason ->
                    if (reason != MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE && once.compareAndSet(false, true)) {
                        observedBeforeDestination.set(intent(host).pending && !atSelectedPlace(renderer.cameraPosition))
                        old.set(host)
                        fixture.requestOtherOrientation(host)
                        rotated.countDown()
                    }
                }
            }
            fixture.release()
            assertTrue("Initial native camera-start callback must be observed", rotated.await(10, TimeUnit.SECONDS))
            assertTrue("A completed transition cannot stand in for this regression", observedBeforeDestination.get())
            fixture.awaitRecreated(requireNotNull(old.get()))
            fixture.awaitCentered()
            evidence("during_camera", "unfinished_native_transition_observed_then_restored")
        }
    }

    @Test fun settledUserPanAndZoomRemainAtTheUsersCameraAfterRotation() {
        requireOptIn()
        MapLifecycleTestHarness(localStyle = true).use { fixture ->
            try {
                fixture.launch(); fixture.awaitCentered()
                val gestures = java.util.concurrent.atomic.AtomicInteger()
                fixture.onActivity { host -> requireNotNull(map(host)).addOnCameraMoveStartedListener { reason ->
                    if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) gestures.incrementAndGet()
                } }
                val initial = fixture.stableCamera()
                fixture.swipeMap()
                fixture.await("actual user pan received") { gestures.get() > 0 }
                val panned = fixture.stableCamera()
                assertTrue("Synthetic pan must change the native camera", panned.target != initial.target)
                fixture.zoomInUsingVisibleControl()
                fixture.await("visible zoom-in control changes the native camera") { (map(it)?.cameraPosition?.zoom ?: 0.0) > panned.zoom + .25 }
                val expected = fixture.stableCamera()
                var old: RippleMapActivity? = null
                fixture.onActivity {
                    assertFalse("User camera has no pending forced recenter", intent(it).pending)
                    old = it; fixture.requestOtherOrientation(it)
                }
                fixture.awaitRecreated(requireNotNull(old))
                fixture.await("restored style ready") { MapLifecycleTestHarness.load(it).styleReady }
                val actual = fixture.stableCamera()
                assertEquals(expected.target!!.latitude, actual.target!!.latitude, .00001)
                assertEquals(expected.target!!.longitude, actual.target!!.longitude, .00001)
                assertEquals(expected.zoom, actual.zoom, .03)
                assertEquals(expected.bearing, actual.bearing, .03)
                assertEquals(expected.tilt, actual.tilt, .03)
                fixture.onActivity { assertFalse(intent(it).pending) }
                evidence("settled_user_camera", "native_pan_and_visible_control_zoom_preserved")
            } catch (failure: Throwable) {
                // Capture while the synthetic map still exists; use{} closes it only after rethrow.
                try { MapLifecycleFailureCapture.record(fixture, failure) }
                catch (captureFailure: Throwable) { failure.addSuppressed(captureFailure) }
                throw failure
            }
        }
    }

    private fun requireOptIn() = assumeTrue("Explicit local native-map diagnostic only",
        InstrumentationRegistry.getArguments().getString("mapLifecycleLocal") == "true")

    private fun evidence(case: String, result: String) = InstrumentationRegistry.getInstrumentation()
        .sendStatus(0, Bundle().apply { putString("stream", "MAP_LIFECYCLE_LOCAL case=$case result=$result network_sources=0\n") })
}
