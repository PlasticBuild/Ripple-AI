package com.plasticbuild.ripple.maps

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** Synthetic fixture only. Best-effort evidence never replaces the original test failure. */
internal object MapLifecycleFailureCapture {
    fun record(fixture: MapLifecycleTestHarness, failure: Throwable) {
        val report = JSONObject().put("schema", 1)
            .put("test", "settledUserPanAndZoomRemainAtTheUsersCameraAfterRotation")
            .put("captured_at", System.currentTimeMillis())
            .put("failure_type", failure.javaClass.name)
            .put("failure_message", failure.message.orEmpty().take(1_000))
            .put("synthetic_place", "40.7128,-74.0060")
            .put("network_sources", 0)
        try {
            report.put("native", nativeState())
            val automation = fixture.instrumentation.uiAutomation
            val root = automation.rootInActiveWindow
            var ownWindow = false
            if (root == null) report.put("window_error", "No active accessibility root")
            else try {
                ownWindow = root.packageName?.toString() == fixture.app.packageName
                report.put("active_package", root.packageName?.toString())
                report.put("active_window_id", root.windowId)
                if (ownWindow) report.put("hierarchy", hierarchy(root))
                else report.put("hierarchy_skipped", "Active window is outside the synthetic test app")
            } finally { root.recycle() }

            val directory = File(fixture.app.filesDir, "validation").apply { check(isDirectory || mkdirs()) }
            val screenshot = File(directory, "map-lifecycle106-settled-failure.png")
            // Never leave an older image looking like evidence for this failure.
            check(!screenshot.exists() || screenshot.delete())
            if (ownWindow && report.getJSONObject("native").optBoolean("resumed_map")) {
                try { saveScreenshot(fixture, screenshot, report) }
                catch (captureFailure: Throwable) {
                    screenshot.delete()
                    report.put("screenshot_error", captureFailure.javaClass.simpleName + ": " + captureFailure.message.orEmpty().take(300))
                }
            } else report.put("screenshot_skipped", "Synthetic map is not the resumed active app window")
            val output = File(directory, "map-lifecycle106-settled-failure.json")
            val bytes = report.toString(2).toByteArray(Charsets.UTF_8)
            check(bytes.size <= 512 * 1024) { "Diagnostic exceeded bounded report size" }
            output.writeBytes(bytes)
            fixture.instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "MAP_FAILURE_CAPTURE files/validation/${output.name} screenshot=${screenshot.isFile}\n")
            })
        } catch (captureFailure: Throwable) {
            failure.addSuppressed(captureFailure)
            fixture.instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "MAP_FAILURE_CAPTURE incomplete=${captureFailure.javaClass.simpleName}\n")
            })
        }
    }

    private fun nativeState(): JSONObject {
        val result = AtomicReference<JSONObject>()
        val finished = CountDownLatch(1)
        val handler = Handler(Looper.getMainLooper())
        val read = Runnable {
            try {
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                val resumed = monitor.getActivitiesInStage(Stage.RESUMED).filterIsInstance<RippleMapActivity>()
                val host = resumed.firstOrNull()
                val row = JSONObject().put("resumed_map", host != null).put("resumed_map_count", resumed.size)
                if (host != null) {
                    row.put("activity", host.javaClass.name).put("has_window_focus", host.hasWindowFocus())
                        .put("orientation", host.resources.configuration.orientation)
                        .put("font_scale", host.resources.configuration.fontScale.toDouble())
                        .put("density", host.resources.displayMetrics.density.toDouble())
                        .put("pending_center", MapLifecycleTestHarness.intent(host).pending)
                        .put("style_ready", MapLifecycleTestHarness.load(host).styleReady)
                        .put("details_pending", MapLifecycleTestHarness.load(host).detailsPending)
                        .put("map_error", MapLifecycleTestHarness.mapError(host) ?: JSONObject.NULL)
                    MapLifecycleTestHarness.view(host)?.let { view ->
                        val bounds = Rect()
                        row.put("map_view", JSONObject().put("globally_visible", view.getGlobalVisibleRect(bounds))
                            .put("bounds", rect(bounds)).put("width", view.width).put("height", view.height)
                            .put("shown", view.isShown).put("visibility", view.visibility)
                            .put("window_visibility", view.windowVisibility))
                    }
                    MapLifecycleTestHarness.map(host)?.let { map ->
                        val camera = map.cameraPosition
                        row.put("camera", JSONObject().put("latitude", camera.target?.latitude)
                            .put("longitude", camera.target?.longitude).put("zoom", camera.zoom)
                            .put("bearing", camera.bearing).put("tilt", camera.tilt))
                        row.put("gestures", JSONObject().put("zoom", map.uiSettings.isZoomGesturesEnabled)
                            .put("double_tap", map.uiSettings.isDoubleTapGesturesEnabled)
                            .put("quick_zoom", map.uiSettings.isQuickZoomGesturesEnabled)
                            .put("scroll", map.uiSettings.isScrollGesturesEnabled))
                    }
                }
                result.set(row)
            } catch (failure: Throwable) {
                result.set(JSONObject().put("native_error", failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(300)))
            } finally { finished.countDown() }
        }
        handler.post(read)
        if (!finished.await(2, TimeUnit.SECONDS)) {
            handler.removeCallbacks(read)
            return JSONObject().put("native_error", "Main-thread snapshot did not finish within 2 seconds")
        }
        return result.get() ?: JSONObject().put("native_error", "Main-thread snapshot missing")
    }

    private fun hierarchy(root: AccessibilityNodeInfo): JSONObject {
        val nodes = JSONArray()
        val labels = JSONArray()
        val end = SystemClock.elapsedRealtime() + 2_000
        var truncated = false
        fun visit(node: AccessibilityNodeInfo, path: String, depth: Int) {
            if (nodes.length() >= 256 || depth > 20 || SystemClock.elapsedRealtime() >= end) { truncated = true; return }
            val bounds = Rect().also(node::getBoundsInScreen)
            val text = node.text?.toString()?.take(160).orEmpty()
            val description = node.contentDescription?.toString()?.take(160).orEmpty()
            nodes.put(JSONObject().put("path", path).put("class", node.className?.toString()?.take(160))
                .put("text", text).put("description", description).put("bounds", rect(bounds))
                .put("visible", node.isVisibleToUser).put("enabled", node.isEnabled)
                .put("clickable", node.isClickable).put("focusable", node.isFocusable)
                .put("focused", node.isFocused).put("child_count", node.childCount))
            if (node.isVisibleToUser && (text.isNotEmpty() || description.isNotEmpty()) && labels.length() < 128)
                labels.put(JSONObject().put("path", path).put("text", text).put("description", description))
            for (index in 0 until node.childCount.coerceAtMost(256)) {
                if (nodes.length() >= 256 || SystemClock.elapsedRealtime() >= end) { truncated = true; break }
                val child = node.getChild(index) ?: continue
                try { visit(child, "$path/$index", depth + 1) } finally { child.recycle() }
            }
        }
        visit(root, "0", 0)
        return JSONObject().put("nodes", nodes).put("visible_labels", labels).put("truncated", truncated)
    }

    private fun saveScreenshot(fixture: MapLifecycleTestHarness, destination: File, report: JSONObject) {
        val image = checkNotNull(fixture.instrumentation.uiAutomation.takeScreenshot()) { "UiAutomation returned no screenshot" }
        var smaller: Bitmap? = null
        try {
            val scale = (1920.0 / maxOf(image.width, image.height)).coerceAtMost(1.0)
            val selected = if (scale < 1.0) Bitmap.createScaledBitmap(image,
                (image.width * scale).roundToInt().coerceAtLeast(1), (image.height * scale).roundToInt().coerceAtLeast(1), true)
                .also { smaller = it } else image
            destination.outputStream().use { file ->
                val bounded = object : OutputStream() {
                    private var written = 0L
                    override fun write(value: Int) { reserve(1); file.write(value) }
                    override fun write(bytes: ByteArray, offset: Int, length: Int) { reserve(length); file.write(bytes, offset, length) }
                    private fun reserve(count: Int) { check(written + count <= 8L * 1024 * 1024); written += count }
                }
                check(selected.compress(Bitmap.CompressFormat.PNG, 100, bounded))
            }
            report.put("screenshot", JSONObject().put("file", destination.name).put("original_width", image.width)
                .put("original_height", image.height).put("width", selected.width).put("height", selected.height))
        } finally { smaller?.recycle(); image.recycle() }
    }

    private fun rect(value: Rect): JSONArray = JSONArray(listOf(value.left, value.top, value.right, value.bottom))
}
