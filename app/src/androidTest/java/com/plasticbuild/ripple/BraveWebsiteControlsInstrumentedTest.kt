package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Actual native review controls, isolated preferences, synthetic replies; never loads Brave/WebView. */
@RunWith(AndroidJUnit4::class)
class BraveWebsiteControlsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val prefix = "brave-controls-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private lateinit var isolated: Context
    private lateinit var scope: CoroutineScope
    private lateinit var broker: BraveWebsiteBroker
    private lateinit var chat: LumoConversation
    private val calls = AtomicInteger()

    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(names) { names += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        isolated.getSharedPreferences("circle_custom", 0).edit().putBoolean("chat_history_saving", false).commit()
        compose.runOnUiThread {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            broker = BraveWebsiteBroker(isolated, false) { true }
            chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.BRAVE,
                completion = ChatCompletionBackend { _, _, _, _, _ -> calls.incrementAndGet(); error("Review controls must not submit") })
        }
    }
    @After fun cleanup() {
        compose.runOnUiThread { broker.clearTransient(); scope.cancel(); chat.close() }
        compose.waitForIdle()
        synchronized(names) { names.toList() }.forEach { compose.activity.deleteSharedPreferences(prefix + it) }
    }

    private fun controls() = compose.setContent {
        CompositionLocalProvider(LocalContext provides isolated) {
            MaterialTheme { Column {
                BraveWebsiteControls(broker, fillDraft = { chat.draft = it },
                    canUseProposal = { BraveNativeToolReview.supported(isolated, it, emptyList()) })
                TextButton(onClick = { chat.send(chat.draft) }) { Text("Send synthetic draft") }
            } }
        }
    }
    private fun prepareProposal(command: String) {
        compose.runOnUiThread {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(broker.requests) { BraveWebsiteRequests.request("Suggest a synthetic operation", emptyList(), BraveWebsitePurpose.ANSWER) }
            }
        }
        compose.waitUntil(5_000) { broker.pending != null }
        compose.runOnUiThread {
            val pending = requireNotNull(broker.pending)
            broker.approve(pending, false)
            val raw = org.json.JSONObject().put("ripple_tool", org.json.JSONObject().put("name", "text")
                .put("arguments", org.json.JSONObject().put("request", command))).toString()
            broker.accept(pending, BraveWebsiteReply(raw, emptyList()))
        }
        compose.waitUntil(5_000) { broker.toolProposal != null }
    }

    @Test fun supportedToolReviewFillsComposerAndExecutesOnlyAfterFreshExplicitSend() {
        LocalUtilitySettings.setEnabled(isolated, true)
        controls()
        val command = "local tool uppercase {\"input\":\"Bonjour, comment allez-vous ?\",\"options\":{}}"
        prepareProposal(command)
        compose.onNodeWithText("Review proposed text operation").performClick()
        compose.onNodeWithText("Review in composer").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(command, chat.draft); assertEquals(0, chat.submitted)
            assertTrue(chat.messages.isEmpty()); assertFalse(chat.busy); assertEquals(0, calls.get())
            assertNull(broker.toolProposal)
        }
        compose.onNodeWithText("Review proposed text operation").assertDoesNotExist()
        compose.onNodeWithText("Send synthetic draft").performClick()
        compose.waitUntil(5_000) { !chat.busy && chat.messages.any { it.role == "assistant" } }
        compose.runOnIdle {
            assertEquals(1, chat.submitted); assertEquals(command, chat.messages.first().text)
            assertTrue(chat.messages.last().text.contains("BONJOUR, COMMENT ALLEZ-VOUS ?"))
            assertEquals(listOf(AssistantLocalUtilities.NAME), chat.messages.last().tools)
            assertEquals(0, calls.get()); assertNull(broker.pending)
        }
    }

    @Test fun unsupportedWebsiteCommandStaysBlockedEvenWhenUtilitiesAreEnabled() {
        LocalUtilitySettings.setEnabled(isolated, true)
        controls()
        val unsupported = "Convert to uppercase: Bonjour, comment allez-vous ?"
        compose.runOnIdle { assertSame(AssistantLocalUtilities.Decision.None, AssistantLocalUtilities.decide(isolated, unsupported)) }
        prepareProposal(unsupported)
        compose.onNodeWithText("Review proposed text operation").performClick()
        compose.onNodeWithText("Review in composer").assertIsNotEnabled()
        compose.onNodeWithText("Dismiss").performClick()
        compose.runOnIdle {
            assertEquals("", chat.draft); assertEquals(0, chat.submitted)
            assertTrue(chat.messages.isEmpty()); assertEquals(0, calls.get())
        }
    }

    @Test fun disabledToolReviewCannotFillComposerAndDismissesWithoutExecution() {
        LocalUtilitySettings.setEnabled(isolated, false)
        controls()
        prepareProposal("local tool uppercase {\"input\":\"synthetic sample\"}")
        compose.onNodeWithText("Review proposed text operation").performClick()
        compose.onNodeWithText("Review in composer").assertIsNotEnabled()
        compose.onNodeWithText("Dismiss").performClick()
        compose.runOnIdle {
            assertEquals("", chat.draft); assertEquals(0, chat.submitted)
            assertTrue(chat.messages.isEmpty()); assertEquals(0, calls.get()); assertNull(broker.toolProposal)
        }
    }

    @Test fun nativePreviewCancelNeverCreatesBrowserProfileOrSubmitsChat() {
        var outcome: Deferred<Result<BraveWebsiteReply>>? = null
        compose.runOnUiThread {
            outcome = scope.async(start = CoroutineStart.UNDISPATCHED) { runCatching {
                withContext(broker.requests) { BraveWebsiteRequests.request("Synthetic current question",
                    listOf(BraveVisibleMessage("user", "Earlier private synthetic message")), BraveWebsitePurpose.ANSWER) }
            } }
        }
        compose.waitUntil(5_000) { broker.pending != null }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { BraveWebsiteHost(broker) } }
        }
        compose.onNodeWithText("Send to Ask Brave website?").assertIsDisplayed()
        compose.onNodeWithText("Earlier private synthetic message", substring = true).assertDoesNotExist()
        lateinit var request: BraveWebsiteBroker.Request
        compose.runOnIdle {
            request = requireNotNull(broker.pending)
            assertNull(request.prompt); assertNull(request.sessionId)
            assertEquals(0, chat.submitted); assertEquals(0, calls.get())
        }
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) { requireNotNull(outcome).isCompleted }
        compose.runOnIdle {
            assertTrue(runBlocking { requireNotNull(outcome).await() }.exceptionOrNull() is CancellationException)
            assertNull(broker.pending); assertNull(request.sessionId)
            assertEquals(0, chat.submitted); assertEquals(0, calls.get())
        }
    }
}
