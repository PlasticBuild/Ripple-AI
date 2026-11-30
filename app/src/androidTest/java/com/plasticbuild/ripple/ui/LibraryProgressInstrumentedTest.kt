package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryProgressInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun completedWorkRemovesItsProgressWithoutMovingListContent() {
        var status by mutableStateOf<String?>(null)
        compose.setContent { MaterialTheme {
            Column(Modifier.width(300.dp)) {
                LibraryProgressHeader("Saved on this device", status, .4f)
                Text("First conversation", Modifier.testTag("first-card"))
            }
        } }
        val initial = compose.onNodeWithTag("first-card").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("library-work-progress").assertDoesNotExist()
        compose.runOnIdle { status = "Organizing chats · 4 of 10" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("library-work-progress").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("library-work-progress").assertIsDisplayed()
        assertEquals(initial, compose.onNodeWithTag("first-card").fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { status = null }
        compose.onNodeWithTag("library-work-progress").assertDoesNotExist()
        assertEquals(initial, compose.onNodeWithTag("first-card").fetchSemanticsNode().boundsInRoot)
    }

    @Test fun quickReadsAndLeavingThePageNeverFlashDelayedProgress() {
        var status by mutableStateOf<String?>(null)
        var active by mutableStateOf(true)
        compose.setContent { MaterialTheme { LibraryProgressHeader("Saved on this device", status, null, active = active) } }
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { status = "Checking saved chats" }
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithTag("library-work-progress").assertDoesNotExist()
        compose.runOnIdle { status = null }
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithTag("library-work-progress").assertDoesNotExist()
        compose.runOnIdle { status = "Checking snapshots" }
        compose.mainClock.advanceTimeBy(100)
        compose.runOnIdle { active = false }
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithTag("library-work-progress").assertDoesNotExist()
    }

    @Test fun snapshotQueueAndSearchKeepStableGeometryAtLargeFont() {
        var status by mutableStateOf<String?>("Analyzing snapshots · 2 of 12\nWaiting for idle and charging")
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.6f)) { MaterialTheme {
                Column(Modifier.width(280.dp)) {
                    LibraryProgressHeader("Last 30 days · Saved on this device", status, .2f, active = false)
                    Text("Snapshot tiles", Modifier.testTag("first-tile"))
                }
            } }
        }
        val initial = compose.onNodeWithTag("first-tile").fetchSemanticsNode().boundsInRoot
        for (next in listOf("Searching saved text and analysis", null, "Analyzing snapshots · 11 of 12\nTranslating text")) {
            compose.runOnIdle { status = next }
            assertEquals(initial, compose.onNodeWithTag("first-tile").fetchSemanticsNode().boundsInRoot)
        }
    }
}
