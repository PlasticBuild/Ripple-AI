package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.ChatSummary

/** Real History controls with synthetic rows and callbacks only; no live history is touched. */
@RunWith(AndroidJUnit4::class)
class HistorySelectionInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val first = ChatSummary("synthetic-first", "First synthetic chat", 1, 2, "First summary", 0)
    private val second = ChatSummary("synthetic-second", "Second synthetic chat", 1, 3, "Second summary", 0)

    @Test fun longPressStartsSelectionAndSubsequentTapsSelectWithoutOpeningChats() {
        var selecting by mutableStateOf(false)
        var selected by mutableStateOf(emptySet<String>())
        var opened = 0
        fun toggle(id: String) { selecting = true; selected = if (id in selected) selected - id else selected + id }
        compose.setContent { MaterialTheme { Column {
            listOf(first, second).forEach { chat -> HistoryConversationRow(chat, "Local AI", "Today", selecting,
                chat.id in selected, enabled = true, onOpen = { opened++ }, onSelect = { toggle(chat.id) },
                onContinue = {}, onPin = {}, onDelete = {}) }
        } } }
        compose.onNodeWithTag("history-chat:${first.id}").performTouchInput { longClick() }
        compose.onNodeWithTag("history-chat:${first.id}").assertIsSelected()
        compose.onNodeWithTag("history-chat:${second.id}").performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(setOf(first.id, second.id), selected); assertEquals(0, opened) }
        compose.onNodeWithTag("history-chat:${first.id}").performClick().assertIsNotSelected()
        compose.runOnIdle { assertEquals(setOf(second.id), selected); assertEquals(0, opened) }
    }

    @Test fun ordinaryTapStillOpensChatAndPinMenuDoesNotOpenIt() {
        var opened = 0; var pinned = 0
        compose.setContent { MaterialTheme {
            HistoryConversationRow(first, "Local AI", "Today", selecting = false, checked = false,
                enabled = true, onOpen = { opened++ }, onSelect = {}, onContinue = {}, onPin = { pinned++ }, onDelete = {})
        } }
        compose.onNodeWithTag("history-chat:${first.id}").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
        compose.onNodeWithContentDescription("Actions for ${first.title}").performClick()
        compose.onNodeWithText("Pin").performClick()
        compose.runOnIdle { assertEquals(1, pinned); assertEquals(1, opened) }
    }

    @Test fun pinnedChatOffersUnpinAndAVisiblePinIndicator() {
        var unpinned = 0
        compose.setContent { MaterialTheme {
            HistoryConversationRow(first.copy(pinned = true), "Local AI", "Today", selecting = false, checked = false,
                enabled = true, onOpen = {}, onSelect = {}, onContinue = {}, onPin = { unpinned++ }, onDelete = {})
        } }
        compose.onNodeWithContentDescription("Pinned chat", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Actions for ${first.title}").performClick()
        compose.onNodeWithText("Unpin").performClick()
        compose.runOnIdle { assertEquals(1, unpinned) }
    }

    @Test fun bulkControlsDisableDuplicateActionsWhileStorageIsBusy() {
        var busy by mutableStateOf(false)
        var count by mutableStateOf(0)
        var pins = 0; var deletes = 0
        compose.setContent { MaterialTheme {
            HistorySelectionControls(count, allPinned = true, busy = busy, onClose = {}, onSelectAll = { count = 2 },
                onPin = { pins++ }, onDelete = { deletes++ })
        } }
        compose.onNodeWithText("Unpin").assertIsNotEnabled()
        compose.onNodeWithText("Delete selected").assertIsNotEnabled()
        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithText("Unpin").performClick()
        compose.onNodeWithText("Delete selected").performClick()
        compose.runOnIdle { assertEquals(1, pins); assertEquals(1, deletes); busy = true }
        compose.onNodeWithText("Unpin").assertIsNotEnabled()
        compose.onNodeWithText("Delete selected").assertIsNotEnabled()
        compose.onNodeWithText("Select all").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Close chat selection").assertIsNotEnabled()
    }

    @Test fun longPressOffersLearningExclusionAndSelectingAnotherChatEnablesMerge() {
        var selecting by mutableStateOf(false)
        var selected by mutableStateOf(emptySet<String>())
        var excluded by mutableStateOf(false)
        var merges = 0; var opened = 0
        fun toggle(id: String) { selecting = true; selected = if (id in selected) selected - id else selected + id }
        compose.setContent { MaterialTheme { Column {
            if (selecting) HistorySelectionControls(selected.size, false, false, {}, {}, {}, {},
                onMerge = { merges++ }, onNoLearning = { excluded = !excluded }, noLearning = excluded)
            listOf(first, second).forEach { chat -> HistoryConversationRow(chat, "Local AI", "Today", selecting,
                chat.id in selected, true, { opened++ }, { toggle(chat.id) }, {}, {}, {}) }
        } } }
        compose.onNodeWithTag("history-chat:${first.id}").performTouchInput { longClick() }
        compose.onNodeWithText("Don't learn").assertIsDisplayed().performClick()
        compose.onNodeWithText("Allow learning").assertIsDisplayed()
        compose.onNodeWithText("Merge and open").assertIsNotEnabled()
        compose.onNodeWithTag("history-chat:${second.id}").performClick()
        compose.onNodeWithText("Merge and open").assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(excluded); assertEquals(1, merges); assertEquals(0, opened) }
    }
}
