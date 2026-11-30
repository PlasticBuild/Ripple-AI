package com.plasticbuild.ripple

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class ChatRequestRecoveryTest {
    @Test fun persistedRequestRestoresWithoutInvokingBackendOrChangingOriginalText() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val id = UUID.randomUUID().toString()
        val pending = LumoMessage("user", "Look up today's forecast", request = ChatRequestState(events =
            listOf(ToolEvent("Google", ToolPhase.STARTED))))
        val now = System.currentTimeMillis()
        val partial = LumoMessage("assistant", "Synthetic unfinished reply")
        val chat = StoredLumoChat(id, "", now, now, listOf(pending, partial), provider = "local")
        var calls = 0
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, _ -> calls++; "Unexpected automatic send" })
        try {
            ChatHistoryStore.save(app, chat)
            val restored = requireNotNull(ChatHistoryStore.load(app, id))
            assertEquals(listOf(pending, partial), restored.messages)
            conversation.restore(restored.messages, restored.draft)
            conversation.start()
            assertEquals(0, calls)
            assertFalse(conversation.busy)
            assertEquals(partial.text, conversation.messages.last().text)
            assertTrue(conversation.retryNotice!!.contains("Nothing was sent again"))
            assertEquals(pending.text, conversation.messages.first().text)
            assertEquals(RequestPhase.INTERRUPTED, conversation.messages.first().request!!.phase)
            assertEquals(ToolPhase.CANCELLED, conversation.messages.first().request!!.events.last().phase)
        } finally { conversation.close(); ChatHistoryStore.delete(app, id) }
    }
    @Test fun toolsReportOutcomeAndRethrowOriginalFailure() = runBlocking {
        val events = mutableListOf<ToolEvent>()
        val original = IOException("Synthetic unavailable source")
        val failure = runCatching { ToolLifecycle.run("Google", { events += it }) { throw original } }.exceptionOrNull()
        assertSame(original, failure)
        assertEquals(listOf(ToolPhase.STARTED, ToolPhase.FAILED), events.map { it.phase })
    }
    @Test fun restoredFailureKeepsItsOutcomeEvenWhenAnUnfinishedAssistantRowFollows() {
        val app = RuntimeEnvironment.getApplication()
        val failed = LumoMessage("user", "Explain photosynthesis", request = ChatRequestState(
            phase = RequestPhase.FAILED, events = listOf(ToolEvent("Lumo", ToolPhase.FAILED))))
        var calls = 0
        val conversation = LumoConversation(app, null, null, homeChat = true,
            completion = ChatCompletionBackend { _, _, _, _, _ -> calls++; "Unexpected automatic send" })
        try {
            conversation.restore(listOf(failed, LumoMessage("assistant", "Synthetic partial reply")), "Unsent draft")
            conversation.start()
            assertEquals(0, calls)
            assertEquals(RequestPhase.FAILED, conversation.messages.first().request!!.phase)
            assertEquals(ToolPhase.FAILED, conversation.messages.first().request!!.events.last().phase)
            assertEquals("Unsent draft", conversation.draft)
            assertEquals("Synthetic partial reply", conversation.messages.last().text)
            assertTrue(conversation.retryNotice!!.contains("Nothing was sent again"))
        } finally { conversation.close() }
    }
    @Test fun cancelledToolRecordsCancellationWithoutInventingResult() = runBlocking {
        val events = mutableListOf<ToolEvent>()
        val started = CompletableDeferred<Unit>()
        val task = async { ToolLifecycle.run("Maps", { events += it }) { started.complete(Unit); CompletableDeferred<Unit>().await() } }
        started.await(); task.cancelAndJoin()
        assertEquals(listOf(ToolPhase.STARTED, ToolPhase.CANCELLED), events.map { it.phase })
    }
    @Test fun codecIsBoundedAndContainsOnlyMetadata() {
        val state = ChatRequestState(events = listOf(ToolEvent("DuckDuckGo", ToolPhase.SUCCEEDED)))
        val encoded = StringWriter().also { JsonWriter(it).use { writer -> ChatRequestCodec.write(writer, state) } }.toString()
        assertEquals(state, JsonReader(StringReader(encoded)).use(ChatRequestCodec::read))
        assertFalse(encoded.contains("text")); assertFalse(encoded.contains("location"))
        assertFalse(state.copy(events = List(25) { ToolEvent("Maps", ToolPhase.STARTED) }).valid())
    }
}
