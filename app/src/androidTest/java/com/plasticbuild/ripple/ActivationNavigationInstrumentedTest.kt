package com.plasticbuild.ripple

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.UiAutomation
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.RippleAccessibilityService
import com.plasticbuild.ripple.OverlayActivity
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.data.OverlayConfig
import com.plasticbuild.ripple.data.OverlayConfigurationManager
import com.plasticbuild.ripple.data.OverlaySegment
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs
import kotlin.math.roundToInt

/** Opt-in synthetic AVD tests of physical button taps and the production activation window.
 * Run each selector in its actual Android navigation mode; the test does not switch modes.
 * No network, AI request or private screen. Accessibility is enabled only for this
 * opted-in synthetic fixture, then its original secure settings are restored.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ActivationNavigationInstrumentedTest {
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val application get() = app.applicationContext as Application
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val original = linkedMapOf<String, Map<String, *>>()
    private val report = JSONObject()
    private var source: ActivityScenario<ComponentActivity>? = null
    private var sourceActivity: ComponentActivity? = null
    private var sourceTaskId: Int? = null
    private var sourceText: TextView? = null
    @Volatile private var sourceResumed = false
    @Volatile private var sourceFocused = false
    @Volatile private var sourcePausedAt = 0L
    @Volatile private var sourceFocusLostAt = 0L
    private var accessibilityEventsObserved = false
    private val navigationEvents = CopyOnWriteArrayList<NavigationEvent>()
    private val trustedLaunchers = setOf("com.google.android.apps.nexuslauncher", "com.android.launcher3")
    private val sourceFrames = JSONArray()
    private val navigationFrames = JSONArray()
    private var heldSourceLines: List<Rect> = emptyList()
    private var overlay: OverlayActivity? = null
    private var overlayDrew = false
    private var prepared = false
    private var accessibilitySaved = false
    private var savedAccessibilityEnabled: String? = null
    private var savedAccessibilityServices: String? = null
    private var observing = false
    private val sourceBack = AtomicInteger()
    private var heldPointer: Triple<Long, Float, Float>? = null
    private var savedGeometry: String? = null
    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, state: Bundle?) {
            if (activity is OverlayActivity) {
                overlay = activity; overlayDrew = false
                activity.window.decorView.viewTreeObserver.addOnDrawListener { overlayDrew = true }
            }
        }
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) { if (activity === sourceActivity) sourceResumed = true }
        override fun onActivityPaused(activity: Activity) {
            if (activity === sourceActivity) { sourcePausedAt = SystemClock.uptimeMillis(); sourceResumed = false }
        }
        override fun onActivityStopped(activity: Activity) { if (activity === sourceActivity) sourceResumed = false }
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            if (overlay === activity) overlay = null
            if (activity === sourceActivity) { sourceResumed = false; sourceFocused = false }
        }
    }

    @Before fun prepareSyntheticFullscreenSource() {
        assumeTrue("Pass -e navigationOverlay true on the leased synthetic AVD",
            InstrumentationRegistry.getArguments().getString("navigationOverlay") == "true")
        // am instrument can kill the previously enabled app/service. Enable the
        // actual framework service from inside this process while UiAutomation
        // keeps other accessibility services running, as in FullUsage's fixture.
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        automation.setOnAccessibilityEventListener { event ->
            if (event.packageName?.toString() in trustedLaunchers) {
                navigationEvents.add(NavigationEvent(event.eventType, event.eventTime, SystemClock.uptimeMillis(),
                    event.packageName.toString(), event.className?.toString().orEmpty(), event.windowId,
                    event.text.joinToString(" ").take(160)))
                while (navigationEvents.size > 128) navigationEvents.removeAt(0)
            }
        }
        accessibilityEventsObserved = true
        savedAccessibilityEnabled = shell("settings get secure accessibility_enabled").trim()
        savedAccessibilityServices = shell("settings get secure enabled_accessibility_services").trim()
        accessibilitySaved = true // Restore even if service binding or later preparation fails.
        // Instrumentation force-stops the enabled service's previous process.
        // Rewriting the same enabled value does not reliably request a fresh
        // binding on newer Android images; make the fixture's transition real.
        shell("settings put secure accessibility_enabled 0")
        shell("settings delete secure enabled_accessibility_services")
        await(5_000, "The synthetic accessibility binding is reset") {
            val enabled = app.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo?.serviceInfo?.let { info -> info.packageName == app.packageName &&
                    info.name == RippleAccessibilityService::class.java.name } == true }
            !enabled && onMain { RippleAccessibilityService.instance == null }
        }
        shell("settings put secure enabled_accessibility_services ${app.packageName}/com.plasticbuild.ripple.RippleAccessibilityService")
        shell("settings put secure accessibility_enabled 1")
        await(10_000, "Ripple accessibility service is connected") {
            onMain { RippleAccessibilityService.instance?.activationManager() != null }
        }
        assumeTrue("Do not replace an existing capture", onMain { !OverlayNavigation.captureOpen && BitmapRepository.getScreenshot() == null })
        listOf("circle_custom", "overlay_prefs", "app_prefs").forEach { original[it] = app.getSharedPreferences(it, 0).all.toMap() }
        prepared = true
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean("snapshot_history_enabled", false)
            .putBoolean("chat_history_saving", false).putBoolean("prepare_other_search_engines", false)
            .putString("processing_preference", "local").putInt("overlay_long_press_delay_ms", 350).commit()
        onMain {
            application.registerActivityLifecycleCallbacks(callbacks); observing = true
            val manager = OverlayConfigurationManager(app)
            manager.saveConfig(OverlayConfig(segments = listOf(manager.newSegment())))
            savedGeometry = app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null)
            RippleAccessibilityService.setSettingsVisible(app, false)
        }
        openSource()
        await(10_000, "Physical activation window is present") { onMain { activationBounds() != null } }
    }

    @After fun restoreTestState() {
        try {
            if (!prepared) return
            try {
                release()
                onMain { RippleAccessibilityService.setSettingsVisible(app, false); overlay?.finish() }
                source?.close(); source = null
            } finally {
                if (observing) onMain { application.unregisterActivityLifecycleCallbacks(callbacks) }
                original.forEach { (name, values) ->
                    val edit = app.getSharedPreferences(name, 0).edit().clear()
                    values.forEach { (key, value) -> putValue(edit, key, value) }
                    assertTrue(edit.commit())
                }
                report.put("selector", testName.methodName)
                File(app.getExternalFilesDir(null), "ripple126-navigation-${testName.methodName}.json").writeText(report.toString(2))
                instrumentation.sendStatus(0, Bundle().apply { putString("stream", "ACTIVATION_NAVIGATION $report\n") })
            }
        } finally {
            if (accessibilityEventsObserved) {
                automation.setOnAccessibilityEventListener(null)
                accessibilityEventsObserved = false
            }
            if (accessibilitySaved) {
                listOf("enabled_accessibility_services" to savedAccessibilityServices,
                    "accessibility_enabled" to savedAccessibilityEnabled).forEach { (key, value) ->
                    if (value == null || value == "null") shell("settings delete secure $key")
                    else shell("settings put secure $key '${value.replace("'", "'\\''")}'")
                }
                accessibilitySaved = false
            }
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.bufferedReader().readText() }

    @Test fun buttonNavigationKeepsPhysicalHomeBackRecentsResponsiveAndHoldOpensBeforeRelease() {
        val strip = onMain { fullButtonInsets() }
        assertTrue("Run this selector with actual button navigation; tappable navigation must be nonzero", strip.bottom > 0 || strip.left > 0 || strip.right > 0)
        report.put("mode", "buttons").put("tappableNavigation", strip.toString())
        val home = nativeButton("home")
        val back = nativeButton("back")
        val recents = nativeButton("recent_apps")
        val bounds = awaitBounds { !it.intersects(home.left, home.top, home.right, home.bottom) }
        listOf(home, back, recents).forEach { assertFalse("Native navigation button must not intersect activation: $it vs $bounds", Rect.intersects(it, bounds)) }
        verifyNativeNavigationFrame("before-back", home, back, recents)
        val backAt = SystemClock.uptimeMillis()
        tap(back)
        await(2_000, "Physical native Back reaches fullscreen source") { sourceBack.get() == 1 }
        report.put("nativeBackMs", SystemClock.uptimeMillis() - backAt)
        verifySourceFrame("before-home")
        val currentHome = nativeButton("home")
        assertFalse(Rect.intersects(currentHome, awaitBounds { !Rect.intersects(it, currentHome) }))
        verifyNativeNavigationFrame("before-home", currentHome, nativeButton("back"), nativeButton("recent_apps"))
        val homeAt = SystemClock.uptimeMillis()
        tap(currentHome)
        await(2_000, "Physical native Home leaves fullscreen source") { foregroundPackage() != app.packageName }
        report.put("nativeHomeMs", SystemClock.uptimeMillis() - homeAt)
        assertFalse(onMain { OverlayNavigation.captureOpen })
        openSource()
        val currentRecents = nativeButton("recent_apps")
        val currentBounds = awaitBounds { !Rect.intersects(it, currentRecents) }
        assertFalse(Rect.intersects(currentRecents, currentBounds))
        verifyNativeNavigationFrame("before-recents", nativeButton("home"), nativeButton("back"), currentRecents)
        assertTrue("Original source must have window focus before the physical Recents tap", sourceFocused)
        val recentsAt = SystemClock.uptimeMillis()
        report.put("nativeRecentsSelectedBounds", currentRecents.toShortString())
            .put("nativeRecentsTapX", currentRecents.exactCenterX()).put("nativeRecentsTapY", currentRecents.exactCenterY())
            .put("nativeRecentsTapStartedAtUptimeMs", recentsAt).put("nativeRecentsResponseDeadlineMs", 2_000)
            .put("nativeRecentsSourceFocusedBeforeTap", sourceFocused).put("nativeRecentsSourceResumedBeforeTap", sourceResumed)
        tap(currentRecents)
        report.put("nativeRecentsInjectionMs", SystemClock.uptimeMillis() - recentsAt)
        // Overview can leave the source resumed. Its window focus loss and the
        // independently observed launcher Overview establish the response;
        // callback/event timestamps avoid relying on ActivityScenario UI idle.
        try {
            await(2_000, "Physical native Recents removes the original source window focus") {
                !sourceFocused && sourceFocusLostAt in recentsAt..(recentsAt + 2_000)
            }
        } finally {
            report.put("nativeRecentsSourcePausedMs", sourcePausedAt - recentsAt)
                .put("nativeRecentsSourceFocusLostMs", sourceFocusLostAt - recentsAt)
                .put("nativeRecentsSourceResumedAfterTap", sourceResumed).put("nativeRecentsSourceFocusedAfterTap", sourceFocused)
                .put("nativeRecentsEvents", navigationEventReport(recentsAt))
        }
        val overview = awaitActualOverview(recentsAt)
        report.put("nativeRecentsMs", maxOf(sourceFocusLostAt, overview.getLong("transitionEventTime")) - recentsAt)
        openSource()
        heldCaptureAndReturn(expectPreview = false)
        assertEquals("Runtime adjustment must not rewrite saved overlay placement", savedGeometry,
            app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
        report.put("savedGeometryPreserved", true).put("passed", true)
    }

    @Test fun gestureNavigationKeepsPhysicalBottomAndShowsHeldCaptureBeforeReleaseThenReturnsFullscreenSource() {
        val strip = onMain { fullButtonInsets() }
        assertEquals("Run this selector with actual gesture navigation", android.graphics.Insets.NONE, strip)
        report.put("mode", "gestures").put("tappableNavigation", strip.toString())
        val metrics = onMain { ActivationDisplays.currentMetrics(app) }
        val bounds = awaitBounds { it.bottom == metrics.heightPixels }
        assertEquals(metrics.heightPixels, bounds.bottom)
        assertEquals(Math.round(60 * metrics.density), bounds.height())
        assertEquals(metrics.widthPixels / 2f, bounds.exactCenterX(), 1f)
        heldCaptureAndReturn(expectPreview = true)
        assertEquals(savedGeometry, app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
        report.put("savedGeometryPreserved", true).put("passed", true)
    }

    @Test fun savedBottomPreviewReachesPhysicalScreenEdgeWhileDefaultTouchAreaProtectsNavigation() {
        val metrics = onMain { ActivationDisplays.currentMetrics(app) }
        val strip = onMain { fullButtonInsets() }
        val segment = saveCustomBottomSegment(coverNavigationButtons = false)
        val expectedTouchBottom = metrics.heightPixels - strip.bottom
        val touch = awaitBounds { it.bottom == expectedTouchBottom }
        assertEquals(segment.height, touch.height())
        assertEquals(metrics.widthPixels / 2f, touch.exactCenterX(), 1f)
        try {
            onMain { RippleAccessibilityService.setSettingsVisible(app, true) }
            var previewBounds: Rect? = null
            await(8_000, "The actual settings preview reaches the physical screen bottom") {
                onMain { previewViews().singleOrNull()?.takeIf(::viewShown)?.let(::screenBounds) }
                    ?.takeIf { it.bottom == metrics.heightPixels && it.width() == segment.width && it.height() == segment.height }
                    ?.also { previewBounds = it } != null
            }
            val preview = onMain { previewViews().single() }
            val params = onMain { preview.layoutParams as WindowManager.LayoutParams }
            assertTrue("The physical-bottom visual preview cannot consume native navigation touches",
                params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
            assertEquals("Preview must leave the live activation window in its native-button-safe position",
                touch, onMain { activationBounds() })
            report.put("mode", if (strip == android.graphics.Insets.NONE) "gestures" else "buttons")
                .put("displayWidthPixels", metrics.widthPixels).put("displayHeightPixels", metrics.heightPixels)
                .put("displayDensityDpi", metrics.densityDpi).put("savedBottomSegment", segment.toString())
                .put("previewBounds", requireNotNull(previewBounds).toShortString())
                .put("previewNotTouchable", true).put("liveTouchBounds", touch.toShortString())
                .put("tappableNavigation", strip.toString())
            screenshot("physical-bottom-settings-preview")
            if (strip.bottom > 0) {
                val home = nativeButton("home")
                assertFalse(Rect.intersects(touch, home))
                val homeAt = SystemClock.uptimeMillis()
                tap(home)
                await(2_000, "Native Home remains responsive under the non-touchable visual preview") {
                    !sourceFocused && sourceFocusLostAt in homeAt..(homeAt + 2_000)
                }
                report.put("nativeHomeUnderPreviewMs", sourceFocusLostAt - homeAt)
                assertFalse(onMain { OverlayNavigation.captureOpen })
                openSource()
            }
        } finally {
            onMain { RippleAccessibilityService.setSettingsVisible(app, false) }
        }
        await(8_000, "Leaving settings removes the physical-bottom preview windows") { onMain { previewViews().isEmpty() } }
        assertEquals(savedGeometry, app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
        report.put("savedGeometryPreserved", true).put("passed", true)
    }

    @Test fun customHomeLongPressRegionShortTapLeavesSourceBeforeHoldThreshold() {
        val strip = onMain { fullButtonInsets() }
        assertTrue("Run this selector with actual three-button bottom navigation", strip.bottom > 0)
        val metrics = onMain { ActivationDisplays.currentMetrics(app) }
        saveCustomBottomSegment(coverNavigationButtons = true)
        val measurements = JSONArray()
        repeat(3) { sample ->
            openSource()
            val home = nativeButton("home")
            val bounds = awaitBounds { it.bottom == metrics.heightPixels && it.contains(home.centerX(), home.centerY()) }
            verifyNativeNavigationFrame("custom-home-$sample", home, nativeButton("back"), nativeButton("recent_apps"))
            val gate = onMain { activationGate() }
            assertFalse(gate.capturedHoldValid)
            val downAt = SystemClock.uptimeMillis()
            pointer(downAt, MotionEvent.ACTION_DOWN, home.exactCenterX(), home.exactCenterY(), synchronous = false)
            SystemClock.sleep(40)
            val releasedAt = SystemClock.uptimeMillis()
            pointer(downAt, MotionEvent.ACTION_UP, home.exactCenterX(), home.exactCenterY(), synchronous = false)
            try {
                await(350, "An ordinary physical Home tap through the custom long-press region must respond before the hold threshold") {
                    !sourceFocused && sourceFocusLostAt in releasedAt..(releasedAt + 350)
                }
            } finally {
                val receivedDownAt = onMain { gate.holdDownUptimeMs }
                measurements.put(JSONObject().put("sample", sample).put("homeBounds", home.toShortString())
                    .put("activationBounds", bounds.toShortString()).put("downAtUptimeMs", downAt)
                    .put("releasedAtUptimeMs", releasedAt).put("sourceFocusLostAtUptimeMs", sourceFocusLostAt)
                    .put("activationReceivedDownAtUptimeMs", receivedDownAt)
                    .put("releaseToFocusLossMs", sourceFocusLostAt - releasedAt).put("deadlineMs", 350)
                    .put("nativeRouteTiming", nativeTapTiming(downAt, releasedAt, sourceFocusLostAt))
                    .put("sourceResumed", sourceResumed).put("sourceFocused", sourceFocused))
                report.put("customHomeTapMeasurements", measurements)
            }
            assertTrue("The actual custom activation window must receive DOWN; a direct native tap cannot stand in for forwarding",
                onMain { gate.holdDownUptimeMs in downAt..sourceFocusLostAt })
            assertFalse("A short Home tap cannot claim a capture hold", onMain { gate.capturedHoldValid })
            measurements.getJSONObject(sample).put("actualHome", awaitActualHome(releasedAt, "custom-home-$sample"))
            SystemClock.sleep(400) // Beyond the configured hold threshold: no late CTS launch is permitted.
            assertFalse(onMain { OverlayNavigation.captureOpen || OverlayActivity.visible })
            assertNull(BitmapRepository.getScreenshot())
        }
        report.put("mode", "buttons").put("coverNavigationButtons", true)
            .put("customHomeTapSamples", measurements.length()).put("holdThresholdMs", 350)
            .put("displayWidthPixels", metrics.widthPixels).put("displayHeightPixels", metrics.heightPixels)
            .put("displayDensityDpi", metrics.densityDpi).put("actualActivationWindowReceivedEachDown", true)
            .put("shortTapsNeverCaptured", true).put("passed", true)
        assertEquals(savedGeometry, app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
    }

    @Test fun customHomeReleaseAfterAndroidLongPressButBeforeConfiguredHoldStillOpensHomeImmediately() {
        val strip = onMain { fullButtonInsets() }
        assertTrue("Run this selector with actual three-button bottom navigation", strip.bottom > 0)
        val metrics = onMain { ActivationDisplays.currentMetrics(app) }
        val androidHoldMs = android.view.ViewConfiguration.getLongPressTimeout()
        assertTrue("The synthetic device's built-in Android long press must occur before the 800ms release", androidHoldMs < 800)
        OverlayLaunchDelay.save(app, 2_000)
        saveCustomBottomSegment(coverNavigationButtons = true)
        val home = nativeButton("home")
        val bounds = awaitBounds { it.bottom == metrics.heightPixels && it.contains(home.centerX(), home.centerY()) }
        verifyNativeNavigationFrame("custom-home-800ms", home, nativeButton("back"), nativeButton("recent_apps"))
        val gate = onMain { activationGate() }
        val downAt = SystemClock.uptimeMillis()
        heldPointer = Triple(downAt, home.exactCenterX(), home.exactCenterY())
        pointer(downAt, MotionEvent.ACTION_DOWN, home.exactCenterX(), home.exactCenterY(), synchronous = false)
        SystemClock.sleep(800)
        assertTrue("Holding past Android's own timer must not leave the original source before Ripple's configured threshold", sourceFocused)
        assertTrue("The custom overlay actually receives the held DOWN", onMain { gate.holdDownUptimeMs >= downAt })
        assertFalse("800ms is below the configured 2000ms capture threshold", onMain { gate.capturedHoldValid || OverlayNavigation.captureOpen || OverlayActivity.visible })
        assertNull(BitmapRepository.getScreenshot())
        val releasedAt = SystemClock.uptimeMillis()
        assertTrue("Fixture must release before the configured hold threshold", releasedAt - downAt < 2_000)
        pointer(downAt, MotionEvent.ACTION_UP, home.exactCenterX(), home.exactCenterY(), synchronous = false)
        heldPointer = null
        try {
            await(350, "Releasing after Android's own timer must still perform native Home before the short-tap deadline") {
                !sourceFocused && sourceFocusLostAt in releasedAt..(releasedAt + 350)
            }
        } finally {
            report.put("mode", "buttons").put("coverNavigationButtons", true)
                .put("displayWidthPixels", metrics.widthPixels).put("displayHeightPixels", metrics.heightPixels)
                .put("displayDensityDpi", metrics.densityDpi).put("homeBounds", home.toShortString())
                .put("activationBounds", bounds.toShortString()).put("androidLongPressTimeoutMs", androidHoldMs)
                .put("configuredHoldThresholdMs", 2_000).put("downAtUptimeMs", downAt)
                .put("activationReceivedDownAtUptimeMs", onMain { gate.holdDownUptimeMs })
                .put("heldDurationBeforeReleaseMs", releasedAt - downAt).put("releasedAtUptimeMs", releasedAt)
                .put("sourceFocusLostAtUptimeMs", sourceFocusLostAt).put("releaseToFocusLossMs", sourceFocusLostAt - releasedAt)
                .put("nativeRouteTiming", nativeTapTiming(downAt, releasedAt, sourceFocusLostAt))
                .put("deadlineMs", 350)
        }
        report.put("actualHome", awaitActualHome(releasedAt, "custom-home-800ms"))
        val lateCheckAt = downAt + 2_100
        if (SystemClock.uptimeMillis() < lateCheckAt) SystemClock.sleep(lateCheckAt - SystemClock.uptimeMillis())
        assertFalse("The released 800ms press cannot produce a late capture", onMain { gate.capturedHoldValid || OverlayNavigation.captureOpen || OverlayActivity.visible })
        assertNull(BitmapRepository.getScreenshot())
        assertEquals(savedGeometry, app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
        report.put("actualActivationWindowReceivedDown", true).put("noLateCapture", true)
            .put("savedGeometryPreserved", true).put("passed", true)
    }

    @Test fun customButtonHomeRegionReachesPhysicalBottomAndHeldCaptureOpensBeforeRelease() {
        val strip = onMain { fullButtonInsets() }
        assertTrue("Run this selector with actual three-button bottom navigation", strip.bottom > 0)
        val metrics = onMain { ActivationDisplays.currentMetrics(app) }
        val segment = saveCustomBottomSegment(coverNavigationButtons = true)
        val home = nativeButton("home")
        val bounds = awaitBounds { it.bottom == metrics.heightPixels && it.contains(home.centerX(), home.centerY()) }
        assertEquals(segment.height, bounds.height())
        report.put("mode", "buttons").put("coverNavigationButtons", true)
            .put("displayWidthPixels", metrics.widthPixels).put("displayHeightPixels", metrics.heightPixels)
            .put("displayDensityDpi", metrics.densityDpi).put("nativeHomeInsideActivation", true)
        heldCaptureAndReturn(expectPreview = true, screenshotPrefix = "custom-home-",
            pressAt = home.exactCenterX() to home.exactCenterY())
        assertEquals(savedGeometry, app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
        report.put("savedGeometryPreserved", true).put("passed", true)
    }

    @Test fun dpHeightAndBottomPlacementSurviveOuterInnerDensityTransitionsWithoutReconnectingService() {
        assertEquals("Display overrides are allowed only on the opted-in synthetic emulator", "1", shell("getprop ro.kernel.qemu").trim())
        val originalSize = shell("wm size")
        val originalDensity = shell("wm density")
        val entryMetrics = onMain { ActivationDisplays.currentMetrics(app) }
        val originalService = onMain { requireNotNull(RippleAccessibilityService.instance) }
        val buttonMode = onMain { fullButtonInsets() != android.graphics.Insets.NONE }
        val transitions = JSONArray()
        report.put("mode", if (buttonMode) "buttons" else "gestures").put("displayTransitions", transitions)
            .put("serviceIdentity", System.identityHashCode(originalService)).put("sourceFixtureReopenedForDisplayChanges", true)
            .put("savedHeightDp", 60).put("physicalSamsungFirmware", false)
        try {
            closeSourceForDisplayTransition()
            changeSyntheticDisplay(1080, 2400, 420)
            val saved = saveCustomBottomSegment(coverNavigationButtons = true)
            assertEquals(60f, saved.heightDp, .001f)
            fun verifyStage(label: String, width: Int, height: Int, densityDpi: Int, expectInner: Boolean, verifyHeldCapture: Boolean = false) {
                var lastObservation: JSONObject? = null
                try {
                    await(10_000, "The original service lays out the exact physical-bottom 60dp target on $label") {
                        onMain {
                            val metrics = ActivationDisplays.currentMetrics(app)
                            val bounds = activationBounds()
                            lastObservation = JSONObject().put("observedAtUptimeMs", SystemClock.uptimeMillis())
                                .put("physicalMetrics", displayMetricSnapshot(metrics))
                                .put("actualActivationBounds", bounds?.toShortString() ?: JSONObject.NULL)
                                .put("sameService", RippleAccessibilityService.instance === originalService)
                            RippleAccessibilityService.instance === originalService && metrics.widthPixels == width &&
                                metrics.heightPixels == height && metrics.densityDpi == densityDpi && bounds != null &&
                                bounds.bottom == height && bounds.height() == (60f * metrics.density).roundToInt()
                        }
                    }
                } catch (failure: Throwable) {
                    // Capture the failed layout before the surrounding finally restores
                    // display overrides. The normal activationBounds report can still
                    // describe a previous successful stage.
                    report.put("geometryFailureLastPoll", lastObservation ?: JSONObject.NULL)
                    runCatching { onMain { geometryFailureSnapshot(label, width, height, densityDpi, originalService) } }
                        .onSuccess { report.put("geometryFailureSnapshot", it) }
                        .onFailure { report.put("geometryFailureSnapshotError", "${it.javaClass.simpleName}: ${it.message}") }
                    throw failure
                }
                val metrics = onMain { ActivationDisplays.currentMetrics(app) }
                val projected = ActivationGeometry.project(saved, width, height, metrics.density)
                val expected = Rect(projected.xOffset, projected.yOffset, projected.xOffset + projected.width, projected.yOffset + projected.height)
                val bounds = awaitBounds { it == expected }
                assertEquals(height, bounds.bottom)
                assertEquals("60dp must remain 60dp after physical size or density changes", 60f, bounds.height() / metrics.density, .5f / metrics.density + .01f)
                assertEquals("The actual editor projection and WindowManager geometry must agree", expected, bounds)
                assertEquals(expectInner, OverlayRules.active(metrics) >= 2)
                assertEquals("Display changes cannot rewrite the saved overlay config", savedGeometry,
                    app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
                assertSame(originalService, onMain { RippleAccessibilityService.instance })
                openSource()
                onMain { RippleAccessibilityService.setSettingsVisible(app, true) }
                await(8_000, "The actual editor preview matches the live physical-bottom geometry on $label") {
                    onMain { previewViews().singleOrNull()?.takeIf(::viewShown)?.let(::screenBounds) == expected }
                }
                val previewFlags = onMain { (previewViews().single().layoutParams as WindowManager.LayoutParams).flags }
                assertTrue(previewFlags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
                screenshot("display-$label")
                onMain { RippleAccessibilityService.setSettingsVisible(app, false) }
                await(8_000, "The transient settings preview is removed before the physical hold") { onMain { previewViews().isEmpty() } }
                if (verifyHeldCapture) heldCaptureAndReturn(expectPreview = true, screenshotPrefix = "display-$label-")
                transitions.put(JSONObject().put("label", label).put("widthPixels", width).put("heightPixels", height)
                    .put("densityDpi", densityDpi).put("activeDisplayProfile", OverlayRules.active(metrics))
                    .put("overlayHeightPixels", bounds.height()).put("heightDp", (bounds.height() / metrics.density).toDouble())
                    .put("touchBounds", bounds.toShortString()).put("editorProjection", expected.toShortString())
                    .put("actualPreviewMatches", true).put("sameService", true).put("savedOverlayConfigUnchanged", true)
                    .put("actualHeldCapturePixelVerified", verifyHeldCapture)
                    .put("sourceActivityIdentity", onMain { System.identityHashCode(sourceActivity) }))
            }
            verifyStage("outer", 1080, 2400, 420, expectInner = false)
            closeSourceForDisplayTransition(); changeSyntheticDisplay(2160, 1920, 420)
            verifyStage("inner", 2160, 1920, 420, expectInner = true, verifyHeldCapture = true)
            closeSourceForDisplayTransition(); changeSyntheticDisplay(2160, 1920, 480)
            verifyStage("inner-density", 2160, 1920, 480, expectInner = true)
            closeSourceForDisplayTransition(); changeSyntheticDisplay(1080, 2400, 420)
            verifyStage("outer-returned", 1080, 2400, 420, expectInner = false)
        } finally {
            onMain { RippleAccessibilityService.setSettingsVisible(app, false) }
            closeSourceForDisplayTransition()
            val size = Regex("Override size:\\s*(\\d+x\\d+)").find(originalSize)?.groupValues?.get(1) ?: "reset"
            val density = Regex("Override density:\\s*(\\d+)").find(originalDensity)?.groupValues?.get(1) ?: "reset"
            shell("wm size $size"); shell("wm density $density")
            await(10_000, "Restore the exact display geometry used when the selector began") {
                onMain { ActivationDisplays.currentMetrics(app) }.let {
                    it.widthPixels == entryMetrics.widthPixels && it.heightPixels == entryMetrics.heightPixels && it.densityDpi == entryMetrics.densityDpi
                }
            }
            assertEquals(originalSize.trim(), shell("wm size").trim())
            assertEquals(originalDensity.trim(), shell("wm density").trim())
            assertSame(originalService, onMain { RippleAccessibilityService.instance })
            report.put("entryDisplayRestored", true)
        }
        report.put("savedGeometryPreserved", true).put("passed", true)
    }

    private fun closeSourceForDisplayTransition() {
        source?.close(); source = null
        sourceActivity = null; sourceTaskId = null; sourceText = null
        sourceResumed = false; sourceFocused = false
    }

    private fun displayMetricSnapshot(metrics: android.util.DisplayMetrics) = JSONObject()
        .put("widthPixels", metrics.widthPixels).put("heightPixels", metrics.heightPixels)
        .put("densityDpi", metrics.densityDpi).put("density", metrics.density.toDouble())

    private fun geometryContextSnapshot(context: android.content.Context): JSONObject {
        val configuration = context.resources.configuration
        val manager = context.getSystemService(WindowManager::class.java)
        return JSONObject().put("class", context.javaClass.name)
            .put("identity", System.identityHashCode(context))
            .put("resourceMetrics", displayMetricSnapshot(context.resources.displayMetrics))
            .put("physicalMetrics", displayMetricSnapshot(ActivationDisplays.currentMetrics(context)))
            .put("configuration", JSONObject().put("widthDp", configuration.screenWidthDp)
                .put("heightDp", configuration.screenHeightDp).put("smallestWidthDp", configuration.smallestScreenWidthDp)
                .put("densityDpi", configuration.densityDpi).put("orientation", configuration.orientation))
            .put("maximumWindowBounds", runCatching { manager.maximumWindowMetrics.bounds.toShortString() }
                .getOrElse { "${it.javaClass.simpleName}: ${it.message}" })
            .put("currentWindowBounds", runCatching { manager.currentWindowMetrics.bounds.toShortString() }
                .getOrElse { "${it.javaClass.simpleName}: ${it.message}" })
    }

    private fun geometryFailureSnapshot(label: String, width: Int, height: Int, densityDpi: Int,
        originalService: RippleAccessibilityService): JSONObject {
        val service = RippleAccessibilityService.instance
        val snapshot = JSONObject().put("stage", label).put("observedAtUptimeMs", SystemClock.uptimeMillis())
            .put("expectedWidthPixels", width).put("expectedHeightPixels", height).put("expectedDensityDpi", densityDpi)
            .put("expectedHeightDp", 60).put("sameService", service === originalService)
            .put("settingsPreview", SettingsSession.preview())
            .put("savedOverlayConfigUnchanged", savedGeometry == app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
            .put("applicationContext", geometryContextSnapshot(app))
        if (service == null) return snapshot
        snapshot.put("serviceContext", geometryContextSnapshot(service))
            .put("overlayContext", geometryContextSnapshot(ActivationDisplays.overlayContext(service)))
        service.activationDisplays()?.let { state ->
            val cached = privateField(state, "metrics") as? android.util.DisplayMetrics
            snapshot.put("activationDisplays", JSONObject()
                .put("cachedMetrics", cached?.let(::displayMetricSnapshot) ?: JSONObject.NULL)
                .put("displayId", privateField(state, "displayId"))
                .put("rotation", privateField(state, "rotation"))
                .put("force", privateField(state, "force"))
                .put("closed", privateField(state, "closed")))
        }
        val views = JSONArray()
        service.activationViews().forEach { view ->
            val location = IntArray(2).also(view::getLocationOnScreen)
            val params = view.layoutParams as? WindowManager.LayoutParams
            val actual = JSONObject().put("identity", System.identityHashCode(view))
                .put("attached", view.isAttachedToWindow).put("shown", view.isShown)
                .put("visibility", view.visibility).put("width", view.width).put("height", view.height)
                .put("measuredWidth", view.measuredWidth).put("measuredHeight", view.measuredHeight)
                .put("bounds", Rect(location[0], location[1], location[0] + view.width, location[1] + view.height).toShortString())
                .put("context", geometryContextSnapshot(view.context))
            params?.let { actual.put("layoutParams", JSONObject().put("width", it.width).put("height", it.height)
                .put("x", it.x).put("y", it.y).put("flags", it.flags).put("gravity", it.gravity)
                .put("fitInsetsTypes", it.fitInsetsTypes).put("cutoutMode", it.layoutInDisplayCutoutMode)) }
            view.display?.let { display ->
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                actual.put("display", JSONObject().put("id", display.displayId).put("rotation", display.rotation)
                    .put("state", display.state).put("physicalMetrics", displayMetricSnapshot(metrics)))
            }
            views.put(actual)
        }
        return snapshot.put("activationViews", views)
    }

    private fun changeSyntheticDisplay(width: Int, height: Int, densityDpi: Int) {
        shell("wm size ${width}x$height"); shell("wm density $densityDpi")
        await(10_000, "Synthetic physical display override is applied") {
            onMain { ActivationDisplays.currentMetrics(app) }.let {
                it.widthPixels == width && it.heightPixels == height && it.densityDpi == densityDpi
            }
        }
    }

    private fun saveCustomBottomSegment(coverNavigationButtons: Boolean): OverlaySegment {
        val homeX = if (coverNavigationButtons && onMain { fullButtonInsets() != android.graphics.Insets.NONE })
            nativeButton("home").centerX() else null
        return onMain {
            val metrics = ActivationDisplays.currentMetrics(app)
            val width = minOf(metrics.widthPixels, (128f * metrics.density).roundToInt())
            val height = minOf(metrics.heightPixels, (60f * metrics.density).roundToInt())
            val x = ((homeX ?: (metrics.widthPixels / 2)) - width / 2).coerceIn(0, metrics.widthPixels - width)
            OverlaySegment(width = width, height = height, xOffset = x,
                yOffset = metrics.heightPixels - height, ruleReferenceWidth = metrics.widthPixels,
                ruleReferenceHeight = metrics.heightPixels, coverNavigationButtons = coverNavigationButtons, heightDp = 60f).also { segment ->
                OverlayConfigurationManager(app).saveConfig(OverlayConfig(segments = listOf(segment)))
                savedGeometry = app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun previewViews(): List<View> {
        val previews = privateField(requireNotNull(RippleAccessibilityService.instance), "activationPreviews") ?: return emptyList()
        return (privateField(previews, "views") as List<View>).toList()
    }

    @Suppress("UNCHECKED_CAST")
    private fun activationGate(): ActivationCaptureGate {
        val service = requireNotNull(RippleAccessibilityService.instance)
        val gates = privateField(service, "activationGates") as Map<View, ActivationCaptureGate>
        return requireNotNull(gates[service.activationViews().single()])
    }

    private fun nativeTapTiming(downAt: Long, releasedAt: Long, focusLostAt: Long): JSONObject = onMain {
        val service = requireNotNull(RippleAccessibilityService.instance)
        val resolver = privateField(service, "nativeNavigation") as ActivationNativeNavigation
        val timing = resolver.recentTimings().lastOrNull { it.downUptimeMs == downAt }
        JSONObject().put("matchingTraceFound", timing != null).apply {
            timing?.let {
                put("downUptimeMs", it.downUptimeMs).put("upEventUptimeMs", it.upEventUptimeMs)
                put("callbackUptimeMs", it.callbackUptimeMs).put("routeStartedUptimeMs", it.routeStartedUptimeMs)
                put("routeFinishedUptimeMs", it.routeFinishedUptimeMs).put("route", it.route)
                put("action", it.action).put("accepted", it.accepted)
                put("upInjectionToEventMs", it.upEventUptimeMs - releasedAt)
                put("upEventToCallbackMs", it.callbackUptimeMs - it.upEventUptimeMs)
                put("callbackToRouteStartMs", it.routeStartedUptimeMs - it.callbackUptimeMs)
                put("nativeRouteCallMs", it.routeFinishedUptimeMs - it.routeStartedUptimeMs)
                put("nativeRouteStartToSourceFocusLossMs", focusLostAt - it.routeStartedUptimeMs)
            }
        }
    }

    private fun screenBounds(view: View): Rect {
        val location = IntArray(2).also(view::getLocationOnScreen)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    @Test fun gestureActivationRestoresAfterRepeatedScreenOffUnlockWithoutReopeningRipple() =
        wakeRestoresHeldActivation(expectPreview = true)

    @Test fun buttonActivationRestoresAfterRepeatedScreenOffUnlockWithoutReopeningRipple() =
        wakeRestoresHeldActivation(expectPreview = false)

    private fun wakeRestoresHeldActivation(expectPreview: Boolean) {
        val strip = onMain { fullButtonInsets() }
        if (expectPreview) assertEquals(android.graphics.Insets.NONE, strip)
        else assertTrue(strip.bottom > 0 || strip.left > 0 || strip.right > 0)
        assertFalse("Use only the opted-in synthetic device without a PIN",
            app.getSystemService(android.app.KeyguardManager::class.java).isKeyguardSecure)
        val originalService = onMain { requireNotNull(RippleAccessibilityService.instance) }
        report.put("mode", if (expectPreview) "gestures" else "buttons")
            .put("noRippleAppReopen", true).put("screenOffUnlockCycles", JSONArray())
        heldCaptureAndReturn(expectPreview, "preflight-")
        report.put("preflightHeldEvidence", heldEvidenceSnapshot())
        try {
            repeat(2) { cycle ->
                val sleepCommandAt = SystemClock.uptimeMillis()
                shell("input keyevent 223") // Physical sleep; not a fabricated broadcast.
                awaitStablePhysicalScreenOff(cycle, sleepCommandAt)
                assertFalse(onMain { OverlayNavigation.captureOpen })
                assertNull(BitmapRepository.getScreenshot())
                val wakeAt = SystemClock.uptimeMillis()
                shell("input keyevent 224")
                shell("wm dismiss-keyguard")
                await(10_000, "Unlock restores activation without reopening Ripple") {
                    ScreenSessionDismissal.captureAllowed(app) && sourceResumed &&
                        onMain { activationBounds() != null }
                }
                val restoreMs = SystemClock.uptimeMillis() - wakeAt
                assertSame("The original accessibility service remains connected", originalService,
                    onMain { RippleAccessibilityService.instance })
                assertSameSource()
                heldCaptureAndReturn(expectPreview, "cycle-$cycle-")
                report.getJSONArray("screenOffUnlockCycles").put(JSONObject()
                    .put("cycle", cycle).put("activationRestoredMs", restoreMs)
                    .put("heldCaptureBeforeReleaseMs", report.getLong("heldCaptureBeforeReleaseMs"))
                    .put("heldEvidence", heldEvidenceSnapshot())
                    .put("heldControlsPixelVerified", true).put("sameSourceRestored", true)
                    .put("sameServiceConnected", true).put("noRippleAppReopen", true))
            }
            assertEquals(savedGeometry, app.getSharedPreferences("overlay_prefs", 0).getString("overlay_config", null))
            report.put("savedGeometryPreserved", true).put("passed", true)
        } finally {
            shell("input keyevent 224")
            shell("wm dismiss-keyguard")
        }
    }

    private fun heldEvidenceSnapshot(): JSONObject = JSONObject().apply {
        listOf("heldPixelEvidence", "downInjectionMs", "heldCaptureBeforeReleaseMs", "heldCapturePainted",
            "heldSourceTextPixelVerified", "heldPointerStillDown", "heldControlsPixelVerified",
            "heldPreviewPainted", "heldPreviewFirstDrawComplete", "heldPreviewEntranceComplete",
            "heldInteractiveFramePainted", "heldInteractiveCloseControlVisible").forEach { key ->
            if (report.has(key)) {
                val value = report.get(key)
                put(key, if (value is JSONObject) JSONObject(value.toString()) else value)
            }
        }
    }

    private fun awaitStablePhysicalScreenOff(cycle: Int, sleepCommandAt: Long) {
        val requiredStableMs = 1_200L
        val evidence = JSONObject().put("cycle", cycle).put("sleepCommandUptimeMs", sleepCommandAt)
            .put("setupBudgetMs", 8_000).put("requiredStableMs", requiredStableMs)
        val observations = report.optJSONArray("screenOffStabilityChecks") ?: JSONArray().also {
            report.put("screenOffStabilityChecks", it)
        }
        observations.put(evidence)
        var firstOffRemovedAt = 0L
        var stableSince = 0L
        var stableResets = 0
        // Android posts an empty sleep transition after 1000ms. Keep this physical
        // sleep setup stable through that signal before waking the same source.
        await(8_000, "Physical screen is off, activation removed, and source paused continuously for 1200ms") {
            var displayState = android.view.Display.STATE_UNKNOWN
            var sourceState: Lifecycle.State? = null
            val activationRemoved = onMain {
                displayState = app.getSystemService(android.hardware.display.DisplayManager::class.java)
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY)?.state ?: android.view.Display.STATE_UNKNOWN
                sourceState = sourceActivity?.takeUnless { it.isDestroyed }?.lifecycle?.currentState
                activationBounds() == null
            }
            val interactive = ScreenSessionDismissal.interactive(app)
            val now = SystemClock.uptimeMillis()
            if (!interactive && activationRemoved && firstOffRemovedAt == 0L) {
                firstOffRemovedAt = now
                evidence.put("firstOffRemovedUptimeMs", now).put("firstOffRemovedMs", now - sleepCommandAt)
            }
            val sourcePaused = !sourceResumed && sourcePausedAt >= sleepCommandAt &&
                (sourceState == Lifecycle.State.STARTED || sourceState == Lifecycle.State.CREATED)
            val offStable = !interactive && displayState == android.view.Display.STATE_OFF &&
                activationRemoved && sourcePaused
            if (offStable) {
                if (stableSince == 0L) stableSince = now
            } else if (stableSince != 0L) {
                stableSince = 0L
                stableResets++
            }
            val stableMs = if (stableSince == 0L) 0L else now - stableSince
            evidence.put("observedUptimeMs", now).put("interactive", interactive)
                .put("displayState", displayState).put("activationRemoved", activationRemoved)
                .put("sourceLifecycle", sourceState?.name ?: "absent")
                .put("sourcePaused", sourcePaused).put("sourcePausedUptimeMs", sourcePausedAt)
                .put("stableSinceUptimeMs", stableSince).put("stableMs", stableMs)
                .put("stableResets", stableResets).put("settled", stableMs >= requiredStableMs)
            stableMs >= requiredStableMs
        }
    }

    private fun heldCaptureAndReturn(expectPreview: Boolean, screenshotPrefix: String = "", pressAt: Pair<Float, Float>? = null) {
        verifySourceFrame("${screenshotPrefix}before-down")
        heldSourceLines = requireNotNull(onMain { sourceTextLineBounds() })
        val bounds = awaitBounds { true }
        val x = pressAt?.first ?: bounds.exactCenterX()
        // The gesture-mode check deliberately holds inside the physical nav band.
        val y = pressAt?.second ?: if (expectPreview) bounds.bottom - 3f else bounds.exactCenterY()
        assertTrue("The physical hold must land inside the actual activation window", bounds.contains(x.roundToInt(), y.roundToInt()))
        val downAt = SystemClock.uptimeMillis()
        heldPointer = Triple(downAt, x, y)
        // A real DOWN is held until release(). Synchronous injection can wait for
        // UI idle and hide callback latency before the timed assertion even starts.
        pointer(downAt, MotionEvent.ACTION_DOWN, x, y, synchronous = false)
        report.put("downInjectionMs", SystemClock.uptimeMillis() - downAt)
        // A completed animator/state callback does not prove its final frame was
        // presented. Inspect the real display pixels, and keep this exact frame
        // for the evidence PNG instead of taking another screenshot afterwards.
        val heldBitmap = awaitHeldControlsScreenshot(expectPreview, downAt)
        val launchMs = SystemClock.uptimeMillis() - downAt
        report.put("heldCaptureBeforeReleaseMs", launchMs).put("heldCapturePainted", true).put("heldSourceTextPixelVerified", true)
            .put("heldPointerStillDown", heldPointer != null).put("heldControlsPixelVerified", true)
        if (expectPreview) report.put("heldPreviewPainted", true).put("heldPreviewFirstDrawComplete", true)
            .put("heldPreviewEntranceComplete", true)
        else report.put("heldInteractiveFramePainted", true).put("heldInteractiveCloseControlVisible", true)
        try {
            if (launchMs > 8_000) failureInventory("Visible capture exceeded 8000ms since the physical DOWN")
            assertTrue("Visible capture must launch within 8000ms of the physical DOWN; actual=${launchMs}ms", launchMs <= 8_000)
            assertNotNull(heldPointer)
            if (expectPreview) {
                assertFalse("Gesture-band Activity must wait behind its visible held preview", onMain { OverlayActivity.visible })
                assertTrue("Original source remains resumed behind the held preview", sourceResumed)
            }
            saveScreenshot("${screenshotPrefix}held", heldBitmap)
        } finally {
            heldBitmap.recycle()
        }
        release()
        val closeEvidence = JSONObject().put("phase", screenshotPrefix).put("physicalCloseTapCount", 0)
        val closeAttempts = report.optJSONArray("captureCloseAttempts") ?: JSONArray().also {
            report.put("captureCloseAttempts", it)
        }
        closeAttempts.put(closeEvidence)
        val closeBounds = awaitInteractiveCloseTarget(closeEvidence, screenshotPrefix)
        closeEvidence.put("beforeTapWindow", interactiveCloseWindowSnapshot())
        tap(closeBounds, closeEvidence)
        await(8_000, "Closing capture restores the same fullscreen source Activity") {
            if (!closeEvidence.has("afterTapWindow")) closeEvidence.put("afterTapWindow", interactiveCloseWindowSnapshot())
            onMain { !OverlayNavigation.captureOpen && !OverlayActivity.visible } && sourceResumed
        }
        assertEquals(0, onMain { BitmapRepository.getScreenshot()?.width ?: 0 })
        assertSameSource()
        verifySourceFrame("${screenshotPrefix}returned")
        report.put("fullscreenSourceReturned", true)
    }

    private fun awaitInteractiveCloseTarget(evidence: JSONObject, screenshotPrefix: String): Rect {
        val started = SystemClock.uptimeMillis()
        val deadline = started + 8_000
        evidence.put("interactiveStartedUptimeMs", started).put("interactiveDeadlineUptimeMs", deadline)
        var previous: HeldControls? = null
        var consecutiveFrames = 0
        var chosen: Rect? = null
        val polls = JSONArray().also { evidence.put("framePolls", it) }
        // onResume and cached accessibility bounds can precede final inset layout.
        // Prove a focused interactive frame, then tap its fresh local Compose target.
        await(8_000, "Interactive capture is focused and paints a stable Close control after release") {
            val poll = JSONObject().put("startedUptimeMs", SystemClock.uptimeMillis())
            polls.put(poll)
            while (polls.length() > 12) polls.remove(0)
            val geometry = heldControlGeometry(expectPreview = false, requireInputReady = true)
            poll.put("window", interactiveCloseWindowSnapshot()).put("geometryAvailable", geometry != null)
            if (geometry == null || geometry.closeBounds == null) {
                previous = null; consecutiveFrames = 0
                return@await false
            }
            poll.put("closeBounds", geometry.closeBounds.toShortString())
                .put("captureStartedUptimeMs", SystemClock.uptimeMillis())
            val bitmap = takeSoftwareScreenshot()
            poll.put("captureFinishedUptimeMs", SystemClock.uptimeMillis()).put("captureAvailable", bitmap != null)
            if (bitmap == null) {
                previous = null; consecutiveFrames = 0
                return@await false
            }
            try {
                val close = inspectGlyph(bitmap, geometry.close, geometry.color)
                val qr = inspectGlyph(bitmap, geometry.qr, geometry.color)
                val fresh = heldControlGeometry(expectPreview = false, requireInputReady = true)
                val stable = fresh == geometry
                poll.put("closePixels", close).put("scanQrPixels", qr)
                    .put("sameActivityAndGeometryAfterCapture", stable)
                if (close.getBoolean("passed") && qr.getBoolean("passed") && stable) {
                    consecutiveFrames = if (previous == fresh) consecutiveFrames + 1 else 1
                    previous = fresh
                } else {
                    previous = null; consecutiveFrames = 0
                }
                poll.put("consecutivePresentedFrames", consecutiveFrames)
                if (consecutiveFrames >= 2 && SystemClock.uptimeMillis() <= deadline) {
                    saveScreenshot("${screenshotPrefix}interactive-before-close", bitmap)
                    val finalGeometry = heldControlGeometry(expectPreview = false, requireInputReady = true)
                    if (finalGeometry == geometry && SystemClock.uptimeMillis() <= deadline) {
                        chosen = Rect(geometry.closeBounds)
                        evidence.put("chosenBounds", requireNotNull(chosen).toShortString())
                            .put("targetSource", "fresh-actual-local-compose-semantics")
                            .put("readyUptimeMs", SystemClock.uptimeMillis())
                            .put("readinessMs", SystemClock.uptimeMillis() - started)
                            .put("consecutivePresentedFrames", consecutiveFrames)
                            .put("closePixels", close).put("scanQrPixels", qr)
                        return@await true
                    }
                    previous = null; consecutiveFrames = 0
                }
                false
            } finally {
                bitmap.recycle()
            }
        }
        return requireNotNull(chosen)
    }

    private fun interactiveCloseWindowSnapshot(): JSONObject = onMain {
        val activity = overlay
        val decor = activity?.window?.decorView
        val service = RippleAccessibilityService.instance
        JSONObject().put("observedUptimeMs", SystemClock.uptimeMillis())
            .put("activityIdentity", activity?.let(System::identityHashCode))
            .put("taskId", activity?.taskId).put("lifecycle", activity?.lifecycle?.currentState?.name)
            .put("visible", OverlayActivity.visible).put("drawn", overlayDrew)
            .put("finishing", activity?.isFinishing).put("destroyed", activity?.isDestroyed)
            .put("decorShown", decor?.let(::viewShown) == true).put("windowFocused", decor?.hasWindowFocus() == true)
            .put("windowToken", decor?.windowToken?.toString())
            .put("windowFlags", activity?.window?.attributes?.flags)
            .put("heldPreviewPresent", service?.let { privateField(it, "heldPreview") != null } ?: false)
            .put("sourceResumed", sourceResumed)
            .put("decorScreenBounds", decor?.let(::screenBounds)?.toShortString())
            .put("insets", JSONObject().apply {
                decor?.rootWindowInsets?.let { insets ->
                    listOf("statusBars" to android.view.WindowInsets.Type.statusBars(),
                        "navigationBars" to android.view.WindowInsets.Type.navigationBars()).forEach { (name, type) ->
                        put(name, JSONObject().put("visible", insets.isVisible(type))
                            .put("current", insets.getInsets(type).toString())
                            .put("ignoringVisibility", insets.getInsetsIgnoringVisibility(type).toString()))
                    }
                }
            })
    }

    private fun openSource() {
        if (source == null) source = ActivityScenario.launch<ComponentActivity>(Intent(app, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)).also { scenario -> scenario.onActivity { activity ->
            sourceActivity = activity
            sourceTaskId = activity.taskId
            sourceResumed = activity.lifecycle.currentState == Lifecycle.State.RESUMED
            sourceFocused = activity.hasWindowFocus()
            activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
                if (activity === sourceActivity) {
                    if (!focused) sourceFocusLostAt = SystemClock.uptimeMillis()
                    sourceFocused = focused
                }
            }
            report.put("sourceTaskId", activity.taskId).put("sourceActivityIdentity", System.identityHashCode(activity))
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            WindowCompat.setDecorFitsSystemWindows(activity.window, false)
            sourceText = TextView(activity).apply {
                text = "SYNTHETIC FULLSCREEN SOURCE\nNative navigation and hold activation"
                textSize = 24f; setTextColor(android.graphics.Color.BLACK); setBackgroundColor(android.graphics.Color.WHITE)
                gravity = android.view.Gravity.CENTER
            }
            activity.setContentView(requireNotNull(sourceText))
            activity.onBackPressedDispatcher.addCallback(activity, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { sourceBack.incrementAndGet() }
            })
        } } else onMain {
            val task = app.getSystemService(ActivityManager::class.java).appTasks
                .singleOrNull { it.taskInfo?.taskId == sourceTaskId }
            checkNotNull(task) { "Original synthetic source task is still present" }.moveToFront()
        }
        await(8_000, "Synthetic fullscreen source resumed") { sourceResumed && sourceFocused && foregroundPackage() == app.packageName }
        assertSameSource()
        verifySourceFrame("source-${sourceFrames.length()}")
    }

    private fun assertSameSource() {
        requireNotNull(source).onActivity { activity ->
            assertSame("Navigation restores the original source Activity object", sourceActivity, activity)
            assertEquals("Navigation restores the original source task", sourceTaskId, activity.taskId)
        }
        report.put("sourceActivityIdentityPreserved", true)
    }

    private fun sourceTextLineBounds(): List<Rect>? {
        val activity = sourceActivity ?: return null
        val text = sourceText ?: return null
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED || !viewShown(text) || !activity.hasWindowFocus() || activity.isFinishing || activity.isDestroyed) return null
        val layout = text.layout ?: return null
        if (layout.lineCount != 2) return null
        val location = IntArray(2).also(text::getLocationOnScreen)
        val left = location[0] + text.compoundPaddingLeft - text.scrollX
        val top = location[1] + text.totalPaddingTop - text.scrollY
        return (0 until layout.lineCount).map { line ->
            Rect(left + layout.getLineLeft(line).roundToInt(), top + layout.getLineTop(line),
                left + layout.getLineRight(line).roundToInt(), top + layout.getLineBottom(line))
        }
    }

    private enum class SourcePixelContext(val minimumBackgroundChannel: Int) {
        RAW_SOURCE(235), TINTED_HELD_CAPTURE(180)
    }

    private fun inspectSourceInk(bitmap: Bitmap, lines: List<Rect>, context: SourcePixelContext): JSONObject {
        val counts = JSONArray()
        val backgrounds = JSONArray()
        val rectangles = JSONArray()
        var passed = lines.size == 2
        lines.forEach { line ->
            var ink = 0
            var background = 0
            rectangles.put(line.toShortString())
            if (line.isEmpty || line.left < 0 || line.top < 0 || line.right > bitmap.width || line.bottom > bitmap.height) passed = false
            else for (y in line.top until line.bottom step 2) for (x in line.left until line.right step 2) {
                val color = bitmap.getPixel(x, y)
                if (Color.red(color) <= 80 && Color.green(color) <= 80 && Color.blue(color) <= 80) ink++
                if (Color.red(color) >= context.minimumBackgroundChannel && Color.green(color) >= context.minimumBackgroundChannel &&
                    Color.blue(color) >= context.minimumBackgroundChannel) background++
            }
            counts.put(ink)
            backgrounds.put(background)
            // Require both known black text and its light background. A held
            // capture intentionally tints white; solid black/white frames fail.
            passed = passed && ink >= 100 && background >= 100
        }
        return JSONObject().put("lineBounds", rectangles).put("darkInkSamples", counts)
            .put("lightBackgroundSamples", backgrounds).put("minimumLightBackgroundPerLine", 100)
            .put("minimumBackgroundChannel", context.minimumBackgroundChannel).put("pixelContext", context.name)
            .put("minimumInkPerLine", 100).put("sampleStepPixels", 2).put("maximumInkChannel", 80).put("passed", passed)
    }

    private fun verifySourceFrame(label: String) {
        assertSameSource()
        val started = SystemClock.uptimeMillis()
        val deadline = started + 8_000
        var last: Bitmap? = null
        var evidence: JSONObject? = null
        var presentedFrames = 0
        while (SystemClock.uptimeMillis() < deadline) {
            var framePassed = false
            val lines = onMain { sourceTextLineBounds() }
            if (lines != null && foregroundPackage() == app.packageName) {
                takeSoftwareScreenshot()?.let { bitmap ->
                    last?.recycle(); last = bitmap
                    evidence = inspectSourceInk(bitmap, lines, SourcePixelContext.RAW_SOURCE)
                    framePassed = evidence?.optBoolean("passed") == true
                }
                presentedFrames = if (framePassed) presentedFrames + 1 else 0
                if (presentedFrames >= 2 && SystemClock.uptimeMillis() <= deadline) {
                    val entry = requireNotNull(evidence).put("label", label).put("elapsedMs", SystemClock.uptimeMillis() - started)
                        .put("consecutivePresentedFrames", presentedFrames)
                    sourceFrames.put(entry)
                    report.put("sourceFrames", sourceFrames).put("sourceTextPixelVerified", true)
                    try { saveScreenshot(label, requireNotNull(last)) } finally { last?.recycle() }
                    return
                }
            } else presentedFrames = 0
            SystemClock.sleep(20)
        }
        evidence?.put("label", label)?.put("elapsedMs", SystemClock.uptimeMillis() - started)?.let(sourceFrames::put)
        report.put("sourceFrames", sourceFrames).put("sourceTextPixelVerified", false)
        last?.let { bitmap -> try { saveScreenshot("$label-unverified", bitmap) } finally { bitmap.recycle() } }
        failureInventory("Same fullscreen source text was not painted within 8000ms: $label")
        fail("Same fullscreen source must visibly paint both synthetic text lines before navigation/capture: $label")
    }

    private fun verifyNativeNavigationFrame(label: String, home: Rect, back: Rect, recents: Rect) {
        val started = SystemClock.uptimeMillis()
        val deadline = started + 8_000
        val density = onMain { ActivationDisplays.currentMetrics(app).density }
        var last: Bitmap? = null
        var evidence = JSONObject()
        var presentedFrames = 0
        while (SystemClock.uptimeMillis() < deadline) {
            var framePassed = false
            val lines = onMain { sourceTextLineBounds() }
            takeSoftwareScreenshot()?.let { bitmap ->
                last?.recycle(); last = bitmap
                val controls = JSONArray()
                listOf("home" to home, "back" to back, "recents" to recents).forEach { (name, bounds) ->
                    val radius = minOf(bounds.width() / 2, bounds.height() / 2, (16f * density).roundToInt())
                    val area = Rect(bounds.centerX() - radius, bounds.centerY() - radius, bounds.centerX() + radius, bounds.centerY() + radius)
                    var low = 255; var high = 0
                    if (area.left >= 0 && area.top >= 0 && area.right <= bitmap.width && area.bottom <= bitmap.height) {
                        for (y in area.top until area.bottom step 2) for (x in area.left until area.right step 2) {
                            val color = bitmap.getPixel(x, y)
                            val channel = (Color.red(color) + Color.green(color) + Color.blue(color)) / 3
                            low = minOf(low, channel); high = maxOf(high, channel)
                        }
                    }
                    controls.put(JSONObject().put("control", name).put("bounds", bounds.toShortString()).put("sampleArea", area.toShortString())
                        .put("minimumChannel", low).put("maximumChannel", high).put("contrast", high - low).put("passed", high - low >= 80))
                }
                val sourceInk = inspectSourceInk(bitmap, lines.orEmpty(), SourcePixelContext.RAW_SOURCE)
                evidence = JSONObject().put("label", label).put("controls", controls).put("sourceText", sourceInk)
                    .put("passed", sourceInk.getBoolean("passed") && (0 until controls.length()).all { controls.getJSONObject(it).getBoolean("passed") })
                framePassed = evidence.optBoolean("passed")
            }
            presentedFrames = if (framePassed) presentedFrames + 1 else 0
            if (presentedFrames >= 2 && SystemClock.uptimeMillis() <= deadline) {
                evidence.put("elapsedMs", SystemClock.uptimeMillis() - started).put("consecutivePresentedFrames", presentedFrames)
                navigationFrames.put(evidence)
                report.put("nativeNavigationFrames", navigationFrames).put("nativeNavigationPixelVerified", true)
                try { saveScreenshot("navigation-$label", requireNotNull(last)) } finally { last?.recycle() }
                return
            }
            SystemClock.sleep(20)
        }
        navigationFrames.put(evidence.put("elapsedMs", SystemClock.uptimeMillis() - started))
        report.put("nativeNavigationFrames", navigationFrames).put("nativeNavigationPixelVerified", false)
        last?.let { bitmap -> try { saveScreenshot("navigation-$label-unverified", bitmap) } finally { bitmap.recycle() } }
        failureInventory("Physical Home/Back/Recents glyphs did not reach the settled display within 8000ms: $label")
        fail("All three real navigation button glyphs must be visible before physical taps: $label")
    }

    private fun activationBounds(): Rect? {
        val view = RippleAccessibilityService.instance?.activationViews()?.singleOrNull() ?: return null
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
        val location = IntArray(2); view.getLocationOnScreen(location)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    private fun awaitBounds(accept: (Rect) -> Boolean): Rect {
        var result: Rect? = null
        await(8_000, "Inset-aware activation geometry is laid out") {
            onMain { activationBounds() }?.takeIf(accept)?.also { result = it } != null
        }
        return requireNotNull(result).also { report.put("activationBounds", it.toShortString()) }
    }

    private fun fullButtonInsets() = ActivationNavigationInsets.buttonInsets(
        ActivationDisplays.overlayContext(requireNotNull(RippleAccessibilityService.instance))
            .getSystemService(WindowManager::class.java).maximumWindowMetrics.windowInsets)

    private fun nativeButton(id: String): Rect {
        var bounds: Rect? = null
        val labels = when (id) {
            "home" -> setOf("Home")
            "back" -> setOf("Back")
            "recent_apps" -> setOf("Recent apps", "Recents", "Overview")
            else -> error("Unknown physical navigation control $id")
        }
        val strip = onMain { fullButtonInsets() }
        val metrics = onMain { ActivationDisplays.currentMetrics(app) }
        val physicalStrips = listOf(
            Rect(0, metrics.heightPixels - strip.bottom, metrics.widthPixels, metrics.heightPixels),
            Rect(0, 0, strip.left, metrics.heightPixels),
            Rect(metrics.widthPixels - strip.right, 0, metrics.widthPixels, metrics.heightPixels)
        ).filterNot { it.isEmpty }
        // Pixel's navigation buttons can belong to its Taskbar launcher window.
        // Restrict semantic fallbacks to trusted nav hosts and the real nav strip;
        // a similarly labelled app control must never stand in for a physical tap.
        val trusted = setOf("com.android.systemui", "com.google.android.apps.nexuslauncher", "com.android.launcher3")
        await(8_000, "Actual SystemUI or Taskbar navigation button $id is exposed") {
            automation.windows.take(12).any { window ->
                val root = window.root ?: return@any false
                try {
                    val host = root.packageName?.toString()
                    if (host !in trusted) return@any false
                    var count = 0
                    fun visit(node: AccessibilityNodeInfo, depth: Int) {
                        if (depth > 20 || count++ >= 256 || bounds != null) return
                        val nodeBounds = Rect().also(node::getBoundsInScreen)
                        val matches = node.viewIdResourceName == "$host:id/$id" ||
                            node.contentDescription?.toString() in labels || node.text?.toString() in labels
                        if (matches && node.packageName?.toString() in trusted && node.isVisibleToUser && node.isEnabled &&
                            (node.isClickable || node.isFocusable) && !nodeBounds.isEmpty &&
                            physicalStrips.any { it.contains(nodeBounds.centerX(), nodeBounds.centerY()) }) {
                            bounds = nodeBounds
                            report.put("nativeButton-$id", JSONObject().put("host", host).put("window", window.title?.toString())
                                .put("id", node.viewIdResourceName).put("label", node.contentDescription?.toString())
                                .put("bounds", nodeBounds.toShortString()))
                            return
                        }
                        for (index in 0 until node.childCount.coerceAtMost(256)) {
                            if (bounds != null || count >= 256) break
                            val child = node.getChild(index) ?: continue
                            try { visit(child, depth + 1) } finally { @Suppress("DEPRECATION") child.recycle() }
                        }
                    }
                    visit(root, 0)
                } finally { @Suppress("DEPRECATION") root.recycle() }
                bounds?.isEmpty == false
            }
        }
        return requireNotNull(bounds)
    }

    private fun findDescription(description: String): Rect {
        var bounds: Rect? = null
        await(8_000, "Rendered capture control $description is visible") {
            descriptionBounds(description)?.also { bounds = it } != null
        }
        return requireNotNull(bounds)
    }

    private data class NavigationEvent(val type: Int, val time: Long, val received: Long,
        val host: String, val className: String, val windowId: Int, val text: String)

    private fun navigationEventReport(downAt: Long) = JSONArray().apply {
        navigationEvents.filter { it.time >= downAt }.take(64).forEach { event ->
            put(JSONObject().put("type", event.type).put("timeFromDownMs", event.time - downAt)
                .put("receivedFromDownMs", event.received - downAt).put("host", event.host)
                .put("class", event.className).put("windowId", event.windowId).put("text", event.text))
        }
    }

    private fun awaitActualOverview(downAt: Long): JSONObject {
        // Accessibility node retrieval can itself block in Binder. A bounded
        // worker proves the actual Overview, while event/callback timestamps
        // establish the original physical response bound independently of idle.
        val deadline = SystemClock.uptimeMillis() + 8_000
        val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "RippleOverviewEvidence").apply { isDaemon = true } }
        val result = worker.submit<JSONObject?> {
            var found: JSONObject? = null
            while (!Thread.currentThread().isInterrupted && SystemClock.uptimeMillis() < deadline) {
                found = nativeOverviewEvidence(deadline)
                if (found != null) break
                SystemClock.sleep(20)
            }
            found
        }
        val evidence = try {
            result.get((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            report.put("nativeRecentsOverviewLookupTimedOut", true)
            null
        } finally {
            result.cancel(true)
            worker.shutdownNow()
            report.put("nativeRecentsEvents", navigationEventReport(downAt))
        }
        if (evidence == null) {
            failureInventory("Physical Recents did not show a real Overview widget in a trusted launcher application window")
            fail("Physical Recents must show actual Overview; a Taskbar window alone is insufficient")
        }
        val actual = requireNotNull(evidence)
        actual.put("observedFromDownMs", actual.getLong("observedAt") - downAt)
        report.put("nativeRecentsOverview", actual)
        val event = navigationEvents.firstOrNull { candidate ->
            candidate.host == actual.getString("host") && candidate.windowId == actual.getInt("windowId") && candidate.time in downAt..(downAt + 2_000) &&
                (candidate.type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    (candidate.type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                        (candidate.className.contains("Recents", true) || candidate.className.contains("Overview", true))))
        }
        if (event == null) failureInventory("Visible Overview has no matching timely launcher application window transition")
        assertNotNull("Actual Overview's application window must transition within 2000ms of the physical Recents DOWN", event)
        val transition = requireNotNull(event)
        actual.put("transitionEventTime", transition.time).put("transitionEventMs", transition.time - downAt)
            .put("transitionEventType", transition.type).put("transitionEventClass", transition.className)
            .put("transitionEventReceivedMs", transition.received - downAt)
        report.put("nativeRecentsOverview", actual)
        return actual
    }

    private fun awaitActualHome(releasedAt: Long, label: String): JSONObject {
        // Keep slow Binder/screenshot evidence separate from the original
        // lifecycle timestamp used by the strict 350ms release-response gate.
        val deadline = SystemClock.uptimeMillis() + 8_000
        val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "RippleHomeEvidence").apply { isDaemon = true } }
        val result = worker.submit<JSONObject?> {
            var found: JSONObject? = null
            while (!Thread.currentThread().isInterrupted && SystemClock.uptimeMillis() < deadline) {
                found = nativeHomeEvidence(deadline)
                if (found != null) break
                SystemClock.sleep(20)
            }
            found
        }
        val evidence = try {
            result.get((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            report.put("nativeHomeWorkspaceLookupTimedOut", true)
            null
        } finally {
            result.cancel(true)
            worker.shutdownNow()
            report.put("nativeHomeEvents-$label", navigationEventReport(releasedAt))
        }
        if (evidence == null) {
            failureInventory("Native Home did not show a visible trusted launcher workspace without Overview: $label")
            fail("Physical Home must show an actual launcher workspace; focus loss or a Taskbar alone is insufficient")
        }
        return requireNotNull(evidence).also {
            it.put("observedFromReleaseMs", it.getLong("observedAt") - releasedAt)
            report.put("nativeHomeWorkspace-$label", it)
            screenshot("home-workspace-$label")
        }
    }

    private fun nativeHomeEvidence(deadline: Long): JSONObject? {
        val homeIds = setOf("workspace", "hotseat")
        val overviewIds = setOf("overview_panel", "overview_actions", "clear_all", "no_recents_view", "task_view", "task_view_thumbnail")
        for (window in automation.windows.take(12)) {
            if (Thread.currentThread().isInterrupted || SystemClock.uptimeMillis() >= deadline) return null
            if (window.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION || !window.isFocused) continue
            val root = window.root ?: continue
            try {
                val host = root.packageName?.toString()
                if (host !in trustedLaunchers) continue
                var count = 0
                var truncated = false
                var overview = false
                var evidence: JSONObject? = null
                fun visit(node: AccessibilityNodeInfo, depth: Int) {
                    if (depth > 20 || count++ >= 256 || Thread.currentThread().isInterrupted || SystemClock.uptimeMillis() >= deadline) {
                        truncated = true
                        return
                    }
                    val bounds = Rect().also(node::getBoundsInScreen)
                    val id = node.viewIdResourceName?.substringAfterLast("/")
                    if (node.packageName?.toString() == host && node.isVisibleToUser && !bounds.isEmpty) {
                        if (id in overviewIds) overview = true
                        if (id in homeIds && evidence == null) {
                            val windowBounds = Rect().also(window::getBoundsInScreen)
                            evidence = JSONObject().put("host", host).put("window", window.title?.toString()).put("windowId", window.id)
                                .put("windowType", window.type).put("windowBounds", windowBounds.toShortString())
                                .put("windowFocused", window.isFocused).put("rootVisibleToUser", root.isVisibleToUser)
                                .put("nodeVisibleToUser", node.isVisibleToUser).put("id", node.viewIdResourceName)
                                .put("bounds", bounds.toShortString()).put("observedAt", SystemClock.uptimeMillis())
                        }
                    }
                    for (index in 0 until node.childCount.coerceAtMost(256)) {
                        if (count >= 256) { truncated = true; break }
                        val child = node.getChild(index) ?: continue
                        try { visit(child, depth + 1) } finally { @Suppress("DEPRECATION") child.recycle() }
                    }
                }
                visit(root, 0)
                if (evidence != null && !overview && !truncated) return evidence?.put("visibleOverviewWidgets", false)
            } finally { @Suppress("DEPRECATION") root.recycle() }
        }
        return null
    }

    private fun nativeOverviewEvidence(deadline: Long): JSONObject? {
        val overviewIds = setOf("overview_panel", "overview_actions", "clear_all", "no_recents_view", "task_view", "task_view_thumbnail")
        for (window in automation.windows.take(12)) {
            if (Thread.currentThread().isInterrupted || SystemClock.uptimeMillis() >= deadline) return null
            // The Taskbar navigation strip alone is present while the app is
            // resumed. Require a visible Overview widget in a launcher app window.
            if (window.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            try {
                val host = root.packageName?.toString()
                if (host !in trustedLaunchers) continue
                var count = 0
                var evidence: JSONObject? = null
                fun visit(node: AccessibilityNodeInfo, depth: Int): Boolean {
                    if (depth > 20 || count++ >= 256 || Thread.currentThread().isInterrupted || SystemClock.uptimeMillis() >= deadline) return false
                    val bounds = Rect().also(node::getBoundsInScreen)
                    if (node.packageName?.toString() == host && node.isVisibleToUser && !bounds.isEmpty &&
                        node.viewIdResourceName?.substringAfterLast("/") in overviewIds) {
                        val windowBounds = Rect().also(window::getBoundsInScreen)
                        evidence = JSONObject().put("host", host).put("window", window.title?.toString()).put("windowId", window.id)
                            .put("windowType", window.type).put("windowBounds", windowBounds.toShortString())
                            .put("windowActive", window.isActive).put("windowFocused", window.isFocused)
                            .put("rootVisibleToUser", root.isVisibleToUser).put("nodeVisibleToUser", node.isVisibleToUser)
                            .put("id", node.viewIdResourceName).put("bounds", bounds.toShortString()).put("observedAt", SystemClock.uptimeMillis())
                        return true
                    }
                    for (index in 0 until node.childCount.coerceAtMost(256)) {
                        val child = node.getChild(index) ?: continue
                        try { if (visit(child, depth + 1)) return true }
                        finally { @Suppress("DEPRECATION") child.recycle() }
                        if (count >= 256) break
                    }
                    return false
                }
                if (visit(root, 0)) return evidence
            } finally { @Suppress("DEPRECATION") root.recycle() }
        }
        return null
    }

    private fun descriptionBounds(description: String): Rect? {
        val root = automation.rootInActiveWindow ?: return null
        var bounds: Rect? = null
        var count = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 24 || count++ > 500 || bounds != null) return
            if (node.contentDescription?.toString() == description && node.isVisibleToUser) {
                Rect().also(node::getBoundsInScreen).takeUnless { it.isEmpty }?.let { bounds = it }
                return
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { visit(child, depth + 1) } finally { @Suppress("DEPRECATION") child.recycle() }
            }
        }
        try { visit(root, 0) } finally { @Suppress("DEPRECATION") root.recycle() }
        return bounds
    }

    private fun tap(bounds: Rect, evidence: JSONObject? = null) {
        val downAt = SystemClock.uptimeMillis()
        evidence?.put("physicalCloseTapCount", 1)?.put("tapBounds", bounds.toShortString())
            ?.put("tapX", bounds.exactCenterX())?.put("tapY", bounds.exactCenterY())
        val downEvidence = evidence?.let { JSONObject().also { timing -> it.put("downInjection", timing) } }
        pointer(downAt, MotionEvent.ACTION_DOWN, bounds.exactCenterX(), bounds.exactCenterY(), evidence = downEvidence)
        SystemClock.sleep(40)
        val upEvidence = evidence?.let { JSONObject().also { timing -> it.put("upInjection", timing) } }
        pointer(downAt, MotionEvent.ACTION_UP, bounds.exactCenterX(), bounds.exactCenterY(), evidence = upEvidence)
    }

    private fun release() {
        heldPointer?.let { (downAt, x, y) -> pointer(downAt, MotionEvent.ACTION_UP, x, y) }
        heldPointer = null
    }

    private fun pointer(downAt: Long, action: Int, x: Float, y: Float, synchronous: Boolean = true,
        evidence: JSONObject? = null) {
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            evidence?.put("action", action)?.put("downUptimeMs", downAt)?.put("eventUptimeMs", event.eventTime)
                ?.put("x", x)?.put("y", y)?.put("synchronous", synchronous)
                ?.put("injectionStartedUptimeMs", SystemClock.uptimeMillis())
            val accepted = automation.injectInputEvent(event, synchronous)
            evidence?.put("injectionFinishedUptimeMs", SystemClock.uptimeMillis())?.put("accepted", accepted)
            assertTrue(accepted)
        }
        finally { event.recycle() }
    }

    private fun viewShown(view: View) = view.isAttachedToWindow && view.isShown && view.width > 0 && view.height > 0

    private fun heldPreviewPainted(): Boolean {
        return try {
            // Test-only reflection observes the native renderer's actual completed draw;
            // captureOpen/bitmap readiness alone cannot establish that chrome is painted.
            val service = RippleAccessibilityService.instance ?: return false
            val preview = privateField(service, "heldPreview") ?: return false
            val view = privateField(preview, "view") as? View ?: return false
            viewShown(view) && privateField(view, "firstDraw") == false &&
                (privateField(view, "entrance") as? Float)?.let { it >= 1f } == true
        } catch (failure: ReflectiveOperationException) {
            report.put("previewStateError", failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(200))
            false
        }
    }

    private data class Glyph(val name: String, val x: Float, val y: Float, val unit: Float,
        val ink: List<Pair<Float, Float>>, val holes: List<Pair<Float, Float>>)
    private data class HeldControls(val close: Glyph, val qr: Glyph, val color: Int,
        val closeBounds: Rect? = null, val overlayIdentity: Int? = null)

    private fun heldControlGeometry(expectPreview: Boolean, requireInputReady: Boolean = false): HeldControls? = onMain {
        val density: Float
        val closeX: Float
        val closeY: Float
        val qrX: Float
        val qrY: Float
        val color: Int
        if (expectPreview) {
            if (!OverlayNavigation.captureOpen || BitmapRepository.getScreenshot() == null || !heldPreviewPainted()) return@onMain null
            val preview = privateField(requireNotNull(RippleAccessibilityService.instance), "heldPreview") ?: return@onMain null
            val view = privateField(preview, "view") as? View ?: return@onMain null
            val d = privateField(view, "density") as Float
            val insets = requireNotNull(privateField(view, "insets"))
            val bar = RectF(privateField(view, "barBounds") as RectF)
            val location = IntArray(2).also(view::getLocationOnScreen)
            val slot = (bar.width() - 10f * d) / 5f
            return@onMain controls((privateField(insets, "left") as Int) + 27f * d + location[0],
                (privateField(insets, "top") as Int) + 27f * d + location[1],
                bar.left + 5f * d + 2.5f * slot - 12f * d + location[0], bar.top + 19f * d + location[1],
                d, ThemeSupport.text(view.context))
        }
        if (!(OverlayActivity.visible && overlayDrew && overlay?.window?.decorView?.let(::viewShown) == true)) return@onMain null
        if (requireInputReady) {
            val activity = overlay ?: return@onMain null
            val service = RippleAccessibilityService.instance ?: return@onMain null
            if (activity.isFinishing || activity.isDestroyed || activity.lifecycle.currentState != Lifecycle.State.RESUMED ||
                !activity.window.decorView.hasWindowFocus() || privateField(service, "heldPreview") != null) return@onMain null
        }
        // Remote accessibility node traversal can consume seconds while the
        // system publishes a newly opened window. Read the actual local layout
        // and its density/color in one main-thread snapshot. Separate queued
        // callbacks can spend the deadline waiting between otherwise cheap reads.
        val bounds = overlayControlBounds()
        val close = bounds["Close"] ?: return@onMain null
        val qr = bounds["Scan QR"] ?: return@onMain null
        density = requireNotNull(overlay).resources.displayMetrics.density
        // Compose can expose the merged 48dp circle/64dp action target, or the
        // icon node itself. Both have the same icon center in the actual layout.
        closeX = close.exactCenterX() - 13f * density
        closeY = close.exactCenterY() - 13f * density
        qrX = qr.exactCenterX() - 12f * density
        qrY = (if (qr.height() > 40f * density) qr.top + 21f * density else qr.exactCenterY()) - 12f * density
        color = ThemeSupport.text(requireNotNull(overlay))
        controls(closeX, closeY, qrX, qrY, density, color).copy(closeBounds = Rect(close),
            overlayIdentity = System.identityHashCode(requireNotNull(overlay)))
    }

    /** Called only inside the coherent main-thread snapshot. */
    private fun overlayControlBounds(diagnosticPhase: String = "before-capture"): Map<String, Rect> {
        val result = linkedMapOf<String, Rect>()
        val decor = overlay?.window?.decorView ?: return result
        val snapshot = JSONObject().put("phase", diagnosticPhase).put("observedAtUptimeMs", SystemClock.uptimeMillis())
            .put("decorScreenBounds", screenBounds(decor).toShortString())
        val insetTypes = listOf("statusBars" to android.view.WindowInsets.Type.statusBars(),
            "navigationBars" to android.view.WindowInsets.Type.navigationBars())
        snapshot.put("decorInsets", JSONObject().apply {
            decor.rootWindowInsets?.let { insets -> insetTypes.forEach { (name, type) ->
                put(name, JSONObject().put("visible", insets.isVisible(type))
                    .put("current", insets.getInsets(type).toString())
                    .put("ignoringVisibility", insets.getInsetsIgnoringVisibility(type).toString()))
            } }
        })
        val composeViews = JSONArray()
        snapshot.put("composeViews", composeViews)
        fun visitView(view: View) {
            if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") {
                try {
                    val owner = view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                    val screen = IntArray(2).also(view::getLocationOnScreen)
                    val window = IntArray(2).also(view::getLocationInWindow)
                    val nodeDetails = JSONArray()
                    val viewDetails = JSONObject().put("screenOffset", JSONArray(screen.toList()))
                        .put("windowOffset", JSONArray(window.toList())).put("width", view.width).put("height", view.height)
                        .put("density", view.resources.displayMetrics.density).put("nodes", nodeDetails)
                    composeViews.put(viewDetails)
                    var count = 0
                    fun visitNode(node: SemanticsNode, depth: Int, parentId: Int? = null) {
                        if (depth > 24 || count++ >= 500) return
                        if (SemanticsProperties.ContentDescription in node.config) {
                            node.config[SemanticsProperties.ContentDescription].forEach { description ->
                                if (description in setOf("Close", "Scan QR")) {
                                    val bounds = node.boundsInWindow
                                    val selected = description !in result && bounds.width > 0 && bounds.height > 0
                                    val physical = Rect(
                                        (bounds.left + screen[0] - window[0]).roundToInt(),
                                        (bounds.top + screen[1] - window[1]).roundToInt(),
                                        (bounds.right + screen[0] - window[0]).roundToInt(),
                                        (bounds.bottom + screen[1] - window[1]).roundToInt())
                                    if (selected) result[description] = physical
                                    if (nodeDetails.length() < 24) nodeDetails.put(JSONObject()
                                        .put("id", node.id).put("parentId", parentId).put("depth", depth)
                                        .put("description", description).put("selectedForSampling", selected)
                                        .put("boundsInWindow", bounds.toString()).put("boundsInRoot", node.boundsInRoot.toString())
                                        .put("positionInRoot", semanticsPosition(node, "getPositionInRoot"))
                                        .put("positionInWindow", semanticsPosition(node, "getPositionInWindow"))
                                        .put("mappedScreenBounds", physical.toShortString())
                                        .put("widthPixels", bounds.width).put("heightPixels", bounds.height)
                                        .put("closeIconSizeCandidate", description == "Close" &&
                                            abs(bounds.width - 26f * view.resources.displayMetrics.density) <= 2f &&
                                            abs(bounds.height - 26f * view.resources.displayMetrics.density) <= 2f))
                                }
                            }
                        }
                        node.children.forEach { visitNode(it, depth + 1, node.id) }
                    }
                    visitNode(owner.unmergedRootSemanticsNode, 0)
                    viewDetails.put("visitedNodes", count)
                } catch (failure: ReflectiveOperationException) {
                    report.put("heldControlGeometryError", failure.javaClass.simpleName)
                    snapshot.put("reflectionError", failure.javaClass.simpleName)
                }
            }
            if (view is ViewGroup && result.size < 2) for (index in 0 until view.childCount) visitView(view.getChildAt(index))
        }
        visitView(decor)
        snapshot.put("finishedAtUptimeMs", SystemClock.uptimeMillis())
        val snapshots = report.optJSONArray("heldSemanticSnapshots") ?: JSONArray().also { report.put("heldSemanticSnapshots", it) }
        snapshots.put(snapshot)
        while (snapshots.length() > 48) snapshots.remove(0)
        if (result.size == 2) report.put("heldControlGeometrySource", "actual-local-compose-semantics")
        return result
    }

    /** Offset's inline public getters return packed coordinates through reflection. */
    private fun semanticsPosition(node: SemanticsNode, getter: String): Any? = runCatching {
        val method = node.javaClass.methods.firstOrNull { it.name.startsWith(getter) && it.parameterCount == 0 }
            ?: return@runCatching null
        val packed = method.invoke(node) as? Long ?: return@runCatching null
        val x = Float.fromBits((packed ushr 32).toInt())
        val y = Float.fromBits(packed.toInt())
        if (x.isFinite() && y.isFinite()) JSONObject().put("x", x).put("y", y) else "unspecified"
    }.getOrNull()

    private fun controls(closeX: Float, closeY: Float, qrX: Float, qrY: Float, density: Float, color: Int) = HeldControls(
        Glyph("Close", closeX, closeY, 26f * density / 24f,
            listOf(8f to 8f, 16f to 16f, 8f to 16f, 16f to 8f, 12f to 12f),
            listOf(12f to 5.5f, 5.5f to 12f, 18.5f to 12f, 12f to 18.5f)),
        Glyph("Scan QR", qrX, qrY, density,
            listOf(4f to 4f, 10f to 4f, 4f to 10f, 14f to 4f, 20f to 4f, 14f to 10f, 4f to 14f, 10f to 14f, 4f to 20f),
            listOf(5.5f to 5.5f, 8.5f to 5.5f, 5.5f to 8.5f, 15.5f to 5.5f)), color)

    private fun awaitHeldControlsScreenshot(expectPreview: Boolean, downAt: Long): Bitmap {
        val deadline = downAt + 8_000
        var last: Bitmap? = null
        var attempts = 0
        var polls = 0
        val timings = JSONArray().also { report.put("heldFrameStepTimings", it) }
        while (SystemClock.uptimeMillis() < deadline) {
            val step = JSONObject().put("poll", polls++).put("geometryStartedUptimeMs", SystemClock.uptimeMillis())
                .put("downUptimeMs", downAt).put("deadlineUptimeMs", deadline)
            timings.put(step)
            while (timings.length() > 48) timings.remove(0)
            val geometry = heldControlGeometry(expectPreview)
            step.put("geometryFinishedUptimeMs", SystemClock.uptimeMillis()).put("geometryAvailable", geometry != null)
            if (geometry != null) {
                val captureAt = SystemClock.uptimeMillis()
                step.put("captureStartedUptimeMs", captureAt)
                val bitmap = takeSoftwareScreenshot()
                step.put("captureFinishedUptimeMs", SystemClock.uptimeMillis()).put("captureAvailable", bitmap != null)
                if (bitmap != null) {
                    last?.recycle(); last = bitmap; attempts++
                    report.put("heldPixelFrameAttempts", attempts).put("heldPixelScreenshotMs", SystemClock.uptimeMillis() - captureAt)
                    val close = inspectGlyph(bitmap, geometry.close, geometry.color)
                    val qr = inspectGlyph(bitmap, geometry.qr, geometry.color)
                    val source = inspectSourceInk(bitmap, heldSourceLines, SourcePixelContext.TINTED_HELD_CAPTURE)
                    report.put("heldPixelEvidence", JSONObject().put("screenshotWidth", bitmap.width).put("screenshotHeight", bitmap.height)
                        .put("expectedInkRgb", String.format("#%06X", geometry.color and 0xffffff))
                        .put("close", close).put("scanQr", qr).put("sourceText", source))
                    step.put("pixelsEvaluatedUptimeMs", SystemClock.uptimeMillis())
                        .put("closePassed", close.getBoolean("passed")).put("qrPassed", qr.getBoolean("passed"))
                        .put("sourcePassed", source.getBoolean("passed"))
                    if (close.getBoolean("passed") && qr.getBoolean("passed") && source.getBoolean("passed") && SystemClock.uptimeMillis() <= deadline) return bitmap
                    if (!expectPreview) {
                        // A failed frame needs fresh coordinates to distinguish
                        // layout/inset movement from an absent glyph. These are
                        // diagnostics only; the sampler and absolute deadline stay unchanged.
                        step.put("freshGeometryStartedUptimeMs", SystemClock.uptimeMillis())
                        onMain { overlayControlBounds("after-failed-capture") }
                        step.put("freshGeometryFinishedUptimeMs", SystemClock.uptimeMillis())
                    }
                }
            }
            SystemClock.sleep(20)
        }
        last?.let { bitmap -> try { saveScreenshot("held-unverified", bitmap) } finally { bitmap.recycle() } }
        report.put("heldCaptureBeforeReleaseMs", SystemClock.uptimeMillis() - downAt).put("heldControlsPixelVerified", false)
            .put("heldSourceTextPixelVerified", false)
        failureInventory("Held capture did not present actual control glyphs and source text within 8000ms of the physical DOWN")
        fail("Held capture must present Close, Scan QR, and source text pixels before release within 8000ms of DOWN")
        error("Unreachable")
    }

    private fun inspectGlyph(bitmap: Bitmap, glyph: Glyph, expected: Int): JSONObject {
        val tolerance = 48
        val minimumHoleDistance = 70
        fun distance(color: Int) = maxOf(abs(Color.red(color) - Color.red(expected)),
            abs(Color.green(color) - Color.green(expected)), abs(Color.blue(color) - Color.blue(expected)))
        fun sample(point: Pair<Float, Float>, ink: Boolean): Boolean {
            val x = (glyph.x + point.first * glyph.unit).roundToInt()
            val y = (glyph.y + point.second * glyph.unit).roundToInt()
            if (x !in 1 until bitmap.width - 1 || y !in 1 until bitmap.height - 1) return false
            if (!ink) return distance(bitmap.getPixel(x, y)) >= minimumHoleDistance
            // One-pixel tolerance covers screenshot raster rounding, while each
            // separated stroke still must match the effective opaque text color.
            return (-1..1).any { dx -> (-1..1).any { dy -> distance(bitmap.getPixel(x + dx, y + dy)) <= tolerance } }
        }
        val matchingInk = glyph.ink.count { sample(it, true) }
        val contrastingHoles = glyph.holes.count { sample(it, false) }
        return JSONObject().put("glyph", glyph.name).put("originX", glyph.x).put("originY", glyph.y).put("pixelsPerUnit", glyph.unit)
            .put("inkSampleCount", glyph.ink.size).put("matchingInkSamples", matchingInk)
            .put("holeSampleCount", glyph.holes.size).put("contrastingHoleSamples", contrastingHoles)
            .put("inkColorTolerance", tolerance).put("minimumHoleColorDistance", minimumHoleDistance)
            .put("passed", matchingInk == glyph.ink.size && contrastingHoles == glyph.holes.size)
    }

    private fun privateField(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    private fun failureInventory(reason: String) {
        runCatching {
            onMain {
                val service = RippleAccessibilityService.instance ?: return@onMain
                val gates = JSONArray()
                @Suppress("UNCHECKED_CAST")
                val owners = privateField(service, "activationGates") as Map<View, ActivationCaptureGate>
                owners.forEach { (view, gate) ->
                    gates.put(JSONObject().put("attached", view.isAttachedToWindow)
                        .put("holdDownUptimeMs", gate.holdDownUptimeMs)
                        .put("windowFlags", (view.layoutParams as? WindowManager.LayoutParams)?.flags)
                        .put("retainsTouch", gate.retainsTouch).put("capturedHoldValid", gate.capturedHoldValid)
                        .put("needsHeldPreview", gate.needsHeldPreview)
                        .put("eligible", privateField(gate, "eligible"))
                        .put("holdAllowed", privateField(gate, "holdAllowed"))
                        .put("thresholdPending", privateField(gate, "heldThreshold") != null))
                }
                report.put("captureDiagnostics", JSONObject().put("captureAllowed", ScreenSessionDismissal.captureAllowed(app))
                    .put("accessibilityConnected", privateField(service, "accessibilityConnected"))
                    .put("captureOpen", OverlayNavigation.captureOpen).put("blocksActivation", OverlayNavigation.blocksActivation())
                    .put("externalBlocked", ExternalActivityGuard.blocksActivation)
                    .put("capturePending", (privateField(service, "capturePending") as java.util.concurrent.atomic.AtomicBoolean).get())
                    .put("pendingHeldGate", privateField(service, "pendingHeldGate") != null)
                    .put("heldPreview", privateField(service, "heldPreview") != null)
                    .put("screenshot", BitmapRepository.getScreenshot() != null).put("gates", gates))
            }
        }.onFailure { report.put("captureDiagnosticsError", it.javaClass.simpleName) }
        val windows = JSONArray()
        val nodes = JSONArray()
        val deadline = SystemClock.uptimeMillis() + 2_000
        var count = 0
        var truncated = false
        runCatching {
            for (window in automation.windows.take(12)) {
                if (SystemClock.uptimeMillis() >= deadline || count >= 256) { truncated = true; break }
                val root = window.root
                windows.put(JSONObject().put("id", window.id).put("type", window.type)
                    .put("title", window.title?.toString()?.take(100)).put("host", root?.packageName?.toString()))
                if (root == null) continue
                fun visit(node: AccessibilityNodeInfo, depth: Int) {
                    if (depth > 20 || count >= 256 || SystemClock.uptimeMillis() >= deadline) { truncated = true; return }
                    count++
                    nodes.put(JSONObject().put("window", window.id).put("package", node.packageName?.toString())
                        .put("id", node.viewIdResourceName).put("description", node.contentDescription?.toString()?.take(100))
                        .put("text", node.text?.toString()?.take(100)).put("bounds", Rect().also(node::getBoundsInScreen).toShortString())
                        .put("visible", node.isVisibleToUser).put("enabled", node.isEnabled).put("clickable", node.isClickable))
                    for (index in 0 until node.childCount.coerceAtMost(256)) {
                        if (count >= 256 || SystemClock.uptimeMillis() >= deadline) { truncated = true; break }
                        val child = node.getChild(index) ?: continue
                        try { visit(child, depth + 1) } finally { @Suppress("DEPRECATION") child.recycle() }
                    }
                }
                try { visit(root, 0) } finally { @Suppress("DEPRECATION") root.recycle() }
            }
        }.onFailure { report.put("inventoryError", it.javaClass.simpleName + ": " + it.message.orEmpty().take(200)) }
        val inventory = JSONObject().put("reason", reason).put("windows", windows).put("nodes", nodes).put("truncated", truncated)
        report.put("failureInventory", inventory)
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "ACTIVATION_NAVIGATION_INVENTORY $inventory\n") })
    }

    private fun screenshot(label: String) {
        automation.takeScreenshot()?.let { bitmap ->
            try { saveScreenshot(label, bitmap) } finally { bitmap.recycle() }
        }
    }

    private fun takeSoftwareScreenshot(): Bitmap? {
        val raw = automation.takeScreenshot() ?: return null
        return if (raw.config == Bitmap.Config.HARDWARE) {
            requireNotNull(raw.copy(Bitmap.Config.ARGB_8888, false)).also { raw.recycle() }
        } else raw
    }

    private fun saveScreenshot(label: String, bitmap: Bitmap) {
        File(app.getExternalFilesDir(null), "ripple126-navigation-${testName.methodName}-$label.png")
            .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    private fun foregroundPackage(): String? = automation.rootInActiveWindow?.let { root ->
        try { root.packageName?.toString() } finally { @Suppress("DEPRECATION") root.recycle() }
    }

    private fun await(timeoutMs: Long, reason: String, condition: () -> Boolean) {
        val started = SystemClock.uptimeMillis()
        val deadline = started + timeoutMs
        var polls = 0
        while (true) {
            polls++
            // A display rebuild can briefly replace a correctly laid-out view.
            // Keep the successful observation instead of evaluating it again.
            if (condition()) return
            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining <= 0L) break
            SystemClock.sleep(minOf(20L, remaining))
        }
        report.put("lastAwaitFailure", JSONObject().put("reason", reason).put("timeoutMs", timeoutMs)
            .put("startedAtUptimeMs", started).put("deadlineUptimeMs", deadline)
            .put("failedAtUptimeMs", SystemClock.uptimeMillis()).put("polls", polls))
        failureInventory(reason)
        assertTrue(reason, false)
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    private fun putValue(edit: SharedPreferences.Editor, key: String, value: Any?) {
        when (value) {
            is Boolean -> edit.putBoolean(key, value)
            is String -> edit.putString(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            is Set<*> -> { @Suppress("UNCHECKED_CAST") edit.putStringSet(key, value as Set<String>) }
        }
    }
}
