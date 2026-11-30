package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.channels.Channel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.UUID
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import com.plasticbuild.ripple.ui.HomeHeaderActions
import com.plasticbuild.ripple.ui.HomeHeaderOverlay

/** Shared chat under real Pager subcomposition, with a controlled model-free streaming backend. */
@RunWith(AndroidJUnit4::class)
class ChatScrollInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var isolated: Context
    private lateinit var chat: LumoConversation
    private val prefix = "chat-scroll-${UUID.randomUUID()}-"
    private val preferenceNames = mutableSetOf<String>()
    private val generation = mutableIntStateOf(0)
    private val urlRevision = mutableIntStateOf(0)
    private val homeMode = mutableStateOf(false)
    private val floatingHeader = mutableStateOf(false)
    private val headerSettingsClicks = AtomicInteger()
    private val headerNewChatClicks = AtomicInteger()
    private val visibleConversation = mutableStateOf<LumoConversation?>(null)
    private var switchedChat: LumoConversation? = null
    private val stream = Channel<Pair<String, Boolean>>(Channel.UNLIMITED)
    private val completions = AtomicInteger()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var restoration: StateRestorationTester
    private var focusManager: FocusManager? = null

    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        // This is foreground transcript/Send QA, not ChatResponseService admission QA.
        // Keep the namespaced ContextWrapper (and its isolated preferences) intact.
        // Build 60 now defaults background replies on; that path requires a real Application.
        // Pin only this fixture to the user's foreground-only setting, like ForegroundReplyFixture.
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean("chat_history_saving", false)
            .putBoolean(BackgroundResponseSettings.KEY, false).commit())
        assertFalse(BackgroundResponseSettings.enabled(isolated))
        compose.runOnUiThread {
            chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LUMO,
                completion = ChatCompletionBackend { _, _, _, _, update ->
                    completions.incrementAndGet()
                    var result: String
                    do {
                        val step = stream.receive()
                        result = step.first
                        update(result)
                    } while (!step.second)
                    result
                })
            chat.restore((0..39).map { LumoMessage("assistant", "Synthetic message row $it") }, "")
        }
        restoration = StateRestorationTester(compose)
        restoration.setContent {
            val currentFocus = LocalFocusManager.current
            SideEffect { focusManager = currentFocus }
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Surface(Modifier.fillMaxSize()) {
                        val pager = rememberPagerState(initialPage = 1, pageCount = { 3 })
                        HorizontalPager(pager, Modifier.fillMaxSize().testTag("chat-scroll-pager")) { page ->
                            if (page == 1) key(generation.intValue) {
                                val url = "ripple-test://$prefix/${generation.intValue}" +
                                    if (urlRevision.intValue == 0) "" else "/home-${urlRevision.intValue}"
                                HomeHeaderOverlay(Modifier.fillMaxSize(), enabled = floatingHeader.value, header = {
                                    Row(Modifier.fillMaxWidth().testTag("scroll-floating-header")
                                        .padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text("Ripple")
                                        Spacer(Modifier.weight(1f))
                                        HomeHeaderActions(onOpenSettings = { headerSettingsClicks.incrementAndGet() })
                                    }
                                }) { headerHeight ->
                                    LumoChatContent(url, Modifier.fillMaxSize(), null,
                                        home = homeMode.value, conversationOverride = visibleConversation.value ?: chat,
                                        homeTopContentPadding = headerHeight,
                                        onHomeNewChat = { headerNewChatClicks.incrementAndGet() },
                                        onNewChat = { headerNewChatClicks.incrementAndGet() },
                                        composerHeader = if (homeMode.value) null else { actions ->
                                            AssistantProviderPicker(visibleConversation.value ?: chat, busy = false,
                                                onInteraction = {}, onChoose = { _, _ -> error("Scroll fixture must never switch provider") },
                                                onOpenSettings = {}, inlineComposer = true,
                                                composerActions = { actions() })
                                        })
                                }
                            } else Text("Synthetic neighbouring page $page")
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Synthetic message row 39").assertIsDisplayed()
    }

    @After fun cleanup() {
        compose.runOnUiThread { switchedChat?.close(); if (::chat.isInitialized) chat.close() }
        stream.close()
        compose.waitForIdle()
        synchronized(preferenceNames) { preferenceNames.toList() }.forEach {
            compose.activity.deleteSharedPreferences(prefix + it)
        }
    }

    @Test fun restoredChatStartsAtLatestWithoutRefollowingUnsubmittedRows() = evidence("restore") {
        // Before the fix, the restored chat crashes while Pager is measuring.
        val before = scrollPosition()
        compose.runOnIdle { chat.messages += LumoMessage("assistant", "Synthetic appended reply") }
        assertEquals(before, scrollPosition(), .002f)
        compose.runOnIdle { generation.intValue++ }
        compose.onNodeWithText("Synthetic appended reply").assertIsDisplayed()
        assertEquals(0, completions.get())
        JSONObject().put("initialLatestVisible", true).put("unsubmittedAppendDidNotScroll", true)
            .put("pagerRemountLatestVisible", true)
    }

    @Test fun readingOlderMessagesIsNotInterruptedByAppendOrSend() = evidence("history") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeDown(startY = height * .2f, endY = height * .8f)
        }
        val anchorTag = "chat-message-${chat.messages[20].id}"
        compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag(anchorTag))
        val anchor = rowBounds(anchorTag)
        compose.runOnIdle { chat.messages += LumoMessage("assistant", "Synthetic reply while reading history") }
        assertRowPosition(anchor, anchorTag)
        send("Synthetic request while still reading older messages")
        assertRowPosition(anchor, anchorTag)
        publish(longReply(70))
        assertRowPosition(anchor, anchorTag)
        publish(longReply(70), finish = true)
        assertRowPosition(anchor, anchorTag)
        assertFalse(isAtBottom())
        assertEquals(1, completions.get())
        JSONObject().put("manualHistoryPreserved", true).put("unsubmittedAppendDidNotScroll", true)
            .put("sendStreamAndCompletionDidNotDragHistory", true).put("rowTolerancePixels", 2)
    }

    @Test fun attachedSendFollowsGrowingReplyAndCompletion() = evidence("send-stream") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        assertTrue("This case explicitly opts into continuous reply following", ChatAutoFollowPreferences.enabled(isolated))
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).contains(ChatAutoFollowPreferences.KEY))
        val submitted = send("Synthetic stream request")
        compose.onNodeWithText(submitted).assertIsDisplayed()
        publish(OPENING)
        compose.onNodeWithText(OPENING).assertIsDisplayed()
        compose.waitUntil(5_000) { isAtBottom() }
        val start = scrollPosition()
        publish(longReply(70))
        compose.waitUntil(5_000) { isAtBottom() }
        assertTrue("An attached viewport follows the growing reply", scrollPosition() > start)
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        screenshot("stream-long")
        publish(longReply(100), finish = true)
        compose.waitUntil(5_000) { isAtBottom() }
        compose.onNodeWithTag("chat-message-${chat.messages.last().id}").assertIsDisplayed()
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        assertEquals(1, completions.get())
        JSONObject().put("attachedStreamFollowed", true).put("completionAtBottom", true)
            .put("initialScrollPosition", start).put("finalScrollPosition", scrollPosition())
    }

    @Test fun missingPreferenceKeepsResponseOpeningAcrossLongStreamAndCompletion() = evidence("default-response-start") {
        assertMissingFollowPreference()
        send("Synthetic request whose opening must remain readable")
        publish(OPENING)
        val openingTop = responseOpeningTop()
        val streamTop = rowBounds("chat-response").top
        publish(longReply(90))
        assertEquals("Streaming must preserve the real response row top", streamTop, rowBounds("chat-response").top, 2f)
        assertEquals("The opening text stays visible while the reply grows", openingTop, responseOpeningTop(), 2f)
        assertFalse("A long response is not forced to its tail", isAtBottom())
        publish(longReply(120), finish = true)
        val completed = "chat-message-${chat.messages.last().id}"
        assertEquals("Completion must preserve the response start", streamTop, rowBounds(completed).top, 2f)
        assertEquals("The opening text stays visible after completion", openingTop, responseOpeningTop(), 2f)
        assertFalse(isAtBottom())
        // The alternative does not disable the user's explicit jump control.
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeDown(startY = height * .35f, endY = height * .65f, durationMillis = 300)
        }
        compose.onNodeWithTag("chat-jump-bottom").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { isAtBottom() }
        assertEquals(1, completions.get())
        assertMissingFollowPreference()
        JSONObject().put("autoFollow", false).put("preferenceMissingBeforeAndAfter", true).put("openingTextStayedVisible", true)
            .put("streamAndCompletionPreservedTopPixels", true).put("explicitJumpReachedTail", true)
            .put("openingTopPixels", openingTop).put("rowTolerancePixels", 2)
    }

    @Test fun autoFollowOffOwnSendLeavesHistoryAndFollowsNewTurnOnce() = evidence("follow-off-own-send") {
        compose.runOnIdle { homeMode.value = true; ChatAutoFollowPreferences.setEnabled(isolated, false) }
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeDown(startY = height * .2f, endY = height * .8f, durationMillis = 300)
        }
        compose.onNodeWithTag("chat-messages").performScrollToNode(hasText("Synthetic message row 10"))
        compose.onNodeWithText("Synthetic message row 10").assertIsDisplayed()
        val historyPosition = scrollPosition()
        val submitted = send("Synthetic explicit new request after reading old history")
        compose.onNodeWithText(submitted).assertIsDisplayed()
        compose.onNodeWithTag("chat-response").assertIsDisplayed()
        assertTrue("An accepted own Send leaves the old history position", scrollPosition() > historyPosition)
        publish(OPENING)
        val openingTop = responseOpeningTop()
        publish(longReply(90))
        assertEquals("Own Send follows once; later chunks preserve its opening", openingTop, responseOpeningTop(), 2f)
        assertFalse(isAtBottom())
        val beforeManual = rowBounds("chat-response").top
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeUp(startY = height * .8f, endY = height * .2f, durationMillis = 300)
        }
        val readingTop = rowBounds("chat-response").top
        val readingPosition = scrollPosition()
        assertTrue("Default/off still permits freely reading further into a long reply", readingTop < beforeManual - 2f)
        publish(longReply(100))
        assertEquals(readingTop, rowBounds("chat-response").top, 2f)
        assertEquals(readingPosition, scrollPosition(), .002f)
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeDown(startY = height * .4f, endY = height * .6f, durationMillis = 300)
        }
        assertTrue("Manual scrolling back toward the opening remains free", rowBounds("chat-response").top > readingTop + 2f)
        compose.onNodeWithTag("chat-jump-bottom").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { isAtBottom() }
        val jumpedTop = rowBounds("chat-response").top
        val jumpedPosition = scrollPosition()
        publish(longReply(120))
        assertEquals("Jump is one explicit move and does not enable continuous following", jumpedTop, rowBounds("chat-response").top, 2f)
        assertEquals(jumpedPosition, scrollPosition(), .002f)
        assertFalse(isAtBottom())
        publish(longReply(130), finish = true)
        assertEquals("Completion keeps the reader's chosen position", jumpedTop, rowBounds("chat-message-${chat.messages.last().id}").top, 2f)
        assertEquals(jumpedPosition, scrollPosition(), .002f)
        assertFalse(isAtBottom())
        assertEquals(1, completions.get())
        assertFalse(ChatAutoFollowPreferences.enabled(isolated))
        JSONObject().put("home", true).put("autoFollow", false).put("acceptedOwnSendFollowed", true)
            .put("manualReadingStayedFreeAndStable", true).put("explicitJumpDidNotEnableContinuousFollowing", true)
            .put("laterStreamAndCompletionPreservedReadingPosition", true).put("rowTolerancePixels", 2)
    }

    @Test fun firstLongStreamingChunkIsAlreadyPresentBeforeOwnSendLayoutAndStillOpensAtItsStart() = evidence("default-first-long-chunk") {
        assertMissingFollowPreference()
        sendBeforeFirstReplyLayout("Synthetic immediate first-chunk request", longReply(90), finish = false)
        val opening = responseOpeningTop()
        val top = rowBounds("chat-response").top
        assertFalse(isAtBottom())
        publish(longReply(110))
        assertEquals(top, rowBounds("chat-response").top, 2f)
        assertEquals(opening, responseOpeningTop(), 2f)
        publish(longReply(130), finish = true)
        assertEquals(top, rowBounds("chat-message-${chat.messages.last().id}").top, 2f)
        assertEquals(opening, responseOpeningTop(), 2f)
        assertFalse(isAtBottom()); assertMissingFollowPreference()
        JSONObject().put("longFirstChunkReadyBeforeLayout", true).put("actualOpeningPixelsPreserved", true)
            .put("completionDidNotFollowTail", true).put("preferenceStayedMissing", true)
    }

    @Test fun firstLongCompletedReplyBeforeOwnSendLayoutStillOpensAtItsStart() = evidence("default-first-long-completion") {
        assertMissingFollowPreference()
        sendBeforeFirstReplyLayout("Synthetic immediate completed reply request", longReply(100), finish = true)
        val tag = "chat-message-${chat.messages.last().id}"
        val opening = responseOpeningTop()
        val top = rowBounds(tag).top
        assertFalse(isAtBottom())
        compose.runOnIdle { chat.messages += LumoMessage("assistant", "Synthetic later unsubmitted row") }
        assertEquals(top, rowBounds(tag).top, 2f)
        assertEquals(opening, responseOpeningTop(), 2f)
        assertFalse(isAtBottom()); assertMissingFollowPreference()
        assertEquals(1, completions.get())
        JSONObject().put("longFirstCompletionReadyBeforeLayout", true).put("actualOpeningPixelsVisible", true)
            .put("unsubmittedAppendStayedStill", true).put("preferenceStayedMissing", true)
    }

    @Test fun homeOversizedSendFollowsButPickerSuspendsUntilClosed() = evidence("oversized-send") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        compose.runOnIdle { homeMode.value = true }
        send((1..80).joinToString("\n") { "Synthetic user instruction section $it remains available in history." })
        compose.onNodeWithTag("chat-response").assertIsDisplayed()
        compose.waitUntil(5_000) { isAtBottom() }
        publish(OPENING)
        val responseBounds = rowBounds("chat-response")
        compose.onNodeWithTag("chat-model-selector").performClick()
        compose.onNodeWithTag("composer-model-choices").assertIsDisplayed()
        assertRowPosition(responseBounds, "chat-response")
        publish(longReply(70))
        assertRowPosition(responseBounds, "chat-response", sameHeight = false)
        assertFalse(isAtBottom())
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        compose.onNodeWithTag("chat-model-selector").performClick()
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.waitUntil(5_000) { isAtBottom() }
        publish(longReply(90))
        compose.waitUntil(5_000) { isAtBottom() }
        publish(longReply(100), finish = true)
        compose.waitUntil(5_000) { isAtBottom() }
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        JSONObject().put("oversizedSendFollowsTail", true).put("pickerOpenPreservedRowPixels", true)
            .put("pickerCloseResumedFollowing", true).put("completionAtBottom", true)
    }

    @Test fun oversizedSentUserManualReadingRemainsStillDuringLaterChunks() = evidence("oversized-send-manual") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        compose.runOnIdle { homeMode.value = true }
        send((1..80).joinToString("\n") { "Synthetic oversized prompt section $it remains readable." })
        compose.onNodeWithTag("chat-response").assertIsDisplayed()
        publish(longReply(60))
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeDown(startY = height * .2f, endY = height * .8f, durationMillis = 300)
        }
        // Keep a compact visible history row as the pixel anchor, even if the long user row clips.
        val anchorTag = "chat-message-${chat.messages[39].id}"
        compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag(anchorTag))
        val anchorBounds = rowBounds(anchorTag)
        val reading = scrollPosition()
        publish(longReply(90))
        assertEquals(reading, scrollPosition(), .002f)
        assertRowPosition(anchorBounds, anchorTag)
        publish(longReply(90), finish = true)
        assertEquals(reading, scrollPosition(), .002f)
        assertRowPosition(anchorBounds, anchorTag)
        JSONObject().put("oversizedUserManualGesturePreserved", true).put("laterChunksDidNotFollow", true)
            .put("completionDidNotFollow", true)
    }

    @Test fun assistantPickerOpeningBeforeLayoutSuspendsThenResumesTailFollowing() = evidence("oversized-send-picker-race") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        val anchorTag = "chat-message-${chat.messages.last().id}"
        val anchorBounds = rowBounds(anchorTag)
        val openPicker = requireNotNull(compose.onNodeWithTag("assistant-model-selector").fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        val beforeCalls = completions.get()
        val prompt = (1..80).joinToString("\n") { "Synthetic picker race section $it fills the sent user row." }
        compose.runOnIdle {
            assertTrue(chat.send(prompt, explicitOnline = true, phoneActionHost = HomeClockActions.activity(isolated)))
            assertTrue(openPicker())
        }
        compose.waitUntil(5_000) { onMain { chat.busy && completions.get() == beforeCalls + 1 } }
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-choices").assertIsDisplayed()
        assertRowPosition(anchorBounds, anchorTag)
        publish(longReply(70))
        assertRowPosition(anchorBounds, anchorTag)
        // Completion while open must remain pending until the same picker closes.
        publish(longReply(90), finish = true)
        assertRowPosition(anchorBounds, anchorTag)
        compose.onNodeWithTag("assistant-model-selector").performClick()
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.waitUntil(5_000) { isAtBottom() }
        compose.onNodeWithTag("chat-message-${chat.messages.last().id}").assertIsDisplayed()
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        JSONObject().put("pickerOpenedBeforeSubmittedLayout", true).put("menuOpenPositionPreserved", true)
            .put("completionWhileOpenPreservedPosition", true).put("closeCaughtUpToCompletedTail", true)
    }

    @Test fun homePickerAlreadyOpenBeforeSendSuspendsAndCloseResumesFollowing() = evidence("send-with-picker-open") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        compose.runOnIdle { homeMode.value = true }
        val anchorTag = "chat-message-${chat.messages.last().id}"
        val anchor = rowBounds(anchorTag)
        compose.onNodeWithTag("chat-model-selector").performClick()
        compose.onNodeWithTag("composer-model-choices").assertIsDisplayed()
        send((1..80).joinToString("\n") { "Synthetic Home picker-open instruction section $it remains available in history." })
        assertRowPosition(anchor, anchorTag)
        publish(OPENING)
        assertRowPosition(anchor, anchorTag)
        compose.onNodeWithTag("chat-model-selector").performClick()
        compose.onNodeWithTag("composer-model-choices").assertDoesNotExist()
        compose.waitUntil(5_000) { isAtBottom() }
        publish(longReply(70))
        compose.waitUntil(5_000) { isAtBottom() }
        publish(longReply(90), finish = true)
        compose.waitUntil(5_000) { isAtBottom() }
        assertEquals(1, completions.get())
        JSONObject().put("pickerAlreadyOpenWhenSent", true).put("openPickerPreservedHistoryPixels", true)
            .put("closeResumedTailFollowing", true).put("completionAtBottom", true).put("rowTolerancePixels", 2)
    }

    @Test fun manualUpwardScrollDetachesUntilARealGestureReturnsToBottom() = evidence("manual-stream") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        send("Synthetic manual reading request")
        publish(longReply(60))
        compose.waitUntil(5_000) { isAtBottom() }
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeDown(startY = height * .2f, endY = height * .8f, durationMillis = 300)
        }
        val reading = scrollPosition()
        val responseBounds = rowBounds("chat-response")
        publish(longReply(90))
        assertEquals(reading, scrollPosition(), .002f)
        assertRowPosition(responseBounds, "chat-response", sameHeight = false)
        compose.onNodeWithTag("chat-jump-bottom").assertIsDisplayed()
        // Opening/closing a picker while detached must not act like Jump to bottom.
        compose.onNodeWithTag("assistant-model-selector").performClick()
        assertRowPosition(responseBounds, "chat-response", sameHeight = false)
        compose.onNodeWithTag("assistant-model-selector").performClick()
        assertRowPosition(responseBounds, "chat-response", sameHeight = false)
        assertFalse(isAtBottom())
        returnToBottomByGesture()
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        publish(longReply(120))
        compose.waitUntil(5_000) { isAtBottom() }
        publish(longReply(130), finish = true)
        compose.waitUntil(5_000) { isAtBottom() }
        JSONObject().put("manualUpwardGestureDetached", true).put("pickerDidNotReattach", true)
            .put("realBottomGestureReattached", true).put("laterStreamAndCompletionFollowed", true)
    }

    @Test fun assistantArrowReattachesAndLaterChunksFollow() = evidence("arrow") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        send("Synthetic arrow request")
        publish(longReply(60))
        val response = compose.onNodeWithTag("chat-response")
        // Real upward history consumption immediately replaces New in its shared slot.
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        val newSlot = compose.onNodeWithTag("home-new-chat").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeDown(startY = height * .4f, endY = height * .6f, durationMillis = 300)
        }
        val arrow = compose.onNodeWithTag("chat-jump-bottom")
        compose.onAllNodesWithTag("chat-jump-bottom").assertCountEquals(1)
        arrow.assertIsDisplayed()
        val button = arrow.fetchSemanticsNode().boundsInRoot
        val send = compose.onNodeWithContentDescription("Stop response").fetchSemanticsNode().boundsInRoot
        val density = compose.activity.resources.displayMetrics.density
        assertTrue("Arrow is compact", button.width <= 48f * density + 1f)
        assertEquals("Arrow occupies the New-chat slot", newSlot, button)
        assertTrue("Arrow is in the row above Send", send.center.y > button.center.y)
        val composer = compose.onNodeWithTag("chat-composer").fetchSemanticsNode().boundsInRoot
        assertTrue("Arrow belongs inside the composer", button.top >= composer.top && button.bottom <= composer.bottom)
        arrow.assert(hasAnyAncestor(hasTestTag("home-model-row")))
        compose.onNodeWithTag("home-new-chat").assertDoesNotExist()
        assertFalse(isAtBottom())
        val before = scrollPosition()
        arrow.performClick()
        compose.waitUntil(5_000) { isAtBottom() }
        arrow.assertDoesNotExist()
        assertTrue(scrollPosition() > before)
        response.assertIsDisplayed()
        screenshot("arrow-bottom")
        val bottom = scrollPosition()
        publish(longReply(100))
        compose.waitUntil(5_000) { isAtBottom() }
        assertTrue(scrollPosition() > bottom)
        publish(longReply(110), finish = true)
        compose.waitUntil(5_000) { isAtBottom() }
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        JSONObject().put("arrowDisplayed", true).put("singleArrowReplacesNewChat", true)
            .put("touchTargetDp", button.width / density).put("explicitBottomReached", true)
            .put("laterStreamAndCompletionFollowed", true).put("beforeArrowPosition", before)
            .put("afterArrowPosition", bottom).put("afterLaterChunkPosition", scrollPosition())
    }

    @Test fun savedDetachedViewportSurvivesRestorationAndLaterStreamCompletion() = evidence("saved-viewport") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        send("Synthetic saved viewport request")
        publish(longReply(60))
        compose.waitUntil(5_000) { isAtBottom() }
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeDown(startY = height * .2f, endY = height * .8f, durationMillis = 300)
        }
        val anchorTag = "chat-message-${chat.messages[39].id}"
        compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag(anchorTag))
        val reading = scrollPosition()
        val anchor = rowBounds(anchorTag)
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(reading, scrollPosition(), .002f)
        assertRowPosition(anchor, anchorTag)
        assertEquals(1, completions.get())
        publish(longReply(90))
        assertRowPosition(anchor, anchorTag)
        publish(longReply(100), finish = true)
        assertRowPosition(anchor, anchorTag)
        assertFalse(isAtBottom())
        JSONObject().put("savedDetachedViewportPreserved", true).put("backendCalls", completions.get())
            .put("laterStreamAndCompletionDidNotReattach", true).put("rowTolerancePixels", 2)
    }

    @Test fun homeChatUsesTheSameFollowDetachAndJumpPolicy() = evidence("home") {
        compose.runOnIdle { ChatAutoFollowPreferences.setEnabled(isolated, true) }
        compose.runOnIdle { homeMode.value = true }
        send("Synthetic home chat request")
        publish(longReply(60))
        compose.waitUntil(5_000) { isAtBottom() }
        publish(longReply(90))
        compose.waitUntil(5_000) { isAtBottom() }
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        compose.onNodeWithTag("chat-messages").performTouchInput {
            swipeDown(startY = height * .4f, endY = height * .6f, durationMillis = 300)
        }
        val reading = rowBounds("chat-response")
        publish(longReply(100))
        assertRowPosition(reading, "chat-response", sameHeight = false)
        compose.onNodeWithTag("chat-jump-bottom").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { isAtBottom() }
        publish(longReply(120))
        compose.waitUntil(5_000) { isAtBottom() }
        publish(longReply(130), finish = true)
        compose.waitUntil(5_000) { isAtBottom() }
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        screenshot("home-reading")
        JSONObject().put("home", true).put("streamFollowed", true).put("manualGestureDetached", true)
            .put("explicitBottomReattached", true).put("laterStreamAndCompletionFollowed", true)
    }

    @Test fun homeMessagesScrollBehindFloatingHeaderWhileSearchAndControlsRemainUsable() = evidence("floating-header") {
        compose.runOnIdle { homeMode.value = true; floatingHeader.value = true }
        val list = compose.onNodeWithTag("chat-messages")
        val header = compose.onNodeWithTag("scroll-floating-header").fetchSemanticsNode().boundsInRoot
        val viewport = list.fetchSemanticsNode().boundsInRoot
        assertEquals("Transcript viewport reaches the top behind the header", header.top, viewport.top, 2f)
        val target = chat.messages[20]
        compose.runOnIdle { chat.jumpToSearchMessage(target.id) }
        val row = compose.onNodeWithTag("chat-message-${target.id}")
        compose.waitForIdle()
        assertTrue("A search jump leaves its message below the controls",
            row.fetchSemanticsNode().boundsInRoot.top >= header.bottom - 2f)
        val newSlot = compose.onNodeWithTag("home-new-chat").fetchSemanticsNode().boundsInRoot
        list.performTouchInput {
            swipeDown(startY = height * .45f, endY = height * .50f, durationMillis = 600)
        }
        list.performTouchInput {
            val start = height * .7f
            swipe(start = androidx.compose.ui.geometry.Offset(width * .5f, start),
                end = androidx.compose.ui.geometry.Offset(width * .5f, start - header.height * .9f),
                durationMillis = 600)
        }
        val scrolled = row.fetchSemanticsNode().boundsInRoot
        assertTrue("Manual scrolling carries visible text into the header area", scrolled.top < header.bottom - 8f)
        assertTrue("The row remains visible in the full-height viewport", scrolled.bottom > viewport.top)
        compose.onNodeWithTag("home-new-chat").assertDoesNotExist()
        val composer = compose.onNodeWithTag("home-composer").fetchSemanticsNode().boundsInRoot
        val arrow = compose.onNodeWithTag("chat-jump-bottom").assertIsDisplayed().assertIsEnabled()
        val arrowBounds = arrow.fetchSemanticsNode().boundsInRoot
        assertEquals("History arrow replaces New in the same slot", newSlot, arrowBounds)
        assertTrue("History arrow is inside the Home composer", arrowBounds.top >= composer.top && arrowBounds.bottom <= composer.bottom)
        arrow.assert(hasAnyAncestor(hasTestTag("home-model-row")))
        compose.onNodeWithContentDescription("Settings").assertIsEnabled().performTouchInput { click() }
        arrow.performTouchInput { click() }
        compose.waitUntil(5_000) { isAtBottom() }
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        val newChat = compose.onNodeWithTag("home-new-chat").assertIsDisplayed().assertIsEnabled()
        val newChatBounds = newChat.fetchSemanticsNode().boundsInRoot
        assertEquals(newSlot, newChatBounds)
        newChat.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals("Settings receives a physical tap above the transcript", 1, headerSettingsClicks.get())
            assertEquals("New chat receives a physical tap after reaching bottom", 1, headerNewChatClicks.get())
        }
        screenshot("floating-header")
        JSONObject().put("viewportReachesHeaderTop", true).put("searchTargetBelowHeader", true)
            .put("manualScrollBehindHeader", true).put("headerPhysicalTaps", 1).put("composerNewChatTap", true)
            .put("historyArrowReplacesNewChat", true).put("realBottomRestoresNew", true)
            .put("historyArrowTopPixels", arrowBounds.top).put("composerTopPixels", composer.top)
            .put("newChatTopPixels", newChatBounds.top)
    }

    @Test fun shortChatHasNoJumpButtonAndCompletedReplyCanBeCopied() = evidence("reply-copy") {
        val reply = "A short synthetic reply with Unicode: Merhaba, dünya!"
        compose.runOnIdle {
            // restore intentionally refuses to replace an already populated
            // conversation. Switch to a genuinely fresh short-chat fixture.
            val replacement = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LUMO,
                completion = ChatCompletionBackend { _, _, _, _, _ ->
                    completions.incrementAndGet()
                    error("Copying a restored reply must not submit a request")
                })
            replacement.restore(listOf(LumoMessage("user", "Short request"), LumoMessage("assistant", reply)), "")
            switchedChat = replacement
            visibleConversation.value = replacement
            urlRevision.intValue++
        }
        compose.onNodeWithText(reply).assertIsDisplayed()
        compose.onNodeWithTag("chat-jump-bottom").assertDoesNotExist()
        compose.onNodeWithContentDescription("Share reply").assertIsDisplayed()
        // Semantics actions can run while another task owns input focus. Android
        // denies primaryClip reads in that state, even when the Compose tree is
        // resumed. Bring this existing fixture forward before testing the real
        // system clipboard; preserve the instance and its restored conversation.
        onMain {
            val host = compose.activity
            host.startActivity(Intent(host.intent).setFlags(
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        compose.waitUntil(10_000) { onMain { compose.activity.window.decorView.hasWindowFocus() } }
        onMain {
            val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)
            // A previous run's identical reply must not satisfy this assertion.
            if (android.os.Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
            else clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Ripple copy fixture", prefix))
        }
        compose.onNodeWithContentDescription("Copy reply").assertIsDisplayed().performClick()
        var copied: String? = null
        compose.waitUntil(5_000) {
            copied = onMain {
                val host = compose.activity
                if (!host.window.decorView.hasWindowFocus()) null else {
                    val clip = host.getSystemService(android.content.ClipboardManager::class.java).primaryClip
                    if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
                }
            }
            copied != null
        }
        assertEquals(reply, copied)
        assertEquals(0, completions.get())
        JSONObject().put("shortChatNoArrow", true).put("exactReplyCopied", true).put("shareControlVisible", true)
            .put("clipboardReadFromFocusedHost", true)
    }

    @Test fun equalSizedHomeUrlSwitchRestoresLatestWithoutRecreatingTheChatView() = evidence("home-url-switch") {
        compose.runOnIdle { homeMode.value = true }
        compose.onNodeWithTag("chat-messages").performScrollToNode(hasText("Synthetic message row 0"))
        compose.onNodeWithText("Synthetic message row 0").assertIsDisplayed()
        val retainedPagerKey = generation.intValue
        compose.runOnIdle {
            val replacement = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LUMO,
                completion = ChatCompletionBackend { _, _, _, _, _ ->
                    completions.incrementAndGet()
                    error("Switching a restored home URL must not submit a request")
                })
            replacement.restore((0..39).map { LumoMessage("assistant", "Synthetic switched home row $it") }, "")
            assertEquals(chat.messages.size, replacement.messages.size)
            assertEquals(chat.submitted, replacement.submitted)
            switchedChat = replacement
            visibleConversation.value = replacement
            urlRevision.intValue++
        }
        compose.onNodeWithText("Synthetic switched home row 39").assertIsDisplayed()
        compose.onNodeWithText("Synthetic switched home row 0").assertIsNotDisplayed()
        compose.onNodeWithText("Synthetic message row 0").assertDoesNotExist()
        assertEquals(retainedPagerKey, generation.intValue)
        assertEquals(0, completions.get())
        screenshot("home-url-switch")
        JSONObject().put("home", true).put("equalMessageCounts", true).put("equalSubmittedCounts", true)
            .put("contentKeyUnchanged", true).put("newUrlLatestVisible", true).put("backendCalls", 0)
    }

    private fun assertMissingFollowPreference() {
        assertFalse("The real default is response-start mode", ChatAutoFollowPreferences.enabled(isolated))
        assertFalse("Reading/default behavior must not create an opt-out or opt-in",
            isolated.getSharedPreferences("circle_custom", 0).contains(ChatAutoFollowPreferences.KEY))
    }

    /** Hold Compose frames until the controlled backend has published the long first
     * result. This prevents a short placeholder layout from hiding the first-measure race. */
    private fun sendBeforeFirstReplyLayout(prompt: String, reply: String, finish: Boolean) {
        val before = completions.get()
        val frameTime = compose.mainClock.currentTime
        compose.mainClock.autoAdvance = false
        try {
            assertTrue(stream.trySend(reply to finish).isSuccess)
            compose.runOnUiThread {
                assertTrue(compose.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                assertTrue(chat.send(prompt, explicitOnline = true, phoneActionHost = HomeClockActions.activity(isolated)))
            }
            compose.waitUntil(5_000) { onMain {
                completions.get() == before + 1 && (if (finish)
                    !chat.busy && chat.messages.lastOrNull()?.text == reply else chat.streaming == reply)
            } }
            assertEquals("The first long result must exist before the first Compose frame", frameTime, compose.mainClock.currentTime)
            assertEquals(before + 1, completions.get())
            onMain { assertNull(chat.error); assertNull(chat.retryNotice) }
        } finally { compose.mainClock.autoAdvance = true }
        compose.waitForIdle()
    }

    private fun send(text: String): String {
        val before = completions.get()
        onMain {
            assertTrue("The real test Activity must be resumed for foreground Send",
                compose.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            assertTrue("The real test window must be visible", compose.activity.window.decorView.isShown)
            assertFalse("Only the isolated scrolling fixture is foreground-only", BackgroundResponseSettings.enabled(isolated))
        }
        compose.onNode(hasSetTextAction()).performTextInput(text)
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.waitUntil(5_000) { onMain {
            chat.error != null || chat.retryNotice != null ||
                chat.busy && chat.messages.lastOrNull()?.text == text && completions.get() == before + 1
        } }
        onMain {
            assertNull("Foreground Send must enter the controlled backend: ${chat.error}", chat.error)
            assertNull("Foreground Send must not be paused: ${chat.retryNotice}", chat.retryNotice)
            assertTrue(chat.busy)
            assertEquals("The real composer Send starts exactly one controlled request", before + 1, completions.get())
            assertEquals(text, chat.messages.lastOrNull()?.text)
        }
        onMain {
            focusManager?.clearFocus(force = true)
            compose.activity.currentFocus?.clearFocus()
            WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView)
                .hide(WindowInsetsCompat.Type.ime())
            compose.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(compose.activity.window.decorView.windowToken, 0)
        }
        compose.waitUntil(5_000) { onMain {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == false
        } }
        compose.waitForIdle()
        return text
    }

    private fun publish(text: String, finish: Boolean = false) {
        assertTrue(stream.trySend(text to finish).isSuccess)
        compose.waitUntil(5_000) { onMain {
            if (finish) !chat.busy && chat.messages.lastOrNull()?.text == text else chat.streaming == text
        } }
        compose.waitForIdle()
    }

    // Unclipped coordinates expose drift within a tall row; clipped bounds can hide it at the viewport edge.
    private fun rowBounds(tag: String): androidx.compose.ui.geometry.Rect {
        val bounds = compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
        val density = compose.activity.resources.displayMetrics.density
        return androidx.compose.ui.geometry.Rect(bounds.left.value * density, bounds.top.value * density,
            bounds.right.value * density, bounds.bottom.value * density)
    }

    /** Unclipped text coordinates prove the actual opening is in view, rather
     * than accepting any visible clipped part of a long response node. */
    private fun responseOpeningTop(): Float {
        val opening = compose.onNodeWithText(OPENING.lineSequence().first(), substring = true)
            .assertIsDisplayed().getUnclippedBoundsInRoot()
        val density = compose.activity.resources.displayMetrics.density
        val top = opening.top.value * density
        val viewport = compose.onNodeWithTag("chat-messages").fetchSemanticsNode().boundsInRoot
        assertTrue("The response opening must remain within the transcript viewport", top >= viewport.top - 2f && top < viewport.bottom - 2f)
        return top
    }

    private fun assertRowPosition(expected: androidx.compose.ui.geometry.Rect, tag: String, sameHeight: Boolean = true) {
        val actual = rowBounds(tag)
        assertEquals("$tag left stays fixed", expected.left, actual.left, 2f)
        assertEquals("$tag top stays fixed", expected.top, actual.top, 2f)
        assertEquals("$tag right stays fixed", expected.right, actual.right, 2f)
        if (sameHeight) assertEquals("$tag bottom stays fixed", expected.bottom, actual.bottom, 2f)
    }

    private fun scrollPosition(): Float {
        val range = compose.onNodeWithTag("chat-messages").fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
        return onMain { range.value() }
    }

    private fun isAtBottom(): Boolean {
        val range = compose.onNodeWithTag("chat-messages").fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
        return onMain { kotlin.math.abs(range.value() - range.maxValue()) < .001f }
    }

    private fun returnToBottomByGesture() {
        var gestures = 0
        while (!isAtBottom() && gestures++ < 30) {
            compose.onNodeWithTag("chat-messages").performTouchInput {
                swipeUp(startY = height * .85f, endY = height * .15f, durationMillis = 300)
            }
            compose.waitForIdle()
        }
        assertTrue("Actual downward history scrolling reaches the true tail", isAtBottom())
    }

    private fun longReply(lines: Int) = OPENING + (1..lines).joinToString("", prefix = "\n") {
        "Synthetic response line $it stays available for reading.\n"
    }

    private fun screenshot(name: String) {
        val directory = File(instrumentation.targetContext.filesDir, "validation").apply { mkdirs() }
        val image = compose.onNodeWithTag("chat-messages").captureToImage().asAndroidBitmap()
        File(directory, "ripple126-chat-scroll-$name.png").outputStream().use {
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun evidence(name: String, check: () -> JSONObject) {
        val directory = File(instrumentation.targetContext.filesDir, "validation").apply { mkdirs() }
        try {
            val report = check().put("passed", true).put("controlledBackend", true)
                .put("networkUsed", false).put("case", name)
            File(directory, "ripple126-chat-scroll-$name.json").writeText(report.toString(2))
            // Auxiliary evidence is progress, not a second JUnit test finish.
            instrumentation.sendStatus(2, Bundle().apply { putString("chatScroll", "$name passed") })
        } catch (failure: Throwable) {
            runCatching {
                val report = JSONObject().put("passed", false).put("case", name).put("error", failure.toString())
                    .put("semantics", compose.onRoot(useUnmergedTree = true).printToString(maxDepth = 15).take(32_000))
                val image = instrumentation.uiAutomation.takeScreenshot()
                if (image != null) try {
                    File(directory, "ripple126-chat-scroll-$name-failure.png").outputStream().use {
                        image.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { image.recycle() }
                File(directory, "ripple126-chat-scroll-$name-failure.json").writeText(report.toString(2))
            }
            throw failure
        }
    }

    private fun <T> onMain(action: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = action() }
        @Suppress("UNCHECKED_CAST") return value as T
    }

    companion object { private const val OPENING = "Start of the new synthetic response.\nRead from here." }
}
