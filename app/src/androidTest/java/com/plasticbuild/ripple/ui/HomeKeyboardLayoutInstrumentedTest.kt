package com.plasticbuild.ripple.ui

import android.app.UiAutomation
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import com.plasticbuild.ripple.FirstRunSetupPreferences
import com.plasticbuild.ripple.InterfaceAnimations
import com.plasticbuild.ripple.SettingsSession
import com.plasticbuild.ripple.ThemeSupport
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Actual main screen and real IME, with no text entered or question submitted.
 * Opt in only on root's prepared synthetic device: -e homeKeyboardLayout synthetic.
 * The test requests activity orientations but never changes system rotation/mode,
 * setup or accessibility. The animation preference and activity request restore.
 */
@RunWith(AndroidJUnit4::class)
class HomeKeyboardLayoutInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val timeout = Timeout(180, TimeUnit.SECONDS)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private var oldAnimations: Any? = null
    private var oldRequestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var prepared = false
    private var setupBefore = false
    private var accessibilityBefore = false
    private var systemDarkBefore = false
    private var rotationBefore = 0
    private var autoRotationBefore = 0
    private val cases = JSONArray()
    private var passed = false

    @Before fun prepare() {
        assumeTrue("Actual main keyboard checks are opt-in on the prepared synthetic device",
            InstrumentationRegistry.getArguments().getString("homeKeyboardLayout") == "synthetic")
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        setupBefore = FirstRunSetupPreferences.completed(app)
        accessibilityBefore = SettingsSession.accessibilityEnabled(app)
        assertTrue("Root must finish synthetic setup before this actual MainActivity test", setupBefore)
        assertTrue("Root must enable synthetic accessibility before this actual MainActivity test", accessibilityBefore)
        systemDarkBefore = ThemeSupport.isDarkConfiguration(app.resources.configuration)
        rotationBefore = Settings.System.getInt(app.contentResolver, Settings.System.USER_ROTATION, 0)
        autoRotationBefore = Settings.System.getInt(app.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
        oldAnimations = app.getSharedPreferences("circle_custom", 0).all[InterfaceAnimations.KEY]
        scenario = ActivityScenario.launch(MainActivity.homeIntent(app))
        scenario!!.onActivity { oldRequestedOrientation = it.requestedOrientation }
        prepared = true
    }

    @After fun restore() {
        if (!prepared) return
        val report = JSONObject().put("schema", 1).put("actualMainActivity", true).put("realIme", true)
            .put("noQuestionSent", true).put("noTextEntered", true).put("expectedCases", 3)
            .put("passed", passed).put("cases", cases)
        try {
            scenario?.onActivity { host ->
                WindowCompat.getInsetsController(host.window, host.window.decorView).hide(WindowInsetsCompat.Type.ime())
                host.window.decorView.clearFocus()
                host.requestedOrientation = oldRequestedOrientation
            }
            instrumentation.runOnMainSync {
                val edit = app.getSharedPreferences("circle_custom", 0).edit()
                when (val value = oldAnimations) {
                    null -> edit.remove(InterfaceAnimations.KEY)
                    is Boolean -> edit.putBoolean(InterfaceAnimations.KEY, value)
                    else -> error("Unexpected animation preference type")
                }
                assertTrue(edit.commit())
            }
            report.put("animationsRestored", app.getSharedPreferences("circle_custom", 0).all[InterfaceAnimations.KEY] == oldAnimations)
                .put("setupUnchanged", FirstRunSetupPreferences.completed(app) == setupBefore)
                .put("accessibilityUnchanged", SettingsSession.accessibilityEnabled(app) == accessibilityBefore)
                .put("systemDarkUnchanged", ThemeSupport.isDarkConfiguration(app.resources.configuration) == systemDarkBefore)
                .put("userRotationUnchanged", Settings.System.getInt(app.contentResolver, Settings.System.USER_ROTATION, 0) == rotationBefore)
                .put("autoRotationUnchanged", Settings.System.getInt(app.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == autoRotationBefore)
            scenario?.onActivity { report.put("activityOrientationRequestRestored", it.requestedOrientation == oldRequestedOrientation) }
            for (key in listOf("animationsRestored", "setupUnchanged", "accessibilityUnchanged", "systemDarkUnchanged",
                "userRotationUnchanged", "autoRotationUnchanged", "activityOrientationRequestRestored"))
                assertTrue("State restoration: $key", report.getBoolean(key))
        } finally {
            try {
                val directory = File(app.filesDir, "validation").apply { mkdirs() }
                File(directory, "ripple126-home-keyboard-layout.json").writeText(report.toString(2))
            } finally { scenario?.close() }
        }
    }

    @Test fun portraitChromeIsStableWhileComposerClearsImeAndNarrowLandscapeCanEdit() {
        orient(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
        // Root's real prepared home is empty. This catches the observed welcome
        // controls being removed by a keyboard-height compact threshold.
        for (label in welcomeLabels) compose.onNodeWithText(label).assertIsDisplayed()
        for (animations in listOf(true, false)) checkCycle("portrait-${if (animations) "animations" else "no-animations"}", animations, stableChrome = true)
        orient(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE)
        checkCycle("landscape-no-animations", animations = false, stableChrome = false)
        assertEquals(3, cases.length())
        passed = true
        instrumentation.sendStatus(0, Bundle().apply {
            putString("homeKeyboardLayout", "3 actual MainActivity show/hide cycles; stable portrait header, model picker attached to composer above native IME, landscape editing, state restored")
        })
    }

    private fun orient(request: Int, expected: Int) {
        scenario!!.onActivity { host ->
            WindowCompat.getInsetsController(host.window, host.window.decorView).hide(WindowInsetsCompat.Type.ime())
            host.window.decorView.clearFocus()
            host.requestedOrientation = request
        }
        compose.waitUntil(12_000) {
            val native = nativeGeometry()
            native.orientation == expected &&
                (if (expected == Configuration.ORIENTATION_PORTRAIT) native.height > native.width else native.width > native.height)
        }
        awaitIme(false)
        compose.onNodeWithTag("home-composer", useUnmergedTree = true).assertIsDisplayed()
    }

    private fun checkCycle(name: String, animations: Boolean, stableChrome: Boolean) {
        instrumentation.runOnMainSync {
            assertTrue(app.getSharedPreferences("circle_custom", 0).edit().putBoolean(InterfaceAnimations.KEY, animations).commit())
        }
        compose.waitForIdle()
        val row = JSONObject().put("name", name).put("animationsPreference", animations)
            .put("stablePortraitChromeRequired", stableChrome)
        cases.put(row) // Retain an attempted case even if an assertion fails below.
        try {
            awaitIme(false)
            val before = snapshot()
            assertPickerAttached("before", before)
            row.put("before", before.json())
            compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("home-composer")), useUnmergedTree = true)
                .assertIsDisplayed().performClick()
            awaitIme(true)
            val open = snapshot()
            assertPickerAttached("open", open)
            row.put("open", open.json())
            assertTrue("Native IME must really be visible", open.native.imeVisible && open.native.imeBottom > 0)
            assertTrue("Composer must clear the true native IME", open.composer.bottom <= open.native.imeTop + 3f)
            assertTrue("Opening IME must move the composer", open.composer.bottom < before.composer.bottom - 8f)
            assertNull("Navigation must occupy no visible height above the keyboard", bounds("home-navigation"))
            val navigationActions = compose.onAllNodes(hasAnyAncestor(hasTestTag("home-navigation")) and hasClickAction(), useUnmergedTree = true)
            for (index in navigationActions.fetchSemanticsNodes().indices) navigationActions[index].assertIsNotDisplayed()
            if (stableChrome) {
                assertStable("header", before.header, open.header)
                assertTrue("Model picker follows composer above IME",
                    abs((requireNotNull(open.picker).top - requireNotNull(before.picker).top) -
                        (open.composer.top - before.composer.top)) <= 3f)
                // The smaller viewport may require scrolling, but opening IME
                // must not remove the welcome actions from the actual layout.
                for (label in welcomeLabels) compose.onNodeWithText(label).assertExists()
                row.put("welcomeActionsRetained", true)
            }
            scenario!!.onActivity { host ->
                WindowCompat.getInsetsController(host.window, host.window.decorView).hide(WindowInsetsCompat.Type.ime())
                host.window.decorView.clearFocus()
            }
            awaitIme(false)
            val closed = snapshot()
            assertPickerAttached("closed", closed)
            row.put("closed", closed.json())
            assertStable("restored composer", before.composer, closed.composer)
            assertStable("restored navigation", before.nav, closed.nav)
            if (stableChrome) {
                assertStable("restored header", before.header, closed.header)
                assertStable("restored model picker", before.picker, closed.picker)
            }
            compose.onNodeWithTag("home-navigation", useUnmergedTree = true).assertIsDisplayed()
            row.put("passed", true)
        } catch (failure: Throwable) {
            row.put("passed", false).put("error", failure.toString())
            throw failure
        }
    }

    /** Wait for native and Compose geometry to settle, not a fixed IME duration. */
    private fun awaitIme(visible: Boolean) {
        var last: Pair<NativeGeometry, Rect>? = null
        var unchangedSince = 0L
        compose.waitUntil(12_000) {
            val native = nativeGeometry()
            val composer = bounds("home-composer") ?: return@waitUntil false
            val nav = bounds("home-navigation")
            val ready = native.imeVisible == visible && (if (visible)
                native.imeBottom > 0 && composer.bottom <= native.imeTop + 3f && nav == null
                else native.imeBottom == 0 && nav != null && nav.height > 0f)
            val pair = native to composer
            val now = SystemClock.uptimeMillis()
            if (!ready || pair != last) { last = pair; unchangedSince = now; false }
            else now - unchangedSince >= 100
        }
        compose.waitForIdle()
    }

    private fun assertPickerAttached(label: String, snapshot: LayoutSnapshot) {
        val picker = snapshot.picker ?: return // Existing very-short landscape visibility rule.
        val composer = snapshot.composer
        assertTrue("$label model picker is inside composer", picker.left >= composer.left - 3f &&
            picker.right <= composer.right + 3f && picker.top >= composer.top - 3f &&
            picker.bottom < composer.bottom)
    }

    private fun assertStable(name: String, before: Rect?, after: Rect?) {
        assertNotNull("$name before", before)
        assertNotNull("$name after", after)
        val a = requireNotNull(before)
        val b = requireNotNull(after)
        for ((label, delta) in listOf("left" to abs(a.left - b.left), "top" to abs(a.top - b.top),
            "right" to abs(a.right - b.right), "bottom" to abs(a.bottom - b.bottom)))
            assertTrue("$name $label moved by $delta px: $a -> $b", delta <= 3f)
    }

    private fun bounds(tag: String): Rect? = compose.onAllNodesWithTag(tag, useUnmergedTree = true)
        .fetchSemanticsNodes().singleOrNull()?.boundsInWindow?.takeIf { it.width > 0f && it.height > 0f }

    private fun snapshot() = LayoutSnapshot(nativeGeometry(), requireNotNull(bounds("home-composer")),
        bounds("home-header"), bounds("home-model-picker"), bounds("home-navigation"))

    private val welcomeLabels = listOf("Explain something", "Translate text", "PDF tools")

    private fun nativeGeometry(): NativeGeometry {
        var answer: NativeGeometry? = null
        scenario!!.onActivity { host ->
            val decor = host.window.decorView
            val insets = ViewCompat.getRootWindowInsets(decor)
            answer = NativeGeometry(decor.width, decor.height, insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0,
                insets?.isVisible(WindowInsetsCompat.Type.ime()) == true, host.resources.configuration.orientation)
        }
        return requireNotNull(answer)
    }

    private data class NativeGeometry(val width: Int, val height: Int, val imeBottom: Int, val imeVisible: Boolean, val orientation: Int) {
        val imeTop get() = height - imeBottom
        fun json() = JSONObject().put("windowWidth", width).put("windowHeight", height).put("imeBottom", imeBottom)
            .put("imeTop", imeTop).put("imeVisible", imeVisible).put("orientation", orientation)
    }

    private data class LayoutSnapshot(val native: NativeGeometry, val composer: Rect, val header: Rect?, val picker: Rect?, val nav: Rect?) {
        fun json(): JSONObject = JSONObject().put("native", native.json()).put("composer", composer.json())
            .put("header", header?.json() ?: JSONObject.NULL).put("modelPicker", picker?.json() ?: JSONObject.NULL)
            .put("navigation", nav?.json() ?: JSONObject.NULL)
    }
}

private fun Rect.json() = JSONObject().put("left", left).put("top", top).put("right", right).put("bottom", bottom)
