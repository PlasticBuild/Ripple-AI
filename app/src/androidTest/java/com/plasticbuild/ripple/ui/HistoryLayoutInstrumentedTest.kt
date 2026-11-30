package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.ChatSummary
import kotlin.math.abs

/** Real History layout and controls with synthetic rows only; no stored chats or AI work. */
@RunWith(AndroidJUnit4::class)
class HistoryLayoutInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val first = ChatSummary("layout-synthetic-first", "First synthetic chat", 1, 2, "A readable synthetic summary", 0)

    @Test fun wideHistoryCentersItsRowsProgressAndSelectionControlsTogether() {
        var selecting by mutableStateOf(false)
        compose.setContent { Fixture(1000, 440, selecting, onSelect = { selecting = true }, onClose = { selecting = false }) }
        val root = compose.onNodeWithTag("history-layout-fixture").fetchSemanticsNode().boundsInRoot
        val list = compose.onNodeWithTag("history-list-slot").fetchSemanticsNode().boundsInRoot
        assertTrue("A wide history must retain readable side gutters", list.width < root.width * .85f)
        assertCentered(root.center.x, list.center.x)
        val progress = compose.onNodeWithTag("library-progress-header").fetchSemanticsNode().boundsInRoot
        assertCentered(root.center.x, progress.center.x)
        val filters = compose.onNodeWithTag("history-filter-slot").fetchSemanticsNode().boundsInRoot
        assertCentered(root.center.x, filters.center.x)
        compose.onNodeWithTag("history-chat:${first.id}").performTouchInput { longClick() }
        compose.onNodeWithTag("history-chat:${first.id}").assertIsSelected()
        val selection = compose.onNodeWithTag("history-selection-slot").fetchSemanticsNode().boundsInRoot
        assertCentered(root.center.x, selection.center.x)
        val row = compose.onNodeWithTag("history-chat:${first.id}").fetchSemanticsNode().boundsInRoot
        assertCentered(root.center.x, row.center.x)
        compose.onNodeWithContentDescription("Close chat selection").performClick()
        compose.onNodeWithTag("history-selection-slot").assertDoesNotExist()
    }

    @Test fun compactHistoryUsesAvailablePhoneWidthAndKeepsActionsReachable() {
        compose.setContent { Fixture(360, 600, selecting = true) }
        val root = compose.onNodeWithTag("history-layout-fixture").fetchSemanticsNode().boundsInRoot
        val list = compose.onNodeWithTag("history-list-slot").fetchSemanticsNode().boundsInRoot
        assertEquals("Compact layout must not reserve tablet gutters", root.width, list.width, 1f)
        assertCentered(root.center.x, list.center.x)
        compose.onNodeWithText("Delete selected").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("Close chat selection").assertIsDisplayed()
        val row = compose.onNodeWithTag("history-chat:${first.id}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(row.left >= root.left && row.right <= root.right)
    }

    @Test fun foldingWidthChangesDoNotLoseCurrentSelectionOrMoveTheListOffCenter() {
        var wide by mutableStateOf(false)
        var selecting by mutableStateOf(false)
        compose.setContent { Fixture(if (wide) 1000 else 360, 600, selecting, onSelect = { selecting = true }) }
        compose.onNodeWithTag("history-chat:${first.id}").performTouchInput { longClick() }
        compose.onNodeWithTag("history-chat:${first.id}").assertIsSelected()
        compose.runOnIdle { wide = true }
        compose.onNodeWithTag("history-chat:${first.id}").assertIsSelected()
        val root = compose.onNodeWithTag("history-layout-fixture").fetchSemanticsNode().boundsInRoot
        val list = compose.onNodeWithTag("history-list-slot").fetchSemanticsNode().boundsInRoot
        assertCentered(root.center.x, list.center.x)
        compose.onNodeWithText("1 selected").assertIsDisplayed()
    }

    private fun assertCentered(expected: Float, actual: Float) {
        assertTrue("History column should be centered: expected $expected, actual $actual", abs(expected - actual) <= 1f)
    }


    @Test fun phoneHeaderKeepsDisplaySelectorAndTotalBesideTitleAboveSearch() {
        var categorized by mutableStateOf(true)
        var active by mutableStateOf(true)
        var selections = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 1.3f)) {
                    Column(Modifier.requiredWidth(360.dp).testTag("history-header-fixture")) {
                        HistoryLibraryHeader(123, categorized, { categorized = it; selections++ }, enabled = active)
                        OutlinedTextField("", {}, Modifier.fillMaxWidth().testTag("history-search-fixture"))
                    }
                }
            }
        }
        val header = compose.onNodeWithTag("history-header").fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithTag("history-title").fetchSemanticsNode().boundsInRoot
        val selector = compose.onNodeWithTag("history-presentation").assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot
        val total = compose.onNodeWithTag("history-total").assertTextEquals("123").fetchSemanticsNode().boundsInRoot
        val search = compose.onNodeWithTag("history-search-fixture").fetchSemanticsNode().boundsInRoot
        assertTrue("Selector stays to the right of the title", selector.left >= title.right)
        assertTrue("Total stays beside the selector", total.left >= selector.right)
        assertTrue("Header controls stay inside the phone viewport", selector.top >= header.top && total.right <= header.right)
        assertTrue("Search follows the complete header", search.top >= header.bottom)
        compose.onNodeWithContentDescription("Close chat history").assertDoesNotExist()
        compose.onNodeWithTag("history-presentation").performClick()
        compose.onNodeWithTag("history-presentation-unified").performClick()
        compose.onNodeWithTag("history-presentation").assertTextContains("Unified")
        compose.onNodeWithTag("history-total").assertTextEquals("123")
        compose.runOnIdle { assertFalse(categorized); assertEquals(1, selections) }
        compose.onNodeWithTag("history-presentation").performClick()
        compose.onNodeWithTag("history-presentation-categorized").assertIsDisplayed()
        compose.runOnIdle { active = false }
        compose.onNodeWithTag("history-presentation-categorized").assertDoesNotExist()
        compose.onNodeWithTag("history-presentation").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, selections) }
    }

    @Composable
    private fun Fixture(width: Int, height: Int, selecting: Boolean, onSelect: () -> Unit = {}, onClose: () -> Unit = {}) {
        CompositionLocalProvider(LocalDensity provides Density(1f)) {
            MaterialTheme {
                Box(Modifier.requiredSize(width.dp, height.dp).testTag("history-layout-fixture")) {
                    HistoryContentLayout(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().testTag("history-filter-slot")) {
                            HistoryLibraryHeader(1, categorized = false, onCategorized = {})
                        }
                        if (selecting) HistorySelectionControls(1, allPinned = false, busy = false,
                            onClose = onClose, onSelectAll = {}, onPin = {}, onDelete = {},
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("history-selection-slot"))
                        LibraryProgressHeader(idleText = "Saved on this device", status = null, fraction = null,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp), active = false)
                        Column(Modifier.weight(1f).fillMaxWidth().testTag("history-list-slot").padding(horizontal = 16.dp)) {
                            HistoryConversationRow(first, "Local AI", "Today", selecting, checked = selecting,
                                enabled = true, onOpen = {}, onSelect = onSelect, onContinue = {}, onPin = {}, onDelete = {})
                        }
                    }
                }
            }
        }
    }
}
