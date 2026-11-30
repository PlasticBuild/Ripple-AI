package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/** Actual shared LumoChat composer + overlay picker, isolated synthetic ownership only.
 * No provider transfer, model selection, download, microphone, browser or inference is started.
 */
@RunWith(AndroidJUnit4::class)
class OverlayComposerPickerInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "overlay-composer-${UUID.randomUUID()}-"
    private val names = Collections.synchronizedSet(linkedSetOf<String>())
    private val directory = File(base.cacheDir, prefix)
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
        override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(directory, "models")
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    private var chat: LumoConversation? = null
    private var busy by mutableStateOf(false)
    private var settings = 0
    private var transfers = 0
    private var submissions = 0
    private var fixtureWidth by mutableStateOf(360.dp)
    private var fixtureHeight by mutableStateOf(600.dp)
    private var fixtureFontScale by mutableStateOf(1f)
    private var newChats = 0
    private val ghostChanges = mutableListOf<Boolean>()

    @After fun cleanup() {
        compose.runOnUiThread { chat?.close() }
        compose.waitForIdle()
        synchronized(names) { names.toList() }.forEach { base.deleteSharedPreferences(prefix + it) }
        directory.deleteRecursively()
    }

    private fun render(provider: ChatProvider = ChatProvider.LUMO, localOnlyPicker: Boolean = false,
        locked: Boolean = false, seedMessages: Boolean = false, showComposerGhost: Boolean = false,
        ctsVoice: Boolean = false, home: Boolean = false, seedCount: Int = 0, animations: Boolean = false) {
        compose.runOnUiThread {
            chat = LumoConversation(isolated, null, null, homeChat = true, provider = provider,
                assistantMode = true, ghost = true, completion = ChatCompletionBackend { _, _, _, _, _ ->
                    error("This UI test must never execute an assistant request")
                }).also {
                    it.draft = "Keep this synthetic draft"
                    if (seedMessages) it.messages.addAll(listOf(LumoMessage("user", "Synthetic cedar question"),
                        LumoMessage("assistant", "Synthetic cedar answer")))
                    if (seedCount > 0) repeat(seedCount) { index ->
                        it.messages += LumoMessage(if (index % 2 == 0) "user" else "assistant",
                            "Synthetic conversation row $index. Cedar is the remembered detail.")
                    }
                }
        }
        compose.setContent {
            val hostDensity = LocalDensity.current
            CompositionLocalProvider(LocalContext provides isolated,
            LocalDensity provides Density(hostDensity.density, fixtureFontScale),
            LocalActivityResultRegistryOwner provides compose.activity,
            LocalOnBackPressedDispatcherOwner provides compose.activity,
            LocalInterfaceAnimations provides animations) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                // Production CTS consumes window IME/safe-drawing space outside
                // its result content. Consume it before the synthetic panel cap,
                // rather than subtracting a full-window keyboard from 360dp.
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
                Column(Modifier.widthIn(max = fixtureWidth).heightIn(max = fixtureHeight).fillMaxSize()) {
                    Text("Ghost / Collapse / Close", Modifier.testTag("overlay-fixed-header"))
                    LumoChatContent("overlay-composer-ui-fixture", Modifier.weight(1f).fillMaxWidth(), null,
                        conversationOverride = requireNotNull(chat), voiceActive = false, hostBraveWebsite = false,
                        home = home, keepHomeHeader = home, homeLayoutCompact = false,
                        onOpenAssistantSettings = { settings++ },
                        onHomeNewChat = { newChats++ }, onHomeGhostChange = { ghostChanges += it },
                        onSubmit = { submissions++; false },
                        onNewChat = { newChats++ }, onGhostChange = if (showComposerGhost) ({ ghostChanges += it }) else null,
                        enableChatVoice = ctsVoice,
                        beforeComposer = { Text("Existing voice controls", Modifier.testTag("overlay-existing-controls")) },
                        composerHeader = if (home) null else { actions ->
                            AssistantProviderPicker(chat, busy, onInteraction = {},
                                onChoose = { _, _ -> transfers++ }, onOpenSettings = { settings++ },
                                localModelsOnly = localOnlyPicker, inlineComposer = true, providerLocked = locked,
                                composerActions = { actions() })
                        })
                }
                }
            }
        } }
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
        .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    private fun same(expected: Rect, actual: Rect) {
        assertEquals(expected.left, actual.left, .5f); assertEquals(expected.top, actual.top, .5f)
        assertEquals(expected.right, actual.right, .5f); assertEquals(expected.bottom, actual.bottom, .5f)
    }

    private fun sendBounds() = compose.onNodeWithContentDescription("Send message").fetchSemanticsNode().boundsInRoot
    private fun inputBounds() = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
    private fun lastMessageBounds() = bounds("chat-message-" + requireNotNull(chat).messages.last().id)
    // A real gesture can move the final transcript item out of view. Keep a
    // currently visible message's identity fixed through the overlay transition.
    private fun visibleMessageAnchor(viewport: Rect): Pair<String, Rect> {
        val tags = requireNotNull(chat).messages.map { "chat-message-${it.id}" }.toSet()
        val nodes = compose.onAllNodes(SemanticsMatcher("transcript message") {
            it.config.getOrNull(SemanticsProperties.TestTag) in tags
        }, useUnmergedTree = true).fetchSemanticsNodes()
        fun visibleArea(node: androidx.compose.ui.semantics.SemanticsNode): Float {
            val intersection = node.boundsInRoot.intersect(viewport)
            return intersection.width.coerceAtLeast(0f) * intersection.height.coerceAtLeast(0f)
        }
        val anchor = requireNotNull(nodes.filter { visibleArea(it) > 0f }.maxByOrNull(::visibleArea)) {
            "Expected an actually visible transcript message after the manual scroll"
        }
        val tag = anchor.config[SemanticsProperties.TestTag]
        return tag to bounds(tag)
    }
    private fun upABit() = compose.onNodeWithTag("chat-messages").performTouchInput {
        swipe(start = Offset(centerX, height * .42f), end = Offset(centerX, height * .60f), durationMillis = 320)
    }
    private fun downABit() = compose.onNodeWithTag("chat-messages").performTouchInput {
        swipe(start = Offset(centerX, height * .60f), end = Offset(centerX, height * .55f), durationMillis = 320)
    }
    private fun verifyStableOverlayAndImmediateJump(home: Boolean) {
        val selector = if (home) "chat-model-selector" else "assistant-model-selector"
        val composer = if (home) "home-composer" else "chat-composer"
        listOf(260.dp to 460.dp, 360.dp to 600.dp).forEach { (width, height) ->
            compose.runOnIdle { fixtureWidth = width; fixtureHeight = height }
            if (compose.onAllNodesWithTag("chat-jump-bottom").fetchSemanticsNodes().isNotEmpty())
                compose.onNodeWithTag("chat-jump-bottom").performClick()
            compose.onNodeWithTag("home-new-chat").assertIsDisplayed()
            val newSlot = bounds("home-new-chat")
            upABit()
            compose.onAllNodesWithTag("chat-jump-bottom").assertCountEquals(1)
            compose.onNodeWithTag("chat-jump-bottom", useUnmergedTree = true)
                .assert(hasAnyAncestor(hasTestTag("home-model-row"))).assertIsDisplayed()
            compose.onNodeWithTag("home-new-chat").assertDoesNotExist()
            same(newSlot, bounds("chat-jump-bottom"))
            downABit()
            compose.onNodeWithTag("chat-jump-bottom").assertIsDisplayed()
            val viewport = bounds("chat-messages")
            val (messageTag, messageBounds) = visibleMessageAnchor(viewport)
            val input = inputBounds()
            val send = sendBounds()
            val collapsed = bounds(composer)
            compose.onNodeWithTag(selector).performClick()
            same(viewport, bounds("chat-messages")); same(messageBounds, bounds(messageTag))
            same(input, inputBounds()); same(send, sendBounds())
            val expanded = bounds(composer)
            assertTrue(expanded.top < collapsed.top)
            assertEquals(collapsed.bottom, expanded.bottom, .5f)
            assertTrue(bounds("composer-model-choices").top < viewport.bottom)
            compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
            same(newSlot, bounds("home-new-chat"))
            compose.onNodeWithTag("find-in-chat").assertIsDisplayed()
            Espresso.pressBack()
            same(viewport, bounds("chat-messages")); same(messageBounds, bounds(messageTag))
            same(input, inputBounds()); same(send, sendBounds())
            compose.onNodeWithTag("chat-jump-bottom").assertIsDisplayed().performClick()
            compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
            compose.onNodeWithTag("home-new-chat").assertIsDisplayed()
            compose.onNode(hasSetTextAction()).assertTextEquals("Keep this synthetic draft")
        }
        compose.runOnIdle { assertEquals(0, submissions); assertEquals(0, transfers); assertEquals(0, newChats); assertTrue(ghostChanges.isEmpty()) }
    }

    @Test fun homeModelBubbleOverlaysUnchangedMessagesAndUsesImmediateJumpSlotAtNarrowAndWideSizes() {
        render(home = true, seedCount = 40)
        verifyStableOverlayAndImmediateJump(home = true)
    }
    @Test fun ctsModelBubbleOverlaysUnchangedMessagesAndUsesImmediateJumpSlotAtNarrowAndWideSizes() {
        render(locked = true, seedCount = 40)
        verifyStableOverlayAndImmediateJump(home = false)
    }
    @Test fun summonedModelBubbleOverlaysUnchangedMessagesAndUsesImmediateJumpSlotAtNarrowAndWideSizes() {
        render(showComposerGhost = true, seedCount = 40)
        verifyStableOverlayAndImmediateJump(home = false)
    }
    @Test fun animatedMenuKeepsMessagesAndInputFixedAndHidesJumpThroughExitAnimation() {
        render(locked = true, seedCount = 40, animations = true)
        upABit()
        val viewport = bounds("chat-messages"); val message = lastMessageBounds()
        val input = inputBounds(); val send = sendBounds()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("assistant-model-selector").performClick()
            compose.mainClock.advanceTimeBy(64)
            same(viewport, bounds("chat-messages")); same(message, lastMessageBounds())
            same(input, inputBounds()); same(send, sendBounds())
            compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(400)
            Espresso.pressBack()
            compose.mainClock.advanceTimeBy(64)
            same(viewport, bounds("chat-messages")); same(message, lastMessageBounds())
            same(input, inputBounds()); same(send, sendBounds())
            compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(400)
            compose.onNodeWithTag("chat-jump-bottom").assertIsDisplayed()
        } finally { compose.mainClock.autoAdvance = true }
        compose.runOnIdle { assertEquals(0, submissions); assertEquals(0, transfers) }
    }
    @Test fun openMenuRemeasuresForMultilineDraftGrowthWithoutLosingBodySpaceOrChangingDraft() {
        compose.runOnIdle { fixtureWidth = 260.dp; fixtureHeight = 460.dp }
        render(locked = true, seedCount = 40)
        compose.onNodeWithTag("assistant-model-selector").performClick()
        val before = bounds("chat-messages")
        compose.runOnIdle { requireNotNull(chat).draft = "Line one\nLine two\nLine three\nLine four\nLine five" }
        val after = bounds("chat-messages")
        val input = inputBounds(); val send = sendBounds()
        assertTrue(after.bottom < before.bottom)
        assertTrue(bounds("composer-model-choices").top >= 0f)
        assertTrue(input.top >= bounds("home-model-row").bottom)
        compose.onNodeWithTag("composer-model-choices").assertIsDisplayed()
        Espresso.pressBack()
        same(after, bounds("chat-messages")); same(input, inputBounds()); same(send, sendBounds())
        compose.onNode(hasSetTextAction()).assertTextEquals("Line one\nLine two\nLine three\nLine four\nLine five")
        compose.runOnIdle { assertEquals(0, submissions); assertEquals(0, transfers) }
    }

    private fun veryTallDraft() = (1..320).joinToString("\n") {
        "$it. Synthetic tall draft retains every line while the editor scrolls."
    }.take(16_000).also { assertEquals(16_000, it.length); assertTrue(it.count { c -> c == '\n' } > 100) }

    private fun focusTallDraftAndShowIme(draft: String) {
        compose.runOnIdle { requireNotNull(chat).draft = draft }
        compose.onNodeWithTag("chat-composer-input").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        compose.onNodeWithTag("chat-composer-input").assertTextEquals(draft)
    }

    private fun assertTallEditorAndPickerVisible(draft: String) {
        val composer = bounds(if (compose.onAllNodesWithTag("home-composer").fetchSemanticsNodes().isNotEmpty())
            "home-composer" else "chat-composer")
        val choices = bounds("composer-model-choices")
        val row = bounds("home-model-row")
        val input = bounds("chat-composer-input")
        assertTrue("Choices retain actual visible room", choices.height > 0f)
        assertTrue("Choices stay inside the visible composer", choices.top >= composer.top - .5f)
        assertTrue("Choices remain above the selector", choices.bottom <= row.top + .5f)
        assertTrue("The editor stays below the model controls", input.top >= row.bottom - .5f)
        assertTrue("The editor stays inside the composer", input.bottom <= composer.bottom + .5f)
        compose.onNodeWithTag("chat-composer-input").assertTextEquals(draft)
        compose.onAllNodes(isPopup()).assertCountEquals(0)
    }

    @Test fun homeVeryTallDraftKeepsPickerReachableAfterImeAndAtLargeFontInShortViewport() {
        compose.runOnIdle { fixtureWidth = 300.dp; fixtureHeight = 360.dp; fixtureFontScale = 1.6f }
        render(home = true, seedCount = 6)
        val draft = veryTallDraft()
        focusTallDraftAndShowIme(draft)
        compose.onNodeWithTag("chat-model-selector").assertIsDisplayed().performClick()
        assertTallEditorAndPickerVisible(draft)
        // The real Home picker action must be reachable by a touch after scrolling
        // the choices, even though the full draft is much taller than the viewport.
        compose.onNodeWithText("Models and Multi model settings").performScrollTo().assertIsDisplayed()
            .performTouchInput { click() }
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.onNodeWithTag("chat-composer-input").assertTextEquals(draft)
        compose.runOnIdle { assertEquals(1, settings); assertEquals(0, submissions); assertEquals(0, transfers) }
    }

    @Test fun ctsVeryTallDraftKeepsThinkingAndSelectedAutomaticClickableAtLargeFontInShortViewport() {
        compose.runOnIdle { fixtureWidth = 300.dp; fixtureHeight = 360.dp; fixtureFontScale = 1.6f }
        render(provider = ChatProvider.LOCAL, localOnlyPicker = true)
        val draft = veryTallDraft()
        val thinking = LocalReplyLimitPreferences.capture(isolated).thinking
        val selected = LocalModelManager.selectedProfile(isolated).id
        assertTrue(LocalModelManager.automatic(isolated))
        focusTallDraftAndShowIme(draft)
        compose.onNodeWithTag("assistant-model-selector").assertIsDisplayed().performClick()
        assertTallEditorAndPickerVisible(draft)
        val toggle = compose.onNodeWithTag("local-thinking-mode")
        toggle.performScrollTo().assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle { assertEquals(!thinking, LocalReplyLimitPreferences.capture(isolated).thinking) }
        toggle.performScrollTo().assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle { assertEquals(thinking, LocalReplyLimitPreferences.capture(isolated).thinking) }
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithTag("local-model-automatic").assertIsEnabled() }.isSuccess
        }
        // Automatic is already selected: this exercises a real model row's touch
        // target and dismissal without changing selection or starting preparation.
        compose.onNodeWithTag("local-model-automatic").performScrollTo().assertIsDisplayed()
            .performTouchInput { click() }
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.onNodeWithTag("chat-composer-input").assertTextEquals(draft)
        compose.runOnIdle {
            assertTrue(LocalModelManager.automatic(isolated))
            assertEquals(selected, LocalModelManager.selectedProfile(isolated).id)
            assertEquals(0, submissions); assertEquals(0, transfers); assertEquals(0, settings)
            assertTrue(isolated.noBackupFilesDir.listFiles().isNullOrEmpty())
        }
    }
    @Test fun userPencilKeepsAccessibleEditActionAndOpensTheExistingEditFlow() {
        render(seedMessages = true)
        val user = requireNotNull(chat).messages.first()
        compose.onNodeWithTag("chat-edit-${user.id}").assert(hasContentDescription("Edit message"))
            .assertIsDisplayed().performClick()
        compose.onNodeWithTag("chat-edit-mode").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertTextEquals("Synthetic cedar question")
        compose.onNodeWithTag("chat-edit-resend").assertIsDisplayed()
        compose.runOnIdle { assertEquals(user.id, requireNotNull(chat).editingMessageId); assertEquals(0, submissions); assertEquals(0, transfers) }
    }

    @Test fun summonedChoicesExpandInsideTheRealComposerAndKeepSendAndHeaderAnchored() {
        render()
        val closed = bounds("chat-composer")
        val header = bounds("overlay-fixed-header")
        val send = compose.onNodeWithContentDescription("Send message").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("assistant-model-selector").performClick()
        val expanded = bounds("chat-composer")
        assertTrue(expanded.top < closed.top)
        assertEquals(closed.bottom, expanded.bottom, .5f)
        compose.onNodeWithTag("composer-model-choices", useUnmergedTree = true)
            .assert(hasAnyAncestor(hasTestTag("chat-composer")))
        compose.onNodeWithTag("overlay-existing-controls", useUnmergedTree = true)
            .assert(!hasAnyAncestor(hasTestTag("chat-composer")))
        same(header, bounds("overlay-fixed-header"))
        same(send, compose.onNodeWithContentDescription("Send message").fetchSemanticsNode().boundsInRoot)
        compose.onAllNodes(isPopup()).assertCountEquals(0)
        Espresso.pressBack()
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertTextEquals("Keep this synthetic draft")
        compose.runOnIdle { assertEquals(0, submissions); assertEquals(0, transfers) }
    }

    @Test fun ctsOnlineOptionsKeepTheirProviderAndSettingsInsideTheSameComposer() {
        render(locked = true)
        compose.onNodeWithTag("assistant-model-selector").performClick()
        compose.onNodeWithText("Fusion").assertDoesNotExist()
        compose.onNodeWithText("Local AI · Automatic").assertDoesNotExist()
        LumoModel.entries.forEach { compose.onNodeWithTag("lumo-model-${it.id}").assertExists() }
        compose.onNodeWithText("Models and Multi model settings").performScrollTo()
            .assert(hasAnyAncestor(hasTestTag("chat-composer"))).performClick()
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, settings); assertEquals(0, transfers); assertEquals(0, submissions) }
        compose.onAllNodes(isPopup()).assertCountEquals(0)
    }

    @Test fun ctsLocalOptionsKeepThinkingAndSettingsWithoutOnlineDestinationRows() {
        compose.runOnUiThread { ChatRoutingSettings.setLocalOnly(isolated, false) }
        render(provider = ChatProvider.LOCAL, localOnlyPicker = true)
        compose.onNodeWithTag("assistant-model-selector").performClick()
        compose.onNodeWithTag("local-thinking-mode").assertExists()
        val localOnly = compose.onNodeWithContentDescription("Local only: require manual online Send")
            .performScrollTo().assertIsDisplayed().assertIsOff()
        localOnly.performClick().assertIsOn()
        compose.runOnIdle {
            assertTrue(ChatRoutingSettings.localOnly(isolated))
            assertFalse(ChatRoutingSettings.automaticOnlineHelp(isolated, ChatProvider.LOCAL))
            assertEquals(0, transfers); assertEquals(0, submissions)
        }
        localOnly.performClick().assertIsOff()
        compose.runOnIdle {
            assertFalse(ChatRoutingSettings.localOnly(isolated))
            assertEquals(0, transfers); assertEquals(0, submissions)
        }
        compose.onNodeWithText("Lumo").assertDoesNotExist()
        compose.onNodeWithText("Ask Brave").assertDoesNotExist()
        compose.onNodeWithText("Model settings").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, settings); assertEquals(0, transfers); assertEquals(0, submissions) }
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.onAllNodes(isPopup()).assertCountEquals(0)
    }

    @Test fun busyOnlineAssistantCollapsesChoicesWithoutLosingTheEditableDraft() {
        render()
        compose.onNodeWithTag("assistant-model-selector").performClick()
        compose.onNodeWithTag("composer-model-choices").assertExists()
        compose.runOnIdle { busy = true }
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.onNodeWithTag("assistant-model-selector").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("Draft stays editable")
        compose.onNode(hasSetTextAction()).assertTextEquals("Draft stays editable")
        compose.runOnIdle { assertEquals(0, settings); assertEquals(0, transfers); assertEquals(0, submissions) }
    }

    @Test fun ctsFindAndNewChatAreRealComposerControlsWithoutAnotherGhostToggle() {
        render(locked = true, seedMessages = true)
        compose.onAllNodesWithTag("find-in-chat").assertCountEquals(1)
        compose.onNodeWithTag("find-in-chat", useUnmergedTree = true)
            .assert(hasAnyAncestor(hasTestTag("chat-composer"))).performClick()
        compose.onNodeWithTag("find-in-chat-dialog").assertIsDisplayed()
        compose.onNodeWithTag("find-in-chat-query").performTextInput("cedar")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-message:" + requireNotNull(chat).messages.first().id)
            .fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("find-message:" + requireNotNull(chat).messages.first().id).performClick()
        compose.onNodeWithTag("find-in-chat-dialog").assertDoesNotExist()
        compose.onNodeWithTag("home-new-chat", useUnmergedTree = true)
            .assert(hasAnyAncestor(hasTestTag("home-model-row"))).performClick()
        compose.onNodeWithTag("ghost-chat-button").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertTextEquals("Keep this synthetic draft")
        compose.runOnIdle { assertEquals(1, newChats); assertEquals(0, submissions); assertEquals(0, transfers); assertTrue(ghostChanges.isEmpty()) }
    }

    @Test fun ctsLocalUsesTheSameNewChatSlotAndOnlyShowsSpeechForAnEmptyDraft() {
        render(provider = ChatProvider.LOCAL, localOnlyPicker = true, ctsVoice = true)
        compose.onNodeWithTag("home-new-chat", useUnmergedTree = true)
            .assert(hasAnyAncestor(hasTestTag("chat-composer"))).assertIsDisplayed()
        compose.onNodeWithTag("chat-voice-start").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        compose.onNodeWithTag("chat-voice-start", useUnmergedTree = true)
            .assert(hasAnyAncestor(hasTestTag("chat-composer"))).assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithTag("chat-voice-panel").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextReplacement("Typing hides speech again")
        compose.onNodeWithTag("chat-voice-start").assertDoesNotExist()
        compose.onNodeWithTag("ghost-chat-button").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, submissions); assertEquals(0, newChats); assertEquals(0, transfers) }
    }

    @Test fun summonedFreshChatUsesTheHomeGhostControlInsideTheComposer() {
        render(showComposerGhost = true)
        compose.onNodeWithTag("ghost-chat-button", useUnmergedTree = true)
            .assert(hasAnyAncestor(hasTestTag("chat-composer"))).assertIsOn().performClick()
        compose.onNodeWithTag("home-new-chat").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(false), ghostChanges); assertEquals(0, newChats); assertEquals(0, submissions); assertEquals(0, transfers) }
    }

    @Test fun summonedOngoingChatUsesFindAndNewInsteadOfGhostInTheSameComposer() {
        render(seedMessages = true, showComposerGhost = true)
        compose.onNodeWithTag("ghost-chat-button").assertDoesNotExist()
        compose.onNodeWithTag("find-in-chat", useUnmergedTree = true).assert(hasAnyAncestor(hasTestTag("chat-composer")))
        compose.onNodeWithTag("home-new-chat", useUnmergedTree = true)
            .assert(hasAnyAncestor(hasTestTag("chat-composer"))).performClick()
        compose.runOnIdle { assertEquals(1, newChats); assertTrue(ghostChanges.isEmpty()); assertEquals(0, submissions); assertEquals(0, transfers) }
    }
}
