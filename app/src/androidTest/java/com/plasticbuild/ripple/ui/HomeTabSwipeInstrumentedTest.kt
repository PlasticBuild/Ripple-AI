package com.plasticbuild.ripple.ui

import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import com.plasticbuild.ripple.LocalInterfaceAnimations
import com.plasticbuild.ripple.LocalInterfaceTheme
import com.plasticbuild.ripple.ThemeStyle
import java.io.File
import kotlin.math.abs

/** Actual production tab strip and real Compose pager with synthetic page bodies.
 * No chat, models, accessibility binding, popup acknowledgement or saved files.
 */
@RunWith(AndroidJUnit4::class)
class HomeTabSwipeInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val testName = TestName()
    private var style by mutableStateOf(ThemeStyle.CLASSIC)
    private var labels by mutableStateOf(true)
    private var swipeEnabled by mutableStateOf(true)
    private lateinit var pager: PagerState
    private lateinit var scope: CoroutineScope
    private val tabClicks = mutableListOf<Int>()
    private val cases = JSONArray()
    private val report = JSONObject().put("passed", false).put("cases", cases)
        .put("scope", "Actual HomePageNavigation used by HomeApp, real HorizontalPager and physical touch injection; page bodies are synthetic and no full HomeApp or providers are started")

    @Before fun showActualNavigationWithSyntheticPages() {
        compose.setContent {
            val state = rememberPagerState(initialPage = 1, pageCount = { 3 })
            val coroutineScope = rememberCoroutineScope()
            SideEffect { pager = state; scope = coroutineScope }
            CompositionLocalProvider(LocalInterfaceTheme provides style, LocalInterfaceAnimations provides false) {
                MaterialTheme {
                    Column(Modifier.widthIn(max = 420.dp).fillMaxSize()) {
                        HorizontalPager(state, Modifier.weight(1f).testTag("synthetic-home-pages")) { page ->
                            Text("SYNTHETIC HOME PAGE $page", Modifier.fillMaxSize())
                        }
                        HomePageNavigation(state, labels, compactHeight = false, enabled = swipeEnabled, onSelect = { page ->
                            tabClicks += page
                            coroutineScope.launch { state.scrollToPage(page) }
                        })
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @After fun saveActualGestureEvidence() {
        report.put("selector", testName.methodName)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        File(instrumentation.targetContext.getExternalFilesDir(null), "ripple128-home-tabs-${testName.methodName}.json").writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "HOME_TAB_SWIPE $report\n") })
    }

    @Test fun swipesBeginningOnEveryTabDriveTheActualPagerBeforeReleaseAcrossThemesAndLabels() {
        for (theme in ThemeStyle.entries) for (showLabels in listOf(true, false)) {
            for ((label, direction, destination) in listOf(Triple("History", 1, 0), Triple("Chat", -1, 2), Triple("Snapshots", 1, 0))) {
                reset(theme, showLabels)
                val bar = compose.onNodeWithTag("home-tab-swipe")
                val barBounds = bar.fetchSemanticsNode().boundsInRoot
                val tabBounds = tab(label).fetchSemanticsNode().boundsInRoot
                val start = Offset(tabBounds.center.x - barBounds.left, tabBounds.center.y - barBounds.top)
                val end = Offset(if (direction > 0) barBounds.width - 4f else 4f, start.y)
                val middle = Offset((start.x + end.x) / 2f, start.y)
                val tailPoints = (1..5).map { middle + (end - middle) * (it / 5f) }
                val requestedTailSpeedDpPerSecond = abs(end.x - middle.x) / compose.density.density / .040f
                val attempt = JSONObject().put("theme", theme.id).put("labels", showLabels).put("startTab", label)
                    .put("direction", if (direction > 0) "right" else "left").put("expectedPage", destination)
                    .put("passed", false).put("phase", "before-down").put("barBounds", barBounds.toString())
                    .put("startX", start.x.toDouble()).put("middleX", middle.x.toDouble()).put("endX", end.x.toDouble())
                    .put("y", start.y.toDouble()).put("density", compose.density.density.toDouble())
                    .put("requestedTailSpacingMs", 8).put("requestedTailDurationMs", 40)
                    .put("requestedTailSpeedDpPerSecond", requestedTailSpeedDpPerSecond.toDouble())
                    .put("flingThresholdDpPerSecond", 400).put("velocityEvidence", "Requested input trajectory; not a production callback velocity")
                    .put("requestedTailPoints", JSONArray().apply {
                        tailPoints.forEachIndexed { index, point ->
                            put(JSONObject().put("relativeTimeMs", (index + 1) * 8)
                                .put("x", point.x.toDouble()).put("y", point.y.toDouble()))
                        }
                    })
                cases.put(attempt)
                var held = false
                var observedPosition = 1f
                try {
                    assertTrue("The requested release tail must exceed the production fling threshold", requestedTailSpeedDpPerSecond > 400f)
                    bar.performTouchInput { down(start); moveTo(middle, delayMillis = 80) }
                    held = true
                    attempt.put("phase", "held-state-check")
                    compose.runOnIdle {
                        observedPosition = pager.currentPage + pager.currentPageOffsetFraction
                        attempt.put("positionWhilePointerDown", observedPosition.toDouble())
                        assertTrue("A swipe starting on $label must move the actual pager while the finger remains down", abs(observedPosition - 1f) > .015f)
                        assertTrue("Pager motion follows the horizontal finger direction", if (direction > 0) observedPosition < 1f else observedPosition > 1f)
                        assertTrue(pager.isScrollInProgress)
                        assertTrue("Dragging must cancel the pressed tab's click", tabClicks.isEmpty())
                    }
                    attempt.put("phase", "release-tail").put("positionWhilePointerDown", observedPosition.toDouble())
                    // A sparse MOVE then UP does not supply enough recent points
                    // for Compose's velocity tracker after the held-state check.
                    bar.performTouchInput {
                        tailPoints.forEach { moveTo(it, delayMillis = 8) }
                        up()
                    }
                    held = false
                    attempt.put("phase", "awaiting-page")
                    recordPagerState(attempt, "pagerAfterUp")
                    awaitPage(destination)
                    compose.runOnIdle { assertTrue("Completing a swipe cannot also activate a tab click", tabClicks.isEmpty()) }
                    tab(listOf("History", "Chat", "Snapshots")[destination]).assertIsSelected()
                    attempt.put("settledPage", destination).put("tabClickDispatched", false).put("phase", "complete").put("passed", true)
                } catch (failure: Throwable) {
                    attempt.put("failedPhase", attempt.getString("phase")).put("phase", "failed")
                        .put("failure", "${failure.javaClass.simpleName}: ${failure.message}")
                    runCatching { recordPagerState(attempt, "pagerAtFailure") }
                        .onFailure { attempt.put("stateObservationError", "${it.javaClass.simpleName}: ${it.message}") }
                    throw failure
                } finally {
                    if (held) bar.performTouchInput { up() }
                }
            }
            screenshot("${theme.id}-${if (showLabels) "labels" else "icons"}")
        }
        report.put("actualContinuousDragCases", cases.length()).put("passed", true)
    }

    @Test fun tabTapsRemainSelectableWhileVerticalAndDisabledHorizontalDragsDoNotChangePages() {
        for (theme in ThemeStyle.entries) for (showLabels in listOf(true, false)) {
            reset(theme, showLabels)
            for ((index, label) in listOf("History", "Chat", "Snapshots").withIndex()) {
                tab(label).performClick()
                awaitPage(index)
                tab(label).assertIsSelected()
            }
            compose.runOnIdle { assertEquals(listOf(0, 1, 2), tabClicks.toList()) }
            reset(theme, showLabels)
            val bar = compose.onNodeWithTag("home-tab-swipe")
            val bounds = bar.fetchSemanticsNode().boundsInRoot
            val chat = tab("Chat").fetchSemanticsNode().boundsInRoot
            val start = Offset(chat.center.x - bounds.left, chat.center.y - bounds.top)
            bar.performTouchInput { swipe(start, start - Offset(0f, 100f), durationMillis = 200) }
            awaitPage(1)
            compose.runOnIdle { assertTrue("Vertical movement must neither swipe pages nor click a tab", tabClicks.isEmpty()) }
            compose.runOnIdle { swipeEnabled = false }
            bar.performTouchInput { swipe(start, Offset(4f, start.y), durationMillis = 100) }
            awaitPage(1)
            compose.runOnIdle { assertTrue("A disabled tab swipe cannot move pages or become a click", tabClicks.isEmpty()) }
            tab("Snapshots").performClick()
            awaitPage(2)
            compose.runOnIdle { assertEquals(listOf(2), tabClicks.toList()) }
            cases.put(JSONObject().put("theme", theme.id).put("labels", showLabels).put("tapDestinations", JSONArray(listOf(0, 1, 2)))
                .put("verticalDragKeptPage", true).put("disabledDragKeptPage", true).put("disabledSwipeStillAllowsTabTap", true))
        }
        report.put("passed", true)
    }

    @Test fun slowTabDragsSettleFromActualPositionAfterAnOppositeBodySwipe() {
        for (theme in ThemeStyle.entries) for (showLabels in listOf(true, false)) {
            for (direction in listOf(-1, 1)) for (crossMidpoint in listOf(true, false)) {
                reset(theme, showLabels)
                // Seed the real pager's private pointer history with an opposite
                // body gesture, then recenter without another pointer gesture.
                val body = compose.onNodeWithTag("synthetic-home-pages")
                body.performTouchInput {
                    if (direction < 0) swipeRight(durationMillis = 150) else swipeLeft(durationMillis = 150)
                }
                val bodyDestination = if (direction < 0) 0 else 2
                awaitPage(bodyDestination)
                compose.runOnIdle { scope.launch { pager.scrollToPage(1) } }
                awaitPage(1)

                val bar = compose.onNodeWithTag("home-tab-swipe")
                val bounds = bar.fetchSemanticsNode().boundsInRoot
                val start = Offset(if (direction < 0) bounds.width - 8f else 8f, bounds.height / 2f)
                val distance = bounds.width * if (crossMidpoint) .72f else .20f
                val end = start + Offset(direction * distance, 0f)
                var held = false
                var positionBeforeRelease = 1f
                try {
                    bar.performTouchInput {
                        down(start)
                        for (step in 1..20) moveTo(start + (end - start) * (step / 20f), delayMillis = 50)
                        // Fresh stationary samples make the release velocity low;
                        // the expected result is based on position, not a fling.
                        repeat(4) { moveTo(end, delayMillis = 100) }
                    }
                    held = true
                    compose.runOnIdle {
                        positionBeforeRelease = pager.currentPage + pager.currentPageOffsetFraction
                        assertTrue("The actual bar drag must move in its own direction", if (direction < 0) positionBeforeRelease > 1f else positionBeforeRelease < 1f)
                        assertTrue("The test must physically ${if (crossMidpoint) "cross" else "stay inside"} the page midpoint",
                            if (crossMidpoint) abs(positionBeforeRelease - 1f) > .5f else abs(positionBeforeRelease - 1f) < .5f)
                        assertTrue(pager.isScrollInProgress)
                        assertTrue(tabClicks.isEmpty())
                    }
                    bar.performTouchInput { up() }
                    held = false
                    val destination = if (!crossMidpoint) 1 else if (direction < 0) 2 else 0
                    awaitPage(destination)
                    compose.runOnIdle { assertTrue("Dragging cannot dispatch a tab click", tabClicks.isEmpty()) }
                    cases.put(JSONObject().put("theme", theme.id).put("labels", showLabels)
                        .put("bodySwipeDestination", bodyDestination).put("barDirection", if (direction < 0) "left" else "right")
                        .put("crossedMidpoint", crossMidpoint).put("positionBeforeRelease", positionBeforeRelease.toDouble())
                        .put("settledPage", destination).put("tabClickDispatched", false))
                } finally { if (held) bar.performTouchInput { up() } }
            }
        }
        report.put("oppositeBodyThenSlowBarCases", cases.length()).put("passed", true)
    }

    private fun reset(theme: ThemeStyle, showLabels: Boolean) {
        compose.runOnIdle {
            style = theme; labels = showLabels; swipeEnabled = true; tabClicks.clear()
            scope.launch { pager.scrollToPage(1) }
        }
        awaitPage(1)
        compose.waitForIdle()
    }

    private fun awaitPage(page: Int) {
        compose.waitUntil(5_000) { pager.settledPage == page && !pager.isScrollInProgress }
        compose.runOnIdle { assertEquals(page, pager.currentPage); assertEquals(0f, pager.currentPageOffsetFraction, .001f) }
    }

    private fun recordPagerState(attempt: JSONObject, key: String) {
        compose.runOnUiThread {
            attempt.put(key, JSONObject().put("testClockMs", compose.mainClock.currentTime)
                .put("currentPage", pager.currentPage).put("settledPage", pager.settledPage)
                .put("offsetFraction", pager.currentPageOffsetFraction.toDouble())
                .put("position", (pager.currentPage + pager.currentPageOffsetFraction).toDouble())
                .put("scrollInProgress", pager.isScrollInProgress).put("tabClicks", JSONArray(tabClicks.toList())))
        }
    }

    private fun tab(label: String) = compose.onNode((hasText(label) or hasContentDescription(label)) and hasClickAction())

    private fun screenshot(suffix: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.getExternalFilesDir(null), "ripple128-home-tabs-${testName.methodName}-$suffix.png").outputStream()
                .use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
}
