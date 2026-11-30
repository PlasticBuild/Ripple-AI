package com.plasticbuild.ripple

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.RippleAccessibilityService
import com.plasticbuild.ripple.data.OverlayConfig
import com.plasticbuild.ripple.data.OverlayConfigurationManager
import com.plasticbuild.ripple.data.OverlaySegment
import com.plasticbuild.ripple.ui.SegmentEditorItem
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
import kotlin.math.roundToInt

/** Actual editor interaction and actual accessibility windows, including a saved
 * pre-dp coordinate system. Kept separate from timed Home/capture tests so Compose
 * idling cannot affect their release-to-focus measurements.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ActivationHeightEditorInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val original = linkedMapOf<String, Map<String, *>>()
    private val report = JSONObject().put("passed", false)
    private var savedAccessibilityEnabled: String? = null
    private var savedAccessibilityServices: String? = null
    private var accessibilitySaved = false
    private var prepared = false
    private var source: ActivityScenario<ComponentActivity>? = null
    private var currentSegment by mutableStateOf(OverlaySegment())

    @Before fun prepareActualEditorAndService() {
        assumeTrue("Pass -e navigationOverlay true on the leased synthetic AVD",
            InstrumentationRegistry.getArguments().getString("navigationOverlay") == "true")
        assertEquals("This editor regression uses only the synthetic emulator", "1", shell("getprop ro.kernel.qemu").trim())
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        savedAccessibilityEnabled = shell("settings get secure accessibility_enabled").trim()
        savedAccessibilityServices = shell("settings get secure enabled_accessibility_services").trim()
        accessibilitySaved = true
        shell("settings put secure accessibility_enabled 0")
        shell("settings delete secure enabled_accessibility_services")
        await(5_000, "The previous synthetic service binding is removed") {
            val enabled = app.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo?.serviceInfo?.let { info -> info.packageName == app.packageName &&
                    info.name == RippleAccessibilityService::class.java.name } == true }
            !enabled && onMain { RippleAccessibilityService.instance == null }
        }
        shell("settings put secure enabled_accessibility_services ${app.packageName}/com.plasticbuild.ripple.RippleAccessibilityService")
        shell("settings put secure accessibility_enabled 1")
        await(10_000, "The actual Ripple accessibility service is connected") {
            onMain { RippleAccessibilityService.instance?.activationManager() != null }
        }
        assumeTrue("Do not replace an existing capture", onMain { !OverlayNavigation.captureOpen &&
            com.plasticbuild.ripple.data.BitmapRepository.getScreenshot() == null })
        listOf("circle_custom", "overlay_prefs", "app_prefs").forEach { original[it] = app.getSharedPreferences(it, 0).all.toMap() }
        prepared = true
        currentSegment = OverlaySegment(width = 320, height = 158, xOffset = 380, yOffset = 1042,
            ruleReferenceWidth = 1080, ruleReferenceHeight = 1200, heightDp = 0f,
            coverNavigationButtons = true)
        onMain {
            OverlayConfigurationManager(app).saveConfig(OverlayConfig(segments = listOf(currentSegment), activeSegmentIndex = 0))
            RippleAccessibilityService.setSettingsVisible(app, true)
        }
        source = ActivityScenario.launch(ComponentActivity::class.java).also { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme { Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            SegmentEditorItem(0, currentSegment, listOf(Color.Cyan), true, {}, { next ->
                                currentSegment = next
                                OverlayConfigurationManager(app).saveConfig(OverlayConfig(segments = listOf(next), activeSegmentIndex = 0))
                            }, {})
                        }
                    } }
                }
            }
        }
        compose.onNodeWithTag("activation-height-dp").performScrollTo().assertIsDisplayed()
        val metrics = onMain { ActivationDisplays.currentMetrics(app) }
        val buttonInsets = onMain { ActivationNavigationInsets.buttonInsets(
            ActivationDisplays.overlayContext(requireNotNull(RippleAccessibilityService.instance))
                .getSystemService(WindowManager::class.java).maximumWindowMetrics.windowInsets) }
        val initial = ActivationGeometry.project(currentSegment, metrics.widthPixels, metrics.heightPixels, metrics.density)
        await(8_000, "The initial legacy geometry is actually laid out") {
            onMain { liveBounds() == Rect(initial.xOffset, initial.yOffset, initial.xOffset + initial.width, initial.yOffset + initial.height) }
        }
        report.put("displayWidthPixels", metrics.widthPixels).put("displayHeightPixels", metrics.heightPixels)
            .put("displayDensityDpi", metrics.densityDpi).put("legacyHeightDp", 0)
            .put("legacyReferenceHeight", 1200).put("legacyHeightPixels", 158)
            .put("legacyProjectedHeightPixels", initial.height)
            .put("mode", if (buttonInsets == android.graphics.Insets.NONE) "gestures" else "buttons")
    }

    @After fun restoreActualEditorAndService() {
        try {
            if (prepared) {
                try {
                    report.put("selector", testName.methodName)
                    File(app.getExternalFilesDir(null), "ripple128-height-ui-${testName.methodName}.json").writeText(report.toString(2))
                    instrumentation.sendStatus(0, Bundle().apply { putString("stream", "ACTIVATION_HEIGHT_EDITOR $report\n") })
                } finally {
                    try {
                        source?.close(); source = null
                        onMain { RippleAccessibilityService.setSettingsVisible(app, false) }
                    } finally {
                        original.forEach { (name, values) ->
                            val edit = app.getSharedPreferences(name, 0).edit().clear()
                            values.forEach { (key, value) -> putValue(edit, key, value) }
                            assertTrue(edit.commit())
                        }
                    }
                }
            }
        } finally {
            if (accessibilitySaved) {
                listOf("enabled_accessibility_services" to savedAccessibilityServices,
                    "accessibility_enabled" to savedAccessibilityEnabled).forEach { (key, value) ->
                    if (value == null || value == "null") shell("settings delete secure $key")
                    else shell("settings put secure $key '${value.replace("'", "'\\''")}'")
                }
            }
        }
    }

    @Test fun legacySavedHeightChangesImmediatelyToConfiguredDpInActualEditorAndLiveWindow() {
        val service = onMain { requireNotNull(RippleAccessibilityService.instance) }
        val metrics = onMain { ActivationDisplays.currentMetrics(app) }
        val stages = JSONArray()
        report.put("heightControlStages", stages)
        for (requestedDp in listOf(60f, ActivationGeometry.MAX_HEIGHT_DP, 60f)) {
            val slider = compose.onNodeWithTag("activation-height-dp").performScrollTo().assertIsDisplayed()
            var accepted = false
            val changedAt = SystemClock.uptimeMillis()
            slider.performSemanticsAction(SemanticsActions.SetProgress) { accepted = it(requestedDp) }
            assertTrue("The actual height slider must accept the dp edit", accepted)
            var laidOutAt = 0L
            val pixels = (requestedDp * metrics.density).roundToInt()
            await(1_000, "Changing height must immediately resize the live overlay to ${requestedDp}dp") {
                val valid = onMain { liveBounds()?.let { it.height() == pixels && it.bottom == metrics.heightPixels } == true }
                if (valid && laidOutAt == 0L) laidOutAt = SystemClock.uptimeMillis()
                valid
            }
            assertTrue("A UI height edit cannot wait for a restart or later display change", laidOutAt - changedAt <= 1_000)
            val saved = onMain { OverlayConfigurationManager(app).getConfig().segments.single() }
            assertEquals(requestedDp, saved.heightDp, .0001f)
            assertEquals(metrics.widthPixels, saved.ruleReferenceWidth)
            assertEquals(metrics.heightPixels, saved.ruleReferenceHeight)
            assertEquals(pixels, saved.height)
            assertEquals(metrics.heightPixels - pixels, saved.yOffset)
            val current = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
            assertEquals("The displayed slider value stays in dp", requestedDp, current, .5f / metrics.density + .01f)
            val projected = ActivationGeometry.project(saved, metrics.widthPixels, metrics.heightPixels, metrics.density)
            val expected = Rect(projected.xOffset, projected.yOffset, projected.xOffset + projected.width, projected.yOffset + projected.height)
            await(1_000, "The actual colored settings preview immediately matches the edited height") {
                onMain { previewViews().singleOrNull()?.let(::bounds) == expected }
            }
            val live = onMain { requireNotNull(liveBounds()) }
            assertEquals(expected, live)
            val flags = onMain { (previewViews().single().layoutParams as WindowManager.LayoutParams).flags }
            assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
            assertSame("Editing height must retain the connected service", service, onMain { RippleAccessibilityService.instance })
            val stage = stages.length()
            screenshot("stage-$stage-${requestedDp.toInt()}dp")
            stages.put(JSONObject().put("requestedDp", requestedDp.toDouble()).put("savedDp", saved.heightDp.toDouble())
                .put("displayedDp", current.toDouble()).put("liveHeightPixels", live.height())
                .put("actualDp", (live.height() / metrics.density).toDouble()).put("liveBounds", live.toShortString())
                .put("actualPreviewBounds", expected.toShortString()).put("immediateResizeMs", laidOutAt - changedAt)
                .put("deadlineMs", 1_000).put("serviceReconnected", false))
        }
        report.put("passed", true)
    }

    private fun liveBounds(): Rect? = RippleAccessibilityService.instance?.activationViews()?.singleOrNull()
        ?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 }?.let(::bounds)

    @Suppress("UNCHECKED_CAST")
    private fun previewViews(): List<View> {
        val service = RippleAccessibilityService.instance ?: return emptyList()
        val helper = RippleAccessibilityService::class.java.getDeclaredField("activationPreviews")
            .apply { isAccessible = true }.get(service)
        return (helper.javaClass.getDeclaredField("views").apply { isAccessible = true }.get(helper) as List<View>).toList()
    }

    private fun bounds(view: View): Rect {
        val location = IntArray(2).also(view::getLocationOnScreen)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    private fun screenshot(suffix: String) {
        val bitmap = requireNotNull(automation.takeScreenshot())
        try {
            File(app.getExternalFilesDir(null), "ripple128-height-ui-${testName.methodName}-$suffix.png").outputStream()
                .use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
        .use { it.bufferedReader().readText() }

    private fun await(timeoutMs: Long, message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(10)
        assertTrue(message, condition())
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
            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
    }
}
