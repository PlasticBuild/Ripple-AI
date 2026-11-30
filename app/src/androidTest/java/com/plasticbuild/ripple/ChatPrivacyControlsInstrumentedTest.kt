package com.plasticbuild.ripple

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.ui.HomeHeaderActions
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Production home privacy controls; synthetic state and callbacks, no saved chats or provider calls. */
@RunWith(AndroidJUnit4::class)
class ChatPrivacyControlsInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun ghostButtonRightOfModelAboveAskBarShowsDisclaimerThenFirstMessageExposesNewChat() {
        var ghost by mutableStateOf(false)
        var hasMessages by mutableStateOf(false)
        var newChats = 0
        compose.setContent { MaterialTheme { Column(Modifier.fillMaxSize()) {
            HomeHeaderActions(onOpenSettings = {})
            if (!hasMessages) LumoWelcome(Modifier.weight(1f).fillMaxWidth(), MaterialTheme.colorScheme.onSurface, ChatProvider.LOCAL,
                onExplain = {}, onTranslate = {}, onPdfTools = {}, onOpenSnapshots = {}, compactLayout = false, ghost = ghost)
            else Spacer(Modifier.weight(1f))
            HomeComposerModelRow(showGhost = !hasMessages, ghost = ghost, enabled = true,
                showFindInChat = hasMessages, providerMenu = false, onProviderMenuChange = {},
                onOpenSettings = {}, onGhostChange = { ghost = it },
                onNewChat = { newChats++; hasMessages = false; ghost = false }, onFindInChat = {})
            Box(Modifier.fillMaxWidth().height(56.dp).testTag("privacy-ask-bar"))
        } } }
        compose.onNodeWithTag("ghost-chat-welcome-mark").assertDoesNotExist()
        compose.onNodeWithTag("ghost-chat-disclaimer").assertDoesNotExist()
        compose.onNodeWithTag("chat-learning-toggle").assertDoesNotExist()
        compose.onNodeWithText("Choose a snapshot").assertDoesNotExist()
        val actionLabels = listOf("Explain something", "Translate text", "PDF tools")
        val originalBounds = actionLabels.associateWith { label ->
            compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        fun assertActionsStayPut() {
            actionLabels.forEach { label ->
                val current = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val original = originalBounds.getValue(label)
                assertEquals("$label horizontal position", original.left, current.left, .5f)
                assertEquals("$label vertical position", original.top, current.top, .5f)
                assertEquals("$label width", original.width, current.width, .5f)
                assertEquals("$label height", original.height, current.height, .5f)
            }
        }
        val headerBounds = compose.onNodeWithTag("home-header-actions").fetchSemanticsNode().boundsInRoot
        val modelBounds = compose.onNodeWithTag("home-model-picker", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val askBounds = compose.onNodeWithTag("privacy-ask-bar").fetchSemanticsNode().boundsInRoot
        val ghostBounds = compose.onNodeWithTag("ghost-chat-button").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Ghost is right of model selection", ghostBounds.left >= modelBounds.right - .5f)
        assertEquals("Ghost aligns with model selection", modelBounds.center.y, ghostBounds.center.y, .5f)
        assertTrue("Ghost is above the ask bar", ghostBounds.bottom <= askBounds.top + .5f)
        compose.onNodeWithTag("ghost-chat-button").assertIsDisplayed().assertIsOff().performClick()
        compose.onNodeWithTag("ghost-chat-button").assertIsOn().assertIsSelected().assertContentDescriptionEquals("Ghost chat")
        compose.onNodeWithTag("chat-learning-toggle").assertDoesNotExist()
        compose.onNodeWithTag("ghost-chat-welcome-mark").assertIsDisplayed()
        compose.onNodeWithTag("ghost-chat-disclaimer").assertIsDisplayed().assertTextEquals(
            "Not saved or learned by Ripple. Closing discards this chat and attachments. Originals and copies you save remain. Online provider policies still apply.")
        assertActionsStayPut()
        assertEquals("Toggling Ghost keeps its position", ghostBounds,
            compose.onNodeWithTag("ghost-chat-button").fetchSemanticsNode().boundsInRoot)
        assertEquals("Toggling Ghost keeps the model selector in place", modelBounds,
            compose.onNodeWithTag("home-model-picker", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("ghost-chat-button").performClick().assertIsOff().assertIsNotSelected()
        assertActionsStayPut()
        compose.onNodeWithTag("ghost-chat-welcome-mark").assertDoesNotExist()
        compose.onNodeWithTag("ghost-chat-disclaimer").assertDoesNotExist()
        compose.onNodeWithTag("chat-learning-toggle").assertDoesNotExist()
        compose.onNodeWithText("Don't learn").assertDoesNotExist()
        compose.runOnIdle { hasMessages = true }
        compose.onNodeWithTag("ghost-chat-button").assertDoesNotExist()
        val newChat = compose.onNodeWithTag("home-new-chat").assertIsDisplayed().assertContentDescriptionEquals("New chat")
        val newChatBounds = newChat.fetchSemanticsNode().boundsInRoot
        assertEquals("New chat occupies the same composer slot as Ghost", ghostBounds, newChatBounds)
        val findBounds = compose.onNodeWithTag("find-in-chat").fetchSemanticsNode().boundsInRoot
        assertTrue("Find stays left of New chat", findBounds.right <= newChatBounds.left + .5f)
        assertEquals("First message keeps header height stable", headerBounds,
            compose.onNodeWithTag("home-header-actions").fetchSemanticsNode().boundsInRoot)
        newChat.performClick()
        compose.runOnIdle { assertEquals(1, newChats) }
        compose.onNodeWithTag("home-new-chat").assertDoesNotExist()
        compose.onNodeWithTag("ghost-chat-button").assertIsDisplayed().assertIsOff()
    }

    @Test fun loadingDisablesTheGhostButtonWithoutASeparateLearningControl() {
        var enabled by mutableStateOf(true)
        var hasMessages by mutableStateOf(false)
        var ghostChanges = 0
        compose.setContent { MaterialTheme { Column {
            HomeHeaderActions(onOpenSettings = {})
            HomeComposerModelRow(showGhost = !hasMessages, ghost = false, enabled = enabled,
                showFindInChat = hasMessages, providerMenu = false, onProviderMenuChange = {},
                onOpenSettings = {}, onGhostChange = { ghostChanges++ }, onNewChat = {}, onFindInChat = {})
        } } }
        compose.onNodeWithTag("ghost-chat-button").assertIsDisplayed().assertIsOff().performClick()
        compose.runOnIdle { assertEquals(1, ghostChanges); enabled = false }
        compose.onNodeWithTag("ghost-chat-button").assertIsNotEnabled()
        compose.onNodeWithTag("chat-learning-toggle").assertDoesNotExist()
        compose.onNodeWithText("Memory excluded").assertDoesNotExist()
        compose.runOnIdle { hasMessages = true }
        compose.onNodeWithTag("ghost-chat-button").assertDoesNotExist()
        compose.onNodeWithTag("home-new-chat").assertIsNotEnabled()
    }

    @Test fun busyEmptyChatReplacesGhostInPlaceAndKeepsNewChatCallbackSeparate() {
        var busy by mutableStateOf(false)
        var ghostChanges = 0
        var newChats = 0
        compose.setContent { MaterialTheme { Column {
            HomeHeaderActions(onOpenSettings = {})
            HomeComposerModelRow(showGhost = !busy, ghost = true, enabled = true,
                showFindInChat = false, providerMenu = false, onProviderMenuChange = {},
                onOpenSettings = {}, onGhostChange = { ghostChanges++ },
                onNewChat = { newChats++; busy = false }, onFindInChat = {})
        } } }
        val ghostBounds = compose.onNodeWithTag("ghost-chat-button").assertIsOn().fetchSemanticsNode().boundsInRoot
        val headerBounds = compose.onNodeWithTag("home-header-actions").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { busy = true }
        compose.onNodeWithTag("ghost-chat-button").assertDoesNotExist()
        val plus = compose.onNodeWithTag("home-new-chat").assertIsDisplayed().assertIsEnabled()
        assertEquals("Busy empty chat replaces Ghost in place", ghostBounds, plus.fetchSemanticsNode().boundsInRoot)
        assertEquals("Busy state keeps the header stable", headerBounds,
            compose.onNodeWithTag("home-header-actions").fetchSemanticsNode().boundsInRoot)
        plus.performClick()
        compose.runOnIdle { assertEquals(1, newChats); assertEquals(0, ghostChanges) }
        compose.onNodeWithTag("home-new-chat").assertDoesNotExist()
        compose.onNodeWithTag("ghost-chat-button").assertIsOn()
    }
}
