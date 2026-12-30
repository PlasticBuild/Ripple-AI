package com.plasticbuild.ripple

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.plasticbuild.ripple.maps.DefaultMapsApp
import com.plasticbuild.ripple.maps.MapsAppChooser
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MapsPickerFixTest {
    @get:Rule val compose = createComposeRule()

    @Test fun mapCardOpensSelectedAppAndReusesItAfterReturn() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        org.junit.Assume.assumeTrue(BuildConfig.DEBUG && app.packageName == "com.plasticbuild.ripple.app.fix85qa")
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val handler = args.getString("assistantMapsPackage").orEmpty()
        org.junit.Assume.assumeTrue(!handler.isNullOrBlank())
        val installed = DefaultMapsApp.installed(app)
        org.junit.Assert.assertTrue("Missing geo handler $handler", installed.any { it.packageName == handler })
        val previous = DefaultMapsApp.selected(app)
        val place = com.plasticbuild.ripple.maps.MapPlace(48.8584, 2.2945, "Synthetic cafe in Paris")
        var host: android.app.Activity? = null
        fun awaitPackage(name: String) {
            val end = android.os.SystemClock.elapsedRealtime() + 20_000
            while (android.os.SystemClock.elapsedRealtime() < end) {
                if (instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() == name) return
                android.os.SystemClock.sleep(200)
            }
            org.junit.Assert.fail("Did not reach $name")
        }
        try {
            DefaultMapsApp.select(app, "invalid.missing.maps")
            compose.setContent {
                host = generateSequence(androidx.compose.ui.platform.LocalView.current.context) {
                    (it as? android.content.ContextWrapper)?.baseContext
                }.filterIsInstance<android.app.Activity>().first()
                com.plasticbuild.ripple.maps.ChatPlaceMap(listOf(place), deviceLocation = true)
            }
            repeat(2) { attempt ->
                compose.onNodeWithText("Open in maps app").performClick()
                if (attempt == 0) {
                    compose.waitUntil(15_000) {
                        compose.onAllNodesWithTag("maps-app-$handler").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                    }
                    compose.onNodeWithTag("maps-app-$handler").performScrollTo().performClick()
                }
                awaitPackage(requireNotNull(handler))
                assertEquals(handler, DefaultMapsApp.selected(app))
                instrumentation.runOnMainSync {
                    app.getSystemService(android.app.ActivityManager::class.java).appTasks
                        .first { it.taskInfo?.taskId == requireNotNull(host).taskId }.moveToFront()
                }
                awaitPackage(app.packageName)
                compose.waitUntil(15_000) {
                    compose.onAllNodesWithText(place.label).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.onNodeWithText(place.label).assertIsDisplayed()
                compose.onNodeWithText("Choose maps app").assertDoesNotExist()
            }
        } finally { DefaultMapsApp.select(app, previous) }
    }

    @Test fun eachMapRowCanBeSelectedEvenWhenLabelsRepeat() {
        var chosen = ""
        val apps = listOf(DefaultMapsApp.App("qa.first", "Maps"), DefaultMapsApp.App("qa.second", "Maps"))
        compose.setContent {
            var open by remember { mutableStateOf(true) }
            if (open) MapsAppChooser(apps, "", onDismiss = { open = false }, onChoose = {
                chosen = it
                open = false
            })
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("maps-app-qa.second").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithText("qa.first").assertIsDisplayed()
        compose.onNodeWithText("qa.second").assertIsDisplayed()
        compose.onNodeWithTag("maps-app-qa.second").assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals("qa.second", chosen) }
    }
}
