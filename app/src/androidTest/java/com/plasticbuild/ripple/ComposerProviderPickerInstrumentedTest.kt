package com.plasticbuild.ripple

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.ui.ChatProviderPicker
import com.plasticbuild.ripple.ui.ComposerProviderPicker
import com.plasticbuild.ripple.ui.ComposerOverlayMeasure
import com.plasticbuild.ripple.ui.LocalComposerOverlayMeasure
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real composer picker/layout, synthetic input/actions. Never sends a question, selects a model,
 * opens a server, starts a download, or modifies saved provider/privacy preferences.
 */
@RunWith(AndroidJUnit4::class)
class ComposerProviderPickerInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    private class State {
        var expanded by mutableStateOf(false)
        var ghost by mutableStateOf(false)
        var draft by mutableStateOf("Keep this draft")
        var settings = 0
        var sends = 0
    }

    private fun home(state: State) {
        compose.setContent {
            CompositionLocalProvider(LocalInterfaceAnimations provides false) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().testTag("composer-under-test")) {
                            HomeComposerModelRow(showGhost = true, ghost = state.ghost, enabled = true,
                                showFindInChat = false, providerMenu = state.expanded,
                                onProviderMenuChange = { state.expanded = it },
                                onOpenSettings = { state.settings++ }, onGhostChange = { state.ghost = it },
                                onNewChat = {}, onFindInChat = {})
                            Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                                BasicTextField(state.draft, onValueChange = { state.draft = it },
                                    modifier = Modifier.weight(1f).testTag("composer-test-input"))
                                TextButton(onClick = { state.sends++ }, modifier = Modifier.testTag("composer-test-send")) { Text("Send") }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
        .assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    private fun sameBounds(message: String, expected: Rect, actual: Rect) {
        assertEquals("$message left", expected.left, actual.left, .5f)
        assertEquals("$message top", expected.top, actual.top, .5f)
        assertEquals("$message right", expected.right, actual.right, .5f)
        assertEquals("$message bottom", expected.bottom, actual.bottom, .5f)
    }

    @Test fun productionChoicesExpandUpwardInsideComposerWhileLowerControlsStayFixed() {
        home(State())
        val closed = bounds("composer-under-test")
        val fixed = listOf("home-model-picker", "ghost-chat-button", "composer-test-input", "composer-test-send")
            .associateWith(::bounds)
        compose.onNodeWithTag("chat-model-selector").performClick()
        val expanded = bounds("composer-under-test")
        val choices = bounds("composer-model-choices")
        val controls = bounds("home-model-row")
        assertTrue("Composer grows upward", expanded.top < closed.top)
        assertEquals("Composer bottom remains anchored", closed.bottom, expanded.bottom, .5f)
        assertTrue("Choices remain within the same container", choices.top >= expanded.top - .5f && choices.bottom <= expanded.bottom + .5f)
        assertTrue("Choices are above the original control row", choices.bottom <= controls.top + .5f)
        compose.onNodeWithTag("composer-model-choices", useUnmergedTree = true)
            .assert(hasAnyAncestor(hasTestTag("composer-under-test")))
        compose.onAllNodes(isPopup()).assertCountEquals(0)
        fixed.forEach { (tag, original) -> sameBounds(tag, original, bounds(tag)) }
    }

    @Test fun ghostInputAndSendRemainUsableAndBackCollapsesWithoutLosingDraft() {
        val state = State()
        home(state)
        compose.onNodeWithTag("chat-model-selector").performClick()
        compose.onNodeWithTag("ghost-chat-button").performClick().assertIsOn()
        compose.onNodeWithTag("composer-test-input").performTextReplacement("Draft stays editable")
        compose.onNodeWithTag("composer-test-send").performClick()
        compose.runOnIdle { assertEquals(1, state.sends); assertTrue(state.ghost) }
        Espresso.closeSoftKeyboard()
        compose.waitForIdle()
        Espresso.pressBack()
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.onNodeWithTag("composer-test-input").assertTextEquals("Draft stays editable")
        compose.runOnIdle { assertFalse(state.expanded); assertEquals(0, state.settings) }
    }

    @Test fun existingSettingsActionRemainsReachableAndClosesTheInlineChoices() {
        val state = State()
        home(state)
        compose.onNodeWithTag("chat-model-selector").performClick()
        compose.onNodeWithText("Models and Multi model settings").performScrollTo().performClick()
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, state.settings); assertFalse(state.expanded); assertEquals(0, state.sends) }
    }

    @Test fun longChoiceListsScrollInsideTheComposerAtNarrowAndWideWidths() {
        var width by mutableStateOf(240.dp)
        var chosen = -1
        compose.setContent { CompositionLocalProvider(LocalInterfaceAnimations provides false) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.align(Alignment.BottomCenter).width(width).testTag("scroll-composer")) {
                        ComposerProviderPicker(expanded = true, onDismiss = {},
                            controls = { Text("Model selector", Modifier.testTag("scroll-controls")) },
                            choices = { repeat(36) { index -> DropdownMenuItem(
                                text = { Text("Synthetic model $index") }, onClick = { chosen = index }) } })
                        Text("Input and send", Modifier.height(56.dp).testTag("scroll-input"))
                    }
                }
            }
        } }
        for (target in listOf(240.dp, 320.dp)) {
            compose.runOnIdle { width = target }
            val container = bounds("scroll-composer")
            val choices = bounds("composer-model-choices")
            assertTrue(choices.left >= container.left - .5f && choices.right <= container.right + .5f)
            assertTrue(choices.bottom <= bounds("home-model-row").top + .5f)
            compose.onNodeWithText("Synthetic model 35").performScrollTo().assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(35, chosen) }
            compose.onNodeWithTag("scroll-input").assertIsDisplayed()
        }
        compose.onAllNodes(isPopup()).assertCountEquals(0)
    }

    @Test fun defaultPickerPresentationStillUsesItsExistingPopup() {
        var expanded by mutableStateOf(false)
        compose.setContent { MaterialTheme(colorScheme = darkColorScheme()) {
            ChatProviderPicker(expanded = expanded, onExpandedChange = { expanded = it }, onOpenSettings = {})
        } }
        compose.onNodeWithTag("chat-model-selector").performClick()
        compose.onNode(isPopup()).assertExists()
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        Espresso.pressBack()
        compose.runOnIdle { assertFalse(expanded) }
    }

    @Test fun inheritedChoiceBudgetCannotPlaceControlsOutsideActualShortPickerBounds() {
        val metrics = ComposerOverlayMeasure().apply { choicesLimit = 10_000 }
        compose.setContent { CompositionLocalProvider(LocalInterfaceAnimations provides false,
            LocalComposerOverlayMeasure provides metrics) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                ComposerProviderPicker(Modifier.width(280.dp).height(112.dp).testTag("short-picker"),
                    expanded = true, onDismiss = {},
                    controls = { Text("Model selector", Modifier.height(48.dp).testTag("short-picker-controls")) },
                    choices = { repeat(30) { Text("Synthetic model $it", Modifier.height(48.dp)) } })
            }
        } }
        val picker = bounds("short-picker")
        val choices = bounds("composer-model-choices")
        val controls = bounds("home-model-row")
        compose.onNodeWithTag("short-picker-controls").assertIsDisplayed()
        assertTrue(choices.top >= picker.top - .5f)
        assertTrue(choices.bottom <= controls.top + .5f)
        assertTrue(controls.bottom <= picker.bottom + .5f)
    }
}
