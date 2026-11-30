package com.plasticbuild.ripple

import android.os.Looper
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.UUID

/**
 * Learning controls only gate durable user memory. The active transcript of the
 * same conversation must still reach the model on every turn. The fake backend
 * only records outbound histories and returns fixed synthetic replies; it does
 * not judge model accuracy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class SameChatContextPrivacyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10)
            }
            operation.await()
        } } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun awaitIdle(chat: LumoConversation) { withTimeout(10_000) { while (chat.busy) delay(10) } }

    private val turns = listOf(
        "For this chat, my project is Cedar and my meeting is Tuesday at 3 PM.",
        "The project color is teal. Keep the earlier details for this conversation.",
        "What is the project name, color, and meeting time?")
    private val replies = listOf("Synthetic reply one.", "Synthetic reply two.", "Synthetic reply three.")

    private class Call(val history: List<LumoMessage>, val systemPrompt: String)
    /** Copies each outbound history before replying, so later list changes cannot alter the capture. */
    private inner class Recorder {
        val calls = mutableListOf<Call>()
        val backend = ChatCompletionBackend { _, history, prompt, _, _ ->
            calls += Call(history.map { it.copy() }, prompt)
            replies[calls.lastIndex]
        }
    }

    private fun memoryFileText(): String? = WorkspaceStore.memoryFile(app).takeIf { it.exists() }?.readText()

    @Before fun reset(): Unit = onMain {
        app.getSharedPreferences("circle_custom", 0).edit().clear().putBoolean("chat_history_saving", false)
            .putBoolean("assistant_help_enabled", false).commit()
        ForegroundReplyFixture.pin(app)
        WorkspaceStore.refresh(app)
        ChatHistoryStore.deleteAll(app)
        WorkspaceStore.memoryFile(app).delete()
        // Start with every learning control ON; each test turns off exactly one of them.
        UserMemoryStore.setEnabled(app, true); UserMemoryStore.setAutoLearn(app, true)
        UserMemoryStore.setLearning(app, ChatProvider.LOCAL, true)
        UserMemoryStore.refresh(app)
        LocalAiPreferences.setSelectedProvider(app, "local")
    }
    @After fun cleanup(): Unit = onMain {
        ChatHistoryStore.deleteAll(app); WorkspaceStore.memoryFile(app).delete()
        UserMemoryStore.setLearning(app, ChatProvider.LOCAL, true)
    }

    @Test fun providerLearnOffStillForwardsEarlierTurnsInTheSameChat(): Unit = onMain {
        UserMemoryStore.setLearning(app, ChatProvider.LOCAL, false)
        assertFalse(UserMemoryStore.learnsFrom(app, ChatProvider.LOCAL))
        val recorder = Recorder()
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL, completion = recorder.backend)
        try {
            assertFalse(chat.noLearning); assertFalse(chat.ghost)
            converseAndVerify(chat, recorder, StoredLumoChat(UUID.randomUUID().toString(), "Provider off", 0, 0, emptyList(), provider = ChatProvider.LOCAL.key))
            assertFalse(UserMemoryStore.learnsFrom(app, ChatProvider.LOCAL))
        } finally { chat.close() }
    }

    @Test fun perChatNoLearningStillForwardsEarlierTurnsInTheSameChat(): Unit = onMain {
        val id = UUID.randomUUID().toString()
        LumoSupport.setChatNoLearning(app, id, true)
        val recorder = Recorder()
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL, historyId = id,
            initiallyNoLearning = true, completion = recorder.backend)
        try {
            assertTrue(UserMemoryStore.learnsFrom(app, ChatProvider.LOCAL))
            assertTrue(chat.noLearning); assertFalse(chat.ghost); assertTrue(ChatLearningPolicy.excluded(app, id))
            converseAndVerify(chat, recorder, StoredLumoChat(id, "Per-chat off", 0, 0, emptyList(), provider = ChatProvider.LOCAL.key, noLearning = true))
            assertTrue(chat.noLearning); assertTrue(ChatLearningPolicy.excluded(app, id))
        } finally { chat.close() }
    }

    @Test fun ghostChatStillForwardsEarlierTurnsInTheSameChat(): Unit = onMain {
        val recorder = Recorder()
        val chat = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL, ghost = true, completion = recorder.backend)
        try {
            assertTrue(UserMemoryStore.learnsFrom(app, ChatProvider.LOCAL))
            assertTrue(chat.ghost); assertTrue(chat.noLearning)
            converseAndVerify(chat, recorder, StoredLumoChat(UUID.randomUUID().toString(), "Ghost", 0, 0, emptyList(), provider = ChatProvider.LOCAL.key, ghost = true))
            assertTrue(chat.ghost); assertTrue(chat.noLearning)
        } finally { chat.close() }
    }

    /** Sends the three turns sequentially in [chat] and checks forwarding, serialization and memory. */
    private suspend fun converseAndVerify(chat: LumoConversation, recorder: Recorder, learningRecord: StoredLumoChat) {
        val workspace = chat.workspaceId
        val memoryBefore = memoryFileText()
        val documentBefore = UserMemoryStore.document.value
        val explicitBefore = UserMemoryStore.state.value.explicitRequests

        turns.forEachIndexed { index, text ->
            assertTrue("Turn ${index + 1} was not accepted", chat.send(text)); awaitIdle(chat)
            assertNull("Turn ${index + 1} failed: ${chat.error}", chat.error)
            assertEquals("Turn ${index + 1} did not reach the injected backend", index + 1, recorder.calls.size)
        }

        // Outbound history sizes and role order for the three requests.
        assertEquals(listOf(1, 3, 5), recorder.calls.map { it.history.size })
        val roles = listOf("user", "assistant", "user", "assistant", "user")
        recorder.calls.forEach { call -> assertEquals(roles.take(call.history.size), call.history.map { it.role }) }
        // Exact earlier text, including the synthetic assistant replies, on every request.
        val transcript = listOf(turns[0], replies[0], turns[1], replies[1], turns[2])
        recorder.calls.forEach { call -> assertEquals(transcript.take(call.history.size), call.history.map { it.text }) }
        val final = recorder.calls.last().history
        assertTrue(final[0].text.contains("Cedar")); assertTrue(final[0].text.contains("Tuesday at 3 PM"))
        assertTrue(final[2].text.contains("teal"))

        // Same conversation identity: earlier message ids are carried forward unchanged.
        assertEquals(recorder.calls[0].history.map { it.id }, recorder.calls[1].history.take(1).map { it.id })
        assertEquals(recorder.calls[1].history.map { it.id }, recorder.calls[2].history.take(3).map { it.id })
        assertEquals(final.map { it.id }, chat.messages.take(5).map { it.id })
        assertEquals(transcript + replies[2], chat.messages.map { it.text })
        assertEquals(workspace, chat.workspaceId)

        // Real serializers keep the facts and role order.
        val local = LocalChatInput.messages(final, recorder.calls.last().systemPrompt)
        assertEquals(roles, local.map { it.role })
        assertEquals(transcript, local.map { it.text })
        assertTrue(local[0].text.contains("Cedar")); assertTrue(local[0].text.contains("Tuesday at 3 PM")); assertTrue(local[2].text.contains("teal"))
        val wire = LumoProtocol.payload(final, systemPrompt = recorder.calls.last().systemPrompt,
            visualSearchPrompt = false, allowWebSearch = false).getJSONArray("messages")
        assertEquals(6, wire.length()); assertEquals("system", wire.getJSONObject(0).getString("role"))
        assertEquals(roles, (1 until wire.length()).map { wire.getJSONObject(it).getString("role") })
        assertEquals(transcript, (1 until wire.length()).map { wire.getJSONObject(it).getString("content") })
        val context = LumoProtocol.context(final)
        assertEquals(final.map { it.id }, context.map { it.id })

        // No persistent user-memory additions, and the real learning gate refuses this transcript.
        assertEquals(0, UserMemoryStore.learn(app, learningRecord.copy(messages = chat.messages.toList(), workspaceId = workspace)) { _, _ ->
            error("Learning must not run for this chat")
        })
        UserMemoryStore.refresh(app)
        assertEquals(documentBefore, UserMemoryStore.document.value); assertEquals("", UserMemoryStore.document.value)
        assertEquals(explicitBefore, UserMemoryStore.state.value.explicitRequests)
        assertEquals(memoryBefore, memoryFileText())
    }
}
