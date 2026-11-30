package com.plasticbuild.ripple

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Production pending-photo action and instruction dialog, with synthetic callbacks only. */
@RunWith(AndroidJUnit4::class)
class ImageModificationUiInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val photo = LumoAttachment("Selected photo", listOf(LumoImage("synthetic fixture")))

    @Test fun openingTypingAndCancellingModificationNeverSubmitsOrRemovesThePhoto() {
        var chosen by mutableStateOf<Pair<LumoAttachment, Int>?>(null)
        var submitted = 0; var removed = 0
        compose.setContent { MaterialTheme { Column {
            PendingChatAttachments(listOf(photo), true, Color.Black, Brush.linearGradient(listOf(Color.White, Color.LightGray)), Color.Gray,
                remove = { removed++ }, modify = { attachment, index -> chosen = attachment to index })
            chosen?.let { (attachment, _) -> ImageModificationDialog(attachment.name, true,
                onDismiss = { chosen = null }, onSend = { submitted++; chosen = null }) }
        } } }
        compose.onNodeWithText("Modify with Lumo").performClick()
        compose.onNodeWithTag("image-edit-instructions").assertIsDisplayed()
        compose.onNodeWithTag("image-edit-send").assertIsNotEnabled()
        compose.onNodeWithTag("image-edit-instructions").performTextInput("Replace the sky")
        compose.runOnIdle { assertEquals(0, submitted); assertEquals(0, removed); assertSame(photo, chosen!!.first); assertEquals(0, chosen!!.second) }
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("image-edit-instructions").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, submitted); assertEquals(0, removed) }
        compose.onNodeWithText("Modify with Lumo").performClick()
        compose.onNodeWithTag("image-edit-send").assertIsNotEnabled()
        compose.onNodeWithTag("image-edit-instructions").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test fun onlyEnabledExplicitConfirmationSubmitsTheChosenPhotoAndTrimmedInstructions() {
        var chosen by mutableStateOf<Pair<LumoAttachment, Int>?>(null)
        var enabled by mutableStateOf(true)
        val submitted = mutableListOf<Pair<LumoAttachment, String>>()
        compose.setContent { MaterialTheme { Column {
            PendingChatAttachments(listOf(photo), enabled, Color.Black, Brush.linearGradient(listOf(Color.White, Color.LightGray)), Color.Gray,
                remove = { fail("Modify cannot remove the pending photo") }, modify = { attachment, index -> chosen = attachment to index })
            chosen?.let { (attachment, _) -> ImageModificationDialog(attachment.name, enabled,
                onDismiss = { chosen = null }, onSend = { submitted += attachment to it; chosen = null }) }
        } } }
        compose.onNodeWithText("Modify with Lumo").performClick()
        compose.onNodeWithTag("image-edit-instructions").performTextInput("  Replace the sky  ")
        compose.runOnIdle { assertTrue(submitted.isEmpty()); enabled = false }
        compose.onNodeWithTag("image-edit-send").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(submitted.isEmpty()); enabled = true }
        compose.onNodeWithTag("image-edit-send").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(photo to "Replace the sky"), submitted) }
        compose.onNodeWithTag("image-edit-instructions").assertDoesNotExist()
        compose.onNodeWithContentDescription("Preview unsent Selected photo").assertIsDisplayed()
    }
}
