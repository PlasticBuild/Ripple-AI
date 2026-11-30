package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Isolated preferences and synthetic replies only; no registry/history, model, GPS or helper network. */
@RunWith(AndroidJUnit4::class)
class OnlineHelpUiInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var isolated: Context
    private lateinit var chat: LumoConversation
    private val prefix = "online-help-ui-${UUID.randomUUID()}-"
    private val preferenceNames = mutableSetOf<String>()
    private val visible = mutableStateOf(true)
    private val attempts = AtomicInteger()
    private val onlineCompletions = AtomicInteger()
    private val declines = AtomicInteger()

    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(AssistantHelpSettings.ONLINE_KEY, true)
            .putBoolean(AssistantHelpSettings.ASK_ONLINE_KEY, true)
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, false).commit()
    }

    @After fun cleanup() {
        // Restore the host before querying Compose after a deliberately paused test.
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnUiThread {
            visible.value = false
            if (::chat.isInitialized) chat.close()
        }
        compose.waitForIdle()
        synchronized(preferenceNames) { preferenceNames.toList() }.forEach {
            compose.activity.deleteSharedPreferences(prefix + it)
        }
    }

    private fun showChat(history: List<LumoMessage> = emptyList(), ghost: Boolean = false, search: GhostSearchRequest? = null) {
        compose.runOnUiThread {
            chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                ghost = ghost,
                completion = ChatCompletionBackend { _, _, _, _, _ ->
                    attempts.incrementAndGet()
                    if (chat.requestOnlineConsent(ChatProvider.LUMO, search)) {
                        onlineCompletions.incrementAndGet()
                        "Synthetic online answer"
                    } else {
                        declines.incrementAndGet()
                        "Synthetic local answer"
                    }
                })
            if (history.isNotEmpty()) chat.restore(history, "")
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated, LocalInterfaceTheme provides ThemeStyle.PRISMATIC) {
                MaterialTheme(colorScheme = darkColorScheme()) { Surface(Modifier.fillMaxSize()) {
                    if (visible.value) LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null,
                        conversationOverride = chat)
                } }
            }
        }
        compose.waitForIdle()
    }

    private fun sendQuestion(number: Int) {
        sendWithoutApprovalWait(number)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Check online with Lumo?").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText("Check online with Lumo?").assertIsDisplayed()
        compose.onNodeWithText("Your latest question and its attached photos or files will be sent to Lumo.", substring = true)
            .assertIsDisplayed()
    }

    private fun sendWithoutApprovalWait(number: Int) {
        compose.onNode(hasSetTextAction()).performTextInput("Synthetic online question $number")
        compose.onNodeWithContentDescription("Send message").performClick()
    }

    @Test fun conversationApprovalCoversNextTurnButSettingsCanRevokeIt() {
        showChat()
        sendQuestion(1)
        assertEquals(0, onlineCompletions.get())
        compose.onNodeWithText("Allow for this conversation").performClick()
        compose.waitUntil(5_000) { onlineCompletions.get() == 1 }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Synthetic online answer").fetchSemanticsNodes().size == 1 }
        sendWithoutApprovalWait(2)
        compose.waitUntil(5_000) { onlineCompletions.get() == 2 }
        compose.onNodeWithText("Check online with Lumo?").assertDoesNotExist()
        compose.runOnIdle { assertTrue(AssistantHelpSettings.askBeforeOnline(isolated)) }
        compose.waitUntil(5_000) { !chat.busy }
        compose.runOnUiThread { AssistantHelpSettings.setAskBeforeOnline(isolated, true) }
        sendQuestion(3)
        compose.onNodeWithContentDescription("Stay local").performClick()
        compose.waitUntil(5_000) { declines.get() == 1 }
        compose.runOnIdle {
            assertNull(chat.onlineConsentPending)
            assertEquals(3, attempts.get())
            assertEquals(2, onlineCompletions.get())
        }
    }

    @Test fun alwaysAllowPersistsOnlyAfterExplicitTapAndIsRevocable() {
        showChat(); sendQuestion(1)
        compose.runOnIdle { assertTrue(AssistantHelpSettings.askBeforeOnline(isolated)) }
        compose.onNodeWithText("Always allow").performClick()
        compose.waitUntil(5_000) { onlineCompletions.get() == 1 && !chat.busy }
        compose.runOnIdle { assertFalse(AssistantHelpSettings.askBeforeOnline(isolated)) }
        sendWithoutApprovalWait(2)
        compose.waitUntil(5_000) { onlineCompletions.get() == 2 && !chat.busy }
        compose.onNodeWithText("Check online with Lumo?").assertDoesNotExist()
        compose.runOnUiThread { AssistantHelpSettings.setAskBeforeOnline(isolated, true) }
        sendQuestion(3); compose.onNodeWithContentDescription("Stay local").performClick()
        compose.waitUntil(5_000) { declines.get() == 1 }
    }

    @Test fun declineDoesNotCompleteAnyOnlineHelperRequest() {
        showChat()
        sendQuestion(1)
        compose.onNodeWithContentDescription("Stay local").performClick()
        compose.waitUntil(5_000) { declines.get() == 1 }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Synthetic local answer").fetchSemanticsNodes().size == 1 }
        assertEquals(0, onlineCompletions.get())
        compose.onNodeWithText("Check online with Lumo?").assertDoesNotExist()
        compose.runOnIdle { assertNull(chat.onlineConsentPending) }
    }

    @Test fun stopClearsPendingAndStaleApprovalCannotCompleteIt() {
        showChat()
        sendQuestion(1)
        compose.runOnUiThread { chat.stop(); chat.approveOnlineOnce(true) }
        compose.waitForIdle()
        compose.onNodeWithText("Check online with Lumo?").assertDoesNotExist()
        compose.runOnIdle { assertNull(chat.onlineConsentPending); assertFalse(chat.busy) }
        assertEquals(0, onlineCompletions.get())
        sendQuestion(2)
        compose.onNodeWithContentDescription("Stay local").performClick()
        compose.waitUntil(5_000) { declines.get() >= 1 }
        assertEquals(0, onlineCompletions.get())
    }

    @Test fun oldRenderedDialogActionsCannotApproveOrDismissNewQuestion() {
        showChat()
        sendQuestion(1)
        // Keep the actual rendered callbacks rather than calling the conversation's
        // current-request helpers. A delayed touch must retain its original token.
        val staleAllow = requireNotNull(compose.onNodeWithText("Allow for this conversation")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val staleAlways = requireNotNull(compose.onNodeWithText("Always allow")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val staleDecline = requireNotNull(compose.onNodeWithContentDescription("Stay local")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnUiThread { chat.stop() }
        compose.waitForIdle()
        sendQuestion(2)
        val currentToken = compose.runOnIdle { requireNotNull(chat.onlineConsentToken) }
        compose.runOnUiThread { staleAllow(); staleAlways(); staleDecline() }
        compose.waitForIdle()
        compose.onNodeWithText("Check online with Lumo?").assertIsDisplayed()
        compose.runOnIdle { assertEquals(currentToken, chat.onlineConsentToken) }
        assertEquals(0, onlineCompletions.get())
        compose.runOnIdle { assertTrue(AssistantHelpSettings.askBeforeOnline(isolated)) }
        compose.onNodeWithContentDescription("Stay local").performClick()
        compose.waitUntil(5_000) { declines.get() >= 1 }
        assertEquals(0, onlineCompletions.get())
    }

    @Test fun activityPauseClearsPendingWithoutOnlineCompletion() {
        showChat()
        sendQuestion(1)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithText("Check online with Lumo?").assertDoesNotExist()
        compose.runOnIdle { assertNull(chat.onlineConsentPending) }
        assertEquals(0, onlineCompletions.get())
        assertEquals(1, attempts.get())
    }

    @Test fun restoredRepliesShowLocalSenderAndLumoMapsToolBadgesAboveBody() {
        showChat(listOf(
            LumoMessage("user", "Synthetic original question"),
            LumoMessage("assistant", "Synthetic restored answer", tools = listOf("Lumo", "Maps"))))
        compose.onNodeWithText("Local AI").assertIsDisplayed()
        compose.onNodeWithText("Lumo").assertIsDisplayed()
        compose.onNodeWithText("Maps").assertIsDisplayed()
        assertEquals(2, compose.onAllNodesWithContentDescription("with").fetchSemanticsNodes().size)
        val senderTop = compose.onNodeWithText("Local AI").fetchSemanticsNode().boundsInRoot.top
        val bodyTop = compose.onNodeWithText("Synthetic restored answer").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Tool attribution belongs above the reply", senderTop < bodyTop)
        assertEquals(0, attempts.get())
        assertEquals(0, onlineCompletions.get())
    }

    @Test fun ghostHelperHasOnlyOnceOrCancelAndAsksAgainEvenWhenAlwaysAllowWasSaved() {
        showChat(ghost = true)
        compose.runOnUiThread { AssistantHelpSettings.setAskBeforeOnline(isolated, false) }
        repeat(2) { index ->
            sendWithoutApprovalWait(index + 1)
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Check online with Lumo?").fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText("Allow for this conversation").assertDoesNotExist()
            compose.onNodeWithText("Always allow").assertDoesNotExist()
            compose.onNodeWithText("Original photos stay on this device.", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Allow once").performClick()
            compose.waitUntil(5_000) { onlineCompletions.get() == index + 1 && !chat.busy }
        }
        compose.runOnIdle { assertFalse(AssistantHelpSettings.askBeforeOnline(isolated)) }
    }

    @Test fun ghostSearchWarningNamesExactQueryDestinationsAndPublicPageDisclosure() {
        val search = GhostSearchRequest("Synthetic private search", listOf(OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO))
        showChat(ghost = true, search = search)
        compose.runOnUiThread { AssistantHelpSettings.setAskBeforeOnline(isolated, false) }
        sendWithoutApprovalWait(1)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Search online in Ghost?").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("Synthetic private search", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Brave, DuckDuckGo", substring = true).assertIsDisplayed()
        compose.onNodeWithText("IP address", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Always allow").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) { declines.get() == 1 }
        assertEquals(0, onlineCompletions.get())
    }
}
