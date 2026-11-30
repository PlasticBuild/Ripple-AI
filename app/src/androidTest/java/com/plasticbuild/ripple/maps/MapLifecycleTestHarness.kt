package com.plasticbuild.ripple.maps

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.runtime.State
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Test-only cache injection. It never changes the bundled style or any persisted setting. */
internal class MapLifecycleTestHarness(private val localStyle: Boolean, holdStyle: Boolean = false) : Closeable {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val app = instrumentation.targetContext.applicationContext as Application
    private val prefs = app.getSharedPreferences("circle_custom", 0)
    private val preferencesBefore = prefs.all.toMap()
    private val cacheField = RippleMapStyle::class.java.getDeclaredField("cache").apply { isAccessible = true }
    private var originalCache: Any? = null
    private var installedCache: RippleMapStyleCache? = null
    private val releaseStyle = CountDownLatch(if (holdStyle) 1 else 0)
    val styleReadStarted = CountDownLatch(1)
    var scenario: ActivityScenario<RippleMapActivity>? = null
        private set
    var firstActivity: RippleMapActivity? = null
        private set

    init {
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            val existing = listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)
                .flatMap { monitor.getActivitiesInStage(it) }.distinct()
            check(existing.isEmpty()) { "Exclusive diagnostic: close existing app Activities first; do not replace a user's map/chat" }
        }
        if (localStyle) synchronized(RippleMapStyle) {
            originalCache = cacheField.get(RippleMapStyle)
            installedCache = RippleMapStyleCache {
                styleReadStarted.countDown()
                check(releaseStyle.await(20, TimeUnit.SECONDS)) { "Synthetic style gate was not released" }
                LOCAL_STYLE
            }
            cacheField.set(RippleMapStyle, installedCache)
        }
    }

    fun launch() {
        scenario = ActivityScenario.launch(RippleMapActivity.intent(app, SYNTHETIC_PLACE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        scenario!!.onActivity { firstActivity = it }
    }

    fun release() = releaseStyle.countDown()
    fun onActivity(block: (RippleMapActivity) -> Unit) = requireNotNull(scenario).onActivity { block(it) }

    fun await(description: String, timeoutMs: Long = 15_000, condition: (RippleMapActivity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        do {
            var done = false
            onActivity { host -> done = condition(host) }
            if (done) return
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < end)
        fail("Timed out: $description (not passing lifecycle evidence)")
    }

    fun awaitMap() = await("native map exists") { map(it) != null }
    fun awaitCentered() = await("selected coordinate reached and intent completed") { host ->
        assertNull("Native map must not report an error", mapError(host))
        val camera = map(host)?.cameraPosition
        camera != null && !intent(host).pending && atSelectedPlace(camera)
    }

    fun requestOtherOrientation(host: RippleMapActivity): Int {
        val next = if (host.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        host.requestedOrientation = next
        return next
    }

    fun awaitRecreated(old: RippleMapActivity) = await("orientation recreated the Activity") { it !== old }

    fun stableCamera(): CameraPosition {
        var last: CameraPosition? = null
        var sameSince = SystemClock.elapsedRealtime()
        var settled: CameraPosition? = null
        await("camera settles", 10_000) {
            val current = map(it)?.cameraPosition ?: return@await false
            if (last != current) { last = current; sameSince = SystemClock.elapsedRealtime() }
            if (SystemClock.elapsedRealtime() - sameSince >= 350) settled = current
            settled != null
        }
        return requireNotNull(settled)
    }

    fun swipeMap() {
        val rect = mapBounds()
        val x = rect.left + rect.width() * .40f
        val y = rect.top + rect.height() * .50f
        val endX = rect.left + rect.width() * .68f
        val start = SystemClock.uptimeMillis()
        pointer(start, MotionEvent.ACTION_DOWN, x, y)
        for (step in 1..16) {
            SystemClock.sleep(30)
            pointer(start, MotionEvent.ACTION_MOVE, x + (endX - x) * step / 16, y)
        }
        pointer(start, MotionEvent.ACTION_UP, endX, y)
    }

    /** Tap the real visible zoom control; do not bypass its camera-intent override with a map API call. */
    fun zoomInUsingVisibleControl() {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        var bounds: Rect? = null
        while (bounds == null && SystemClock.elapsedRealtime() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root != null) try {
                if (root.packageName?.toString() == app.packageName) {
                    // Compose virtual children are present in the tree even when the platform text query misses them.
                    val candidates = linkedSetOf<Rect>()
                    var visited = 0
                    var truncated = false
                    fun visit(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int, parentTarget: Rect?) {
                        if (visited >= 256 || depth > 20 || SystemClock.elapsedRealtime() >= deadline) {
                            truncated = true; return
                        }
                        visited++
                        val target = if (node.isClickable && node.isEnabled && node.isVisibleToUser)
                            Rect().also(node::getBoundsInScreen) else parentTarget
                        if (node.text?.toString() == "+" && node.isVisibleToUser && node.isEnabled && target != null)
                            candidates += Rect(target)
                        val childCount = node.childCount
                        if (childCount > 256) truncated = true
                        for (index in 0 until childCount.coerceAtMost(256)) {
                            if (visited >= 256 || SystemClock.elapsedRealtime() >= deadline) { truncated = true; break }
                            val child = node.getChild(index) ?: continue
                            try { visit(child, depth + 1, target) } finally { child.recycle() }
                        }
                    }
                    visit(root, 0, null)
                    check(!truncated) { "Zoom-control tree lookup exceeded its bounded inspection" }
                    check(candidates.size <= 1) { "Visible zoom-in control must be unambiguous" }
                    bounds = candidates.singleOrNull()
                }
            } finally { root.recycle() }
            if (bounds == null) SystemClock.sleep(25)
        }
        val target = requireNotNull(bounds) { "Visible enabled zoom-in control did not appear" }
        check(!target.isEmpty && mapBounds().contains(target.centerX(), target.centerY())) {
            "Zoom control must be visible inside the actual map"
        }
        val start = SystemClock.uptimeMillis()
        pointer(start, MotionEvent.ACTION_DOWN, target.exactCenterX(), target.exactCenterY())
        SystemClock.sleep(50)
        pointer(start, MotionEvent.ACTION_UP, target.exactCenterX(), target.exactCenterY())
    }

    private fun mapBounds(): Rect {
        var result: Rect? = null
        onActivity { host ->
            result = Rect().also { rect -> check(requireNotNull(view(host)).getGlobalVisibleRect(rect)) }
        }
        return requireNotNull(result).also { check(it.width() > 150 && it.height() > 150) }
    }

    private fun pointer(downTime: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "Synthetic map gesture rejected" }
        } finally { event.recycle() }
    }

    override fun close() {
        release()
        try { scenario?.close() }
        finally {
            scenario = null; firstActivity = null
            if (localStyle) synchronized(RippleMapStyle) {
                check(cacheField.get(RippleMapStyle) === installedCache) { "Unexpected concurrent style-cache owner" }
                cacheField.set(RippleMapStyle, originalCache)
            }
            assertEquals("Map diagnostic must not change application preferences", preferencesBefore, prefs.all)
        }
    }

    companion object {
        val SYNTHETIC_PLACE = MapPlace(40.7128, -74.0060, "Synthetic lifecycle pin")
        private const val LOCAL_STYLE = """{"version":8,"name":"Offline lifecycle fixture","sources":{},"layers":[{"id":"background","type":"background","paint":{"background-color":"#f0f0f0"}}]}"""

        fun map(host: RippleMapActivity): MapLibreMap? = hostField(host, "map")
        fun view(host: RippleMapActivity): MapView? = hostField(host, "mapView")
        fun intent(host: RippleMapActivity): MapCameraIntent = requireNotNull(hostField(host, "cameraIntent"))
        fun load(host: RippleMapActivity): MapLoadState = requireNotNull(hostField<State<MapLoadState>>(host, "loadState\$delegate")).value
        fun mapError(host: RippleMapActivity): String? = requireNotNull(hostField<State<String?>>(host, "error\$delegate")).value
        fun atSelectedPlace(position: CameraPosition): Boolean =
            kotlin.math.abs(position.target!!.latitude - SYNTHETIC_PLACE.latitude!!) < .00001 &&
                kotlin.math.abs(position.target!!.longitude - SYNTHETIC_PLACE.longitude!!) < .00001 &&
                kotlin.math.abs(position.zoom - 15.0) < .03

        @Suppress("UNCHECKED_CAST")
        private fun <T> hostField(host: RippleMapActivity, name: String): T? =
            RippleMapActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(host) as T?
    }
}
