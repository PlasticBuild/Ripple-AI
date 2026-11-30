package com.plasticbuild.ripple.maps

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.maps.MapView
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import com.plasticbuild.ripple.maps.MapLifecycleTestHarness.Companion.atSelectedPlace
import com.plasticbuild.ripple.maps.MapLifecycleTestHarness.Companion.load
import com.plasticbuild.ripple.maps.MapLifecycleTestHarness.Companion.map
import com.plasticbuild.ripple.maps.MapLifecycleTestHarness.Companion.mapError
import com.plasticbuild.ripple.maps.MapLifecycleTestHarness.Companion.view

/**
 * Separate live-provider diagnostic; never evidence for the deterministic offline tests.
 * mapTilesDiagnostic=true explicitly permits the bundled OpenFreeMap map/glyph/sprite requests
 * for the public synthetic New York coordinate. It does not access GPS or any user's photo/chat.
 */
@RunWith(AndroidJUnit4::class)
class RippleMapTilesDiagnosticTest {
    @Test fun liveTilesReportPendingUntilTheSelectedAreaIsRendered() {
        assumeTrue("Live map providers require separate explicit opt-in",
            InstrumentationRegistry.getArguments().getString("mapTilesDiagnostic") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as Application
        val started = SystemClock.elapsedRealtime()
        val report = JSONObject().put("schema", 2).put("status", "running")
            .put("networkDependent", true).put("syntheticCoordinateOnly", true)
            .put("maxWaitMillis", 60_000)
            .put("appVersionCode", app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode)
            .put("limitations", "MapLibre fully-rendered callbacks, not screenshot quality or provider availability. Cache is not cleared. No tile-speed guarantee.")
        val rows = JSONArray()
        val partial = AtomicInteger(); val full = AtomicInteger()
        val selectedFullyRendered = AtomicBoolean()
        val badPendingState = AtomicBoolean()
        val attached = AtomicInteger(); val detached = AtomicInteger()
        val createdWithoutMap = AtomicInteger()
        // Main-thread owned, one registration per Activity. Keep the exact native view/listener for removal.
        val listeners = linkedMapOf<RippleMapActivity, Pair<MapView, MapView.OnDidFinishRenderingMapListener>>()
        fun attach(activity: Activity) {
            if (activity !is RippleMapActivity || activity in listeners) return
            val nativeView = view(activity) ?: return
            val listener = MapView.OnDidFinishRenderingMapListener { fully ->
                if (activity.isDestroyed || activity.isFinishing ||
                    !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                    return@OnDidFinishRenderingMapListener
                if (fully) full.incrementAndGet() else partial.incrementAndGet()
                val state = load(activity)
                if (state.styleReady && !fully && !state.pending) badPendingState.set(true)
                val camera = map(activity)?.cameraPosition
                val atDestination = camera != null && atSelectedPlace(camera)
                if (fully && atDestination && state.styleReady && !state.pending) selectedFullyRendered.set(true)
                if (rows.length() < 120) rows.put(JSONObject()
                    .put("elapsedMillis", SystemClock.elapsedRealtime() - started)
                    .put("fully", fully).put("styleReady", state.styleReady)
                    .put("statusPending", state.pending).put("atSelectedPlace", atDestination))
            }
            nativeView.addOnDidFinishRenderingMapListener(listener)
            listeners[activity] = nativeView to listener
            attached.incrementAndGet()
        }
        fun detach(activity: Activity) {
            if (activity !is RippleMapActivity) return
            val registration = listeners.remove(activity) ?: return
            registration.first.removeOnDidFinishRenderingMapListener(registration.second)
            detached.incrementAndGet()
        }
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                // Framework calls this inside super.onCreate, before Ripple creates its MapView.
                if (activity is RippleMapActivity && view(activity) == null) createdWithoutMap.incrementAndGet()
            }
            override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) { attach(activity) }
            override fun onActivityStarted(activity: Activity) { attach(activity) }
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityPreDestroyed(activity: Activity) { detach(activity) }
            override fun onActivityDestroyed(activity: Activity) { detach(activity) }
        }
        fun save() {
            val destination = File(app.filesDir, "validation/map-tiles106.json")
            destination.parentFile?.mkdirs()
            val atomic = AtomicFile(destination)
            val output = atomic.startWrite()
            try { output.write(report.toString(2).toByteArray(Charsets.UTF_8)); atomic.finishWrite(output) }
            catch (failure: Throwable) { atomic.failWrite(output); throw failure }
        }
        save()
        try {
            app.registerActivityLifecycleCallbacks(callbacks)
            MapLifecycleTestHarness(localStyle = false).use { fixture ->
                fixture.launch()
                try {
                    fixture.onActivity { host ->
                        assertTrue("Live render listener must be registered before awaiting provider results", attached.get() > 0)
                        val currentMapView = view(host)
                        assertNotNull("Current native map view must exist", currentMapView)
                        assertSame("Listener must belong to the current native map", currentMapView, listeners[host]?.first)
                    }
                    fixture.awaitCentered()
                    fixture.await("live selected-area fully-rendered callback", 60_000) { host ->
                        assertNull("Live map error; this does not count as completed rendering", mapError(host))
                        assertFalse("Partial rendering must not hide the status", badPendingState.get())
                        selectedFullyRendered.get() && !load(host).pending
                    }
                    assertTrue(full.get() > 0)
                    report.put("status", "complete").put("selectedAreaFullyRendered", true)
                } finally {
                    // Capture the native state while the Activity still exists, also on timeout/failure.
                    runCatching { fixture.onActivity { host ->
                        val state = load(host)
                        val camera = map(host)?.cameraPosition
                        report.put("finalNativeState", JSONObject().put("styleReady", state.styleReady)
                            .put("detailsPending", state.detailsPending).put("statusPending", state.pending)
                            .put("listenerAttachedToCurrentMap", listeners[host]?.first === view(host))
                            .put("mapError", mapError(host) ?: JSONObject.NULL)
                            .put("atSelectedPlace", camera != null && atSelectedPlace(camera))
                            .put("latitude", camera?.target?.latitude).put("longitude", camera?.target?.longitude)
                            .put("zoom", camera?.zoom))
                    } }.onFailure { report.put("finalNativeStateError", it.javaClass.simpleName) }
                }
            }
        } catch (failure: Throwable) {
            report.put("status", "failed_or_incomplete").put("failureClass", failure.javaClass.simpleName)
            throw failure
        } finally {
            instrumentation.runOnMainSync {
                app.unregisterActivityLifecycleCallbacks(callbacks)
                listeners.keys.toList().forEach { detach(it) }
                report.put("listenerRegistrations", attached.get()).put("listenerRemovals", detached.get())
                    .put("createdCallbacksBeforeMapView", createdWithoutMap.get())
                    .put("listenersRemaining", listeners.size)
                report.put("partialRenderCallbacks", partial.get()).put("fullRenderCallbacks", full.get())
                    .put("partialStateMismatch", badPendingState.get()).put("observations", rows)
                    .put("elapsedMillis", SystemClock.elapsedRealtime() - started)
            }
            save()
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "MAP_TILES_DIAGNOSTIC ${report.optString("status")} attached=${attached.get()} removed=${detached.get()} partial=${partial.get()} full=${full.get()}\n")
            })
        }
    }
}
