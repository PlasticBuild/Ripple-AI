package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Isolated real composer: readiness is supplied by its host, with no model or network work. */
@RunWith(AndroidJUnit4::class)
class ChatSubmissionReadinessInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var isolated: Context
    private lateinit var chat: LumoConversation
    private val prefix = "chat-readiness-${UUID.randomUUID()}-"
    private val preferenceNames = mutableSetOf<String>()
    private val ready = mutableStateOf(false)
    private val attempts = AtomicInteger()

    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        // Only this test's namespaced wrapper lacks a real Application. Exercise
        // foreground composition without changing the production admission check.
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean("chat_history_saving", false)
            .putBoolean(BackgroundResponseSettings.KEY, false).commit())
        assertFalse(BackgroundResponseSettings.enabled(isolated))
    }

    @After fun cleanup() {
        compose.runOnUiThread { if (::chat.isInitialized) chat.close() }
        compose.waitForIdle()
        synchronized(preferenceNames) { preferenceNames.toList() }.forEach {
            compose.activity.deleteSharedPreferences(prefix + it)
        }
    }

    private fun showChat(completion: ChatCompletionBackend) {
        compose.runOnUiThread {
            chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                completion = completion)
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { Surface(Modifier.fillMaxSize()) {
                    LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null,
                        conversationOverride = chat, submissionEnabled = ready.value,
                        onSubmit = { attempts.incrementAndGet(); chat.send(it) })
                } }
            }
        }
    }

    @Test fun preparingHostDisablesSendAndImeWithoutLosingAnEditableDraft() {
        showChat(ChatCompletionBackend { _, _, _, _, _ -> "Synthetic completed answer" })
        val composer = compose.onNode(hasSetTextAction())
        composer.performTextInput("A draft written while preparing")
        compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
        composer.performImeAction()
        compose.runOnIdle {
            assertEquals(0, attempts.get())
            assertEquals("A draft written while preparing", chat.draft)
            assertTrue(chat.messages.isEmpty())
            ready.value = true
        }
        compose.onNodeWithContentDescription("Send message").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Synthetic completed answer").fetchSemanticsNodes().size == 1 }
        compose.runOnIdle { assertEquals(1, attempts.get()); assertEquals("", chat.draft) }
    }

    @Test fun hostReadinessDoesNotPreventStoppingAnAlreadyRunningResponse() {
        val finish = CompletableDeferred<String>()
        showChat(ChatCompletionBackend { _, _, _, _, _ -> finish.await() })
        compose.runOnIdle { ready.value = true }
        compose.onNode(hasSetTextAction()).performTextInput("Synthetic pending request")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.waitUntil(5_000) { chat.busy }
        compose.runOnIdle { ready.value = false }
        compose.onNodeWithContentDescription("Stop response").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { !chat.busy }
        compose.runOnIdle { assertEquals(1, attempts.get()) }
    }
}
