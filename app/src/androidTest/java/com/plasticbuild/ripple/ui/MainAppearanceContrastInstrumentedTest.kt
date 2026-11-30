package com.plasticbuild.ripple.ui

import android.app.UiAutomation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.graphics.ColorUtils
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
import com.plasticbuild.ripple.*
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch

/** Actual main/settings/native text pixels. Root provisions system-mode runs.
 * Opt in with -e mainContrast synthetic -e expectedSystemDark true|false.
 * Optional -e contrastWallpaper opposite uses guarded real static wallpaper backups/restoration.
 * No question is sent, and appearance choices are restored.
 */
@RunWith(AndroidJUnit4::class)
class MainAppearanceContrastInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val timeout = Timeout(240, TimeUnit.SECONDS)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val previous = linkedMapOf<String, Any?>()
    private var scenario: ActivityScenario<MainActivity>? = null
    private var activity: MainActivity? = null
    private var prepared = false
    private val rows = JSONArray()
    private var passed = false
    private var systemDark = false
    private var wallpaperFixture: ContrastWallpaperFixture? = null

    @Before fun prepare() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Only Ripple's synthetic device may run the actual main contrast matrix",
            arguments.getString("mainContrast") == "synthetic")
        val expected = arguments.getString("expectedSystemDark")
        assertTrue("Root must bind this run to its actual system mode", expected in setOf("true", "false"))
        systemDark = ThemeSupport.isDarkConfiguration(app.resources.configuration)
        assertEquals(expected!!.toBoolean(), systemDark)
        automation // Keep the real accessibility service available during instrumentation.
        assertTrue("Finish the synthetic device's setup before inspecting its main UI", FirstRunSetupPreferences.completed(app))
        assertTrue("Enable the real synthetic accessibility service before this check", SettingsSession.accessibilityEnabled(app))
        val prefs = app.getSharedPreferences("circle_custom", 0)
        listOf(InterfaceTheme.KEY, AppearancePreferences.MODE_KEY, AppearancePreferences.MATERIAL_YOU_KEY,
            AppearancePreferences.ACCENT_KEY).forEach { previous[it] = prefs.all[it] }
        prepared = true
        val wallpaper = arguments.getString("contrastWallpaper")
        assertTrue("Wallpaper provisioning must be explicitly opposite or absent", wallpaper == null || wallpaper == "opposite")
        if (wallpaper == "opposite") {
            wallpaperFixture = ContrastWallpaperFixture(app, automation, systemDark)
            wallpaperFixture!!.provision()
        }
        scenario = ActivityScenario.launch(MainActivity.homeIntent(app))
        scenario!!.onActivity { activity = it }
    }

    @After fun restore() {
        if (!prepared) return
        var restoreFailure: Throwable? = null
        try {
            try { wallpaperFixture?.restore() } catch (failure: Throwable) { restoreFailure = failure }
            val report = JSONObject().put("schema", 1).put("actual_main_activity", true).put("system_dark", systemDark)
                .put("wallpaper_changed_by_test", wallpaperFixture?.evidence?.optBoolean("changed") == true)
                .put("wallpaper_fixture", wallpaperFixture?.evidence ?: JSONObject.NULL).put("no_question_sent", true)
                .put("expected_cases", 18).put("cases", rows).put("passed", passed)
            val directory = File(app.filesDir, "validation").apply { mkdirs() }
            File(directory, "ripple126-main-contrast-${if (systemDark) "system-dark" else "system-light"}.json")
                .writeText(report.toString(2))
            instrumentation.runOnMainSync {
                val edit = app.getSharedPreferences("circle_custom", 0).edit()
                previous.forEach { (key, value) -> when (value) {
                    null -> edit.remove(key)
                    is String -> edit.putString(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    is Int -> edit.putInt(key, value)
                    else -> error("Unexpected appearance preference type")
                } }
                assertTrue(edit.commit())
            }
        } finally { scenario?.close() }
        restoreFailure?.let { throw it }
    }

    @Test fun mainSettingsAndNativeLabelsStayReadableAcrossEveryStyleModeAndColorSource() {
        for (materialYou in listOf(true, false)) for (style in ThemeStyle.entries) for (mode in AppearanceMode.entries) {
            val name = "${if (systemDark) "night" else "day"}-${style.id}-${mode.id}-${if (materialYou) "system-colors" else "custom"}"
            instrumentation.runOnMainSync {
                val prefs = app.getSharedPreferences("circle_custom", 0)
                assertTrue(prefs.edit().putString(InterfaceTheme.KEY, style.id).putString(AppearancePreferences.MODE_KEY, mode.id)
                    .putBoolean(AppearancePreferences.MATERIAL_YOU_KEY, materialYou)
                    .putInt(AppearancePreferences.ACCENT_KEY, 0xff007a9a.toInt()).commit())
            }
            compose.waitForIdle()
            val row = JSONObject().put("style", style.id).put("mode", mode.id).put("material_you", materialYou)
            scenario!!.onActivity { host ->
                activity = host
                assertFalse("Platform Force Dark must not transform Ripple's manually selected palette", host.window.decorView.isForceDarkAllowed)
                assertEquals(mode.isDark(systemDark), ThemeSupport.isDark(host))
            }
            val title = compose.onNodeWithText("ripple", useUnmergedTree = true).assertIsDisplayed()
            row.put("main", paintedText(name + "-main", listOf(composeReference(title, "ripple"))))
            val pdfAction = compose.onNodeWithText("PDF tools", useUnmergedTree = true).assertIsDisplayed()
            row.put("welcome_action", paintedText(name + "-welcome-action", listOf(composeReference(pdfAction, "PDF tools"))))
            compose.onNodeWithContentDescription("Settings").performClick()
            val settingsTitle = compose.onNodeWithText("Settings", useUnmergedTree = true).assertIsDisplayed()
            row.put("settings", paintedText(name + "-settings", listOf(composeReference(settingsTitle, "Settings"))))
            compose.onNodeWithText("About Ripple").performScrollTo().performClick()
            val aboutTitle = compose.onNodeWithText("About Ripple", useUnmergedTree = true).assertIsDisplayed()
            row.put("native_settings", paintedText(name + "-native", listOf(nativePrivacyReference(), composeReference(aboutTitle, "About Ripple"))))
            rows.put(row)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
        }
        assertEquals(18, rows.length())
        passed = true
        instrumentation.sendStatus(0, Bundle().apply { putString("mainContrast", "18 real MainActivity cases; painted Compose/native text contrast and Force Dark opt-out; systemDark=$systemDark") })
    }

    private fun composeBounds(node: SemanticsNodeInteraction): Rect {
        val bounds = node.fetchSemanticsNode().boundsInWindow
        val offset = IntArray(2)
        instrumentation.runOnMainSync {
            val decor = requireNotNull(activity).window.decorView
            val inWindow = IntArray(2)
            decor.getLocationOnScreen(offset); decor.getLocationInWindow(inWindow)
            offset[0] -= inWindow[0]; offset[1] -= inWindow[1]
        }
        return Rect(bounds.left.toInt() + offset[0], bounds.top.toInt() + offset[1],
            bounds.right.toInt() + offset[0], bounds.bottom.toInt() + offset[1])
    }

    private data class TextReference(val label: String, val bounds: Rect, val bitmap: Bitmap)

    /** Independent glyph mask from the real current layout, not from an earlier screen capture. */
    private fun composeReference(node: SemanticsNodeInteraction, label: String): TextReference {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        assertEquals(1, layouts.size)
        val layout = layouts.single()
        assertEquals(label, layout.layoutInput.text.text)
        val bounds = composeBounds(node)
        val bitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        instrumentation.runOnMainSync {
            layout.multiParagraph.paint(androidx.compose.ui.graphics.Canvas(bitmap.asImageBitmap()),
                color = androidx.compose.ui.graphics.Color(ThemeSupport.settingsText(requireNotNull(activity))))
        }
        return TextReference(label, bounds, bitmap)
    }

    private fun nativePrivacyReference(): TextReference {
        val accessibleBounds = nativePrivacyBounds()
        var answer: TextReference? = null
        compose.waitUntil(8_000) {
            instrumentation.runOnMainSync {
                var visited = 0
                fun visit(view: View, depth: Int) {
                    if (++visited > 1200 || depth > 32 || answer != null) return
                    if (view is TextView && view.isShown && view.text.toString().startsWith("About & privacy")) {
                        val layout = view.layout ?: return
                        val location = IntArray(2).also(view::getLocationOnScreen)
                        val bounds = Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
                        val visible = Rect()
                        if (!view.getGlobalVisibleRect(visible) || visible != bounds || bounds != accessibleBounds) return
                        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                        val canvas = android.graphics.Canvas(bitmap)
                        canvas.translate((view.compoundPaddingLeft - view.scrollX).toFloat(),
                            (view.baseline - layout.getLineBaseline(0)).toFloat())
                        layout.draw(canvas) // Glyphs only: excludes background, border and previous pages.
                        answer = TextReference(view.text.toString(), bounds, bitmap)
                        return
                    }
                    if (view is ViewGroup) for (index in 0 until minOf(view.childCount, 80)) visit(view.getChildAt(index), depth + 1)
                }
                visit(requireNotNull(activity).window.decorView, 0)
            }
            answer != null
        }
        return requireNotNull(answer)
    }

    /** Request two real draws; screenshot matching below also waits for compositor publication. */
    private fun synchronizeFrame() {
        val drawn = CountDownLatch(1)
        var decor: View? = null
        var listener: ViewTreeObserver.OnDrawListener? = null
        instrumentation.runOnMainSync {
            val view = requireNotNull(activity).window.decorView
            decor = view
            var draws = 0
            listener = ViewTreeObserver.OnDrawListener {
                draws++
                if (draws >= 2) view.post { drawn.countDown() }
                else view.postInvalidateOnAnimation()
            }
            view.viewTreeObserver.addOnDrawListener(listener)
            view.postInvalidateOnAnimation()
        }
        try { assertTrue("Current page never produced two real draws", drawn.await(3, TimeUnit.SECONDS)) }
        finally {
            instrumentation.runOnMainSync {
                decor?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(listener)
            }
        }
    }

    private fun shapeMatch(screenshot: Bitmap, reference: TextReference): JSONObject {
        val bounds = reference.bounds
        val points = mutableListOf<Pair<Int, Int>>()
        val clearPoints = mutableListOf<Pair<Int, Int>>()
        for (y in 0 until reference.bitmap.height) for (x in 0 until reference.bitmap.width)
            if (Color.alpha(reference.bitmap.getPixel(x, y)) >= 250) points += x to y
        // Clear pixels away from anti-aliased edges reject a blank same-colored backing.
        for (y in 2 until reference.bitmap.height - 2 step 3) for (x in 2 until reference.bitmap.width - 2 step 3) {
            var clear = true
            for (dy in -2..2) for (dx in -2..2)
                if (Color.alpha(reference.bitmap.getPixel(x + dx, y + dy)) != 0) clear = false
            if (clear) clearPoints += x to y
        }
        assertTrue("Expected label has no solid reference glyphs: ${reference.label}", points.size >= 12)
        assertTrue("Expected label has no independent background shape: ${reference.label}", clearPoints.size >= 12)
        val ink = intArrayOf(0)
        instrumentation.runOnMainSync { ink[0] = ThemeSupport.settingsText(requireNotNull(activity)) }
        var best = 0
        var bestX = 0
        var bestY = 0
        var bestClear = 0
        // Fractional Compose placement and software/hardware font rasterization may differ by a pixel.
        for (dy in -2..2) for (dx in -2..2) {
            var matches = 0
            var clearMatches = 0
            for ((x, y) in points) {
                val screenX = bounds.left + x + dx
                val screenY = bounds.top + y + dy
                if (screenX !in 0 until screenshot.width || screenY !in 0 until screenshot.height) continue
                val pixel = screenshot.getPixel(screenX, screenY)
                if (kotlin.math.abs(Color.red(pixel) - Color.red(ink[0])) <= 8 &&
                    kotlin.math.abs(Color.green(pixel) - Color.green(ink[0])) <= 8 &&
                    kotlin.math.abs(Color.blue(pixel) - Color.blue(ink[0])) <= 8) matches++
            }
            for ((x, y) in clearPoints) {
                val screenX = bounds.left + x + dx
                val screenY = bounds.top + y + dy
                if (screenX !in 0 until screenshot.width || screenY !in 0 until screenshot.height) continue
                val pixel = screenshot.getPixel(screenX, screenY)
                if (maxOf(kotlin.math.abs(Color.red(pixel) - Color.red(ink[0])),
                        kotlin.math.abs(Color.green(pixel) - Color.green(ink[0])),
                        kotlin.math.abs(Color.blue(pixel) - Color.blue(ink[0]))) > 32) clearMatches++
            }
            if (matches > best || matches == best && clearMatches > bestClear) {
                best = matches; bestClear = clearMatches; bestX = dx; bestY = dy
            }
        }
        val ratio = best.toDouble() / points.size
        val clearRatio = bestClear.toDouble() / clearPoints.size
        return JSONObject().put("label", reference.label).put("bounds", bounds.toShortString())
            .put("reference_glyph_pixels", points.size).put("matching_glyph_pixels", best).put("match_ratio", ratio)
            .put("reference_background_pixels", clearPoints.size).put("matching_background_pixels", bestClear)
            .put("background_match_ratio", clearRatio).put("offset_x", bestX).put("offset_y", bestY)
            .put("shape_verified", ratio >= .90 && clearRatio >= .95)
    }

    @Suppress("DEPRECATION")
    private fun nativePrivacyBounds(): Rect {
        var answer: Rect? = null
        compose.waitUntil(8_000) {
            val root = automation.rootInActiveWindow ?: return@waitUntil false
            var visited = 0
            fun visit(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int) {
                if (++visited > 600 || depth > 24 || answer != null) return
                if (node.packageName?.toString() == app.packageName && node.isVisibleToUser &&
                    node.text?.toString()?.startsWith("About & privacy") == true) {
                    answer = Rect().also(node::getBoundsInScreen); return
                }
                for (index in 0 until minOf(node.childCount, 80)) {
                    val child = node.getChild(index) ?: continue
                    try { visit(child, depth + 1) } finally { child.recycle() }
                }
            }
            try { visit(root, 0) } finally { root.recycle() }
            answer != null
        }
        return requireNotNull(answer)
    }

    /** Require current-label glyph shapes and real contrast in the same accepted screenshot. */
    private fun paintedText(name: String, references: List<TextReference>): JSONObject {
        val bounds = references.first().bounds
        var accepted: Bitmap? = null
        var evidence = JSONObject()
        val ink = intArrayOf(0)
        instrumentation.runOnMainSync { ink[0] = ThemeSupport.settingsText(requireNotNull(activity)) }
        try {
            synchronizeFrame()
            val directory = File(app.filesDir, "validation").apply { mkdirs() }
            references.forEachIndexed { index, reference ->
                File(directory, "ripple126-main-contrast-$name-reference-$index.png").outputStream().use {
                    assertTrue(reference.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
            compose.waitUntil(8_000) {
                val bitmap = automation.takeScreenshot() ?: return@waitUntil false
                val crop = Rect(bounds)
                val complete = Rect(0, 0, bitmap.width, bitmap.height).contains(crop) && crop.width() > 8 && crop.height() > 8
                if (!complete) { bitmap.recycle(); return@waitUntil false }
                val histogram = mutableMapOf<Int, Int>()
                var glyphPixels = 0
                var foreground = ink[0]
                var nearestInkDistance = Int.MAX_VALUE
                for (y in crop.top until crop.bottom) for (x in crop.left until crop.right) {
                    val pixel = bitmap.getPixel(x, y)
                    val distance = kotlin.math.abs(Color.red(pixel) - Color.red(ink[0])) +
                        kotlin.math.abs(Color.green(pixel) - Color.green(ink[0])) +
                        kotlin.math.abs(Color.blue(pixel) - Color.blue(ink[0]))
                    if (distance < nearestInkDistance) { foreground = pixel; nearestInkDistance = distance }
                    val bucket = Color.rgb(Color.red(pixel) and 0xfc, Color.green(pixel) and 0xfc, Color.blue(pixel) and 0xfc)
                    // Solid glyphs can be the largest bucket in a tight text bound.
                    // Exclude near-ink pixels when identifying its painted backing.
                    if (maxOf(kotlin.math.abs(Color.red(pixel) - Color.red(ink[0])),
                            kotlin.math.abs(Color.green(pixel) - Color.green(ink[0])),
                            kotlin.math.abs(Color.blue(pixel) - Color.blue(ink[0]))) > 32)
                        histogram[bucket] = (histogram[bucket] ?: 0) + 1
                    if (kotlin.math.abs(Color.red(pixel) - Color.red(ink[0])) <= 8 &&
                        kotlin.math.abs(Color.green(pixel) - Color.green(ink[0])) <= 8 &&
                        kotlin.math.abs(Color.blue(pixel) - Color.blue(ink[0])) <= 8) glyphPixels++
                }
                val background = histogram.maxByOrNull { it.value }?.key ?: ink[0]
                val contrast = ColorUtils.calculateContrast(foreground, background)
                val shapes = JSONArray()
                var correctPage = true
                references.forEachIndexed { index, reference ->
                    val shape = shapeMatch(bitmap, reference).put("reference_png", "ripple126-main-contrast-$name-reference-$index.png")
                    shapes.put(shape)
                    correctPage = correctPage && shape.getBoolean("shape_verified")
                }
                evidence = JSONObject().put("bounds", crop.toShortString()).put("glyph_pixels", glyphPixels)
                    .put("expected_ink", "#%08X".format(ink[0])).put("foreground", "#%08X".format(foreground))
                    .put("painted_background", "#%08X".format(background))
                    .put("contrast", contrast).put("complete_text_region_visible", complete)
                    .put("frame_synchronized", true).put("reference_shapes", shapes).put("glyph_shape_verified", correctPage)
                if (correctPage && glyphPixels >= 12 && contrast >= 4.5) { accepted = bitmap; true }
                else { bitmap.recycle(); false }
            }
        } catch (failure: Throwable) {
            val directory = File(app.filesDir, "validation").apply { mkdirs() }
            automation.takeScreenshot()?.let { bitmap -> try {
                File(directory, "ripple126-main-contrast-failure-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally { bitmap.recycle() } }
            File(directory, "ripple126-main-contrast-failure-$name.json").writeText(evidence.put("error", failure.toString()).toString(2))
            throw failure
        } finally { references.forEach { it.bitmap.recycle() } }
        val bitmap = requireNotNull(accepted)
        try {
            val file = File(app.filesDir, "validation/ripple126-main-contrast-$name.png")
            file.parentFile!!.mkdirs(); file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            return evidence.put("png", file.name).put("painted_text_verified", true)
        } finally { bitmap.recycle() }
    }
}
