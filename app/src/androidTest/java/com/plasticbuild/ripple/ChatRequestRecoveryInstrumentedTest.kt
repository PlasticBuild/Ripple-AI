package com.plasticbuild.ripple

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic backend isolates persistence/retry; this is not model or network acceptance. */
@RunWith(AndroidJUnit4::class)
class ChatRequestRecoveryInstrumentedTest {
    // A retry is a fresh foreground action. Exercise the same visibility gate as the
    // real chat instead of asking Android to start a response with no visible host.
    @get:org.junit.Rule
    val host = androidx.test.ext.junit.rules.ActivityScenarioRule(androidx.activity.ComponentActivity::class.java)
    @Test fun loadingInterruptedHistoryWaitsForExplicitRetryAndDoesNotDuplicateUserMessage() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val user = LumoMessage("user", "Explain photosynthesis", request = ChatRequestState(events =
            listOf(ToolEvent("Lumo", ToolPhase.STARTED))))
        val partial = LumoMessage("assistant", "Synthetic unfinished response")
        val record = StoredLumoChat(id, "", now, now, listOf(user, partial))
        val calls = AtomicInteger()
        var conversation: LumoConversation? = null
        try {
            ChatHistoryStore.save(app, record)
            val loaded = requireNotNull(ChatHistoryStore.load(app, id))
            instrumentation.runOnMainSync {
                conversation = LumoConversation(app, null, null, homeChat = true,
                    completion = ChatCompletionBackend { _, history, _, _, _ ->
                        calls.incrementAndGet()
                        assertEquals(listOf(user.text), history.map { it.text })
                        "Synthetic lifecycle answer"
                    }).apply { restore(loaded.messages, loaded.draft); start() }
                assertFalse(conversation!!.busy)
                assertEquals(partial.text, conversation!!.messages.last().text)
                assertTrue(conversation!!.retryNotice!!.contains("Nothing was sent again"))
            }
            assertEquals(0, calls.get())
            instrumentation.runOnMainSync { conversation!!.retry() }
            val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
            var busy = true
            while (busy && android.os.SystemClock.elapsedRealtime() < deadline) {
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync { busy = conversation!!.busy }
                if (busy) android.os.SystemClock.sleep(20)
            }
            assertFalse("The explicit Retry completed", busy)
            assertEquals("Explicit Retry should dispatch once. " + conversation!!.retryNotice, 1, calls.get())
            instrumentation.runOnMainSync {
                assertNull(conversation!!.retryNotice)
                assertEquals(1, conversation!!.messages.count { it.role == "user" })
                assertEquals(RequestPhase.COMPLETED, conversation!!.messages.first().request!!.phase)
                assertEquals("Synthetic lifecycle answer", conversation!!.messages.last().text)
            }
        } finally {
            instrumentation.runOnMainSync { conversation?.close() }
            ChatHistoryStore.delete(app, id)
        }
    }
}
