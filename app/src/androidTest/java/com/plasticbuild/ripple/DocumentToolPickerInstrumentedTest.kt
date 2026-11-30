package com.plasticbuild.ripple

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The real bundled catalog only prepares a draft; it never executes a document operation. */
@RunWith(AndroidJUnit4::class)
class DocumentToolPickerInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun choosingAnEditorFillsTheExplicitDraftWithoutStartingIt() {
        val selected = mutableListOf<String>()
        compose.setContent { MaterialTheme {
            InlineDocumentToolPicker(MaterialTheme.colorScheme.onSurface) { selected += it }
        } }
        compose.onNodeWithTag("chat-document-tool-picker-toggle").performClick()
        compose.onNodeWithTag("chat-document-tool-search").performTextInput("Edit PDF")
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("chat-document-tool-edit-pdf").fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { assertEquals(emptyList<String>(), selected) }
        compose.onNodeWithTag("chat-document-tool-edit-pdf").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("Use Edit PDF"), selected) }
        compose.onNodeWithTag("chat-document-tool-search").assertDoesNotExist()
    }

    @Test fun trustedTimestampExplainsItsOfflineLimitAndCannotPrepareAnOperation() {
        val selected = mutableListOf<String>()
        compose.setContent { MaterialTheme {
            InlineDocumentToolPicker(MaterialTheme.colorScheme.onSurface) { selected += it }
        } }
        compose.onNodeWithTag("chat-document-tool-picker-toggle").performClick()
        compose.onNodeWithTag("chat-document-tool-search").performTextInput("Timestamp")
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("chat-document-tool-timestamp-pdf").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("chat-document-tool-timestamp-pdf").assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(emptyList<String>(), selected) }
    }
}
