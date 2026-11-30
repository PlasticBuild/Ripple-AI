package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class ReplySourcePersistenceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ChatHistoryStore.deleteAll(app)
    }
    @After fun clean() = runBlocking { ChatHistoryStore.deleteAll(app) }
    private fun chat(messages: List<LumoMessage>, provider: String = "local"): StoredLumoChat {
        val now = System.currentTimeMillis()
        return StoredLumoChat(UUID.randomUUID().toString(), "Synthetic attribution test", now - 1, now, messages, provider = provider)
    }
    private fun manifest(chat: StoredLumoChat) = File(app.noBackupFilesDir, "lumo-chats/${chat.id}/chat.json")

    @Test fun providerTransferAndReloadPreserveEachOriginalReplyModel() = runBlocking {
        val local = ReplySource("local", "Local AI", "qwen-4b-q4.gguf", "Qwen3.5-4B")
        val original = chat(listOf(LumoMessage("user", "Synthetic question"),
            LumoMessage("assistant", "Local answer", replySource = local)))
        ChatHistoryStore.save(app, original)
        val transferred = original.copy(provider = "ask_brave", updatedAt = original.updatedAt + 1,
            messages = original.messages + LumoMessage("assistant", "Lumo answer", replySource = ReplySource.lumo(LumoModel.MAX)) +
                LumoMessage("assistant", "Brave answer", replySource = ReplySource.BRAVE))
        ChatHistoryStore.save(app, transferred)
        val restored = requireNotNull(ChatHistoryStore.load(app, original.id))
        assertEquals("ask_brave", restored.provider)
        assertEquals(transferred.messages, restored.messages)
        assertEquals(listOf("Local AI · Qwen3.5-4B", "Lumo Max", "Brave AI"),
            restored.messages.filter { it.role == "assistant" }.map { it.replySource?.label })
    }
    @Test fun oldRecordsRemainUnknownRatherThanUsingTheCurrentProvider() = runBlocking {
        val legacy = chat(listOf(LumoMessage("assistant", "Old answer without dispatch evidence")), "ask_brave")
        ChatHistoryStore.save(app, legacy)
        assertFalse(manifest(legacy).readText().contains("replySource"))
        val restored = requireNotNull(ChatHistoryStore.load(app, legacy.id)).messages.single()
        assertNull(restored.replySource)
        assertEquals("Assistant", restored.replySource?.label ?: ReplySource.UNKNOWN_LABEL)
    }
    @Test fun invalidOptionalAttributionDoesNotDestroyAnOtherwiseReadableChat() = runBlocking {
        val original = chat(listOf(LumoMessage("assistant", "Keep this answer", replySource = ReplySource.BRAVE)))
        ChatHistoryStore.save(app, original)
        val file = manifest(original)
        file.writeText(file.readText().replace("\"providerId\":\"ask_brave\"", "\"providerId\":\"../invalid\""))
        val restored = requireNotNull(ChatHistoryStore.load(app, original.id)).messages.single()
        assertEquals("Keep this answer", restored.text)
        assertNull(restored.replySource)
    }
    @Test fun invalidNewAttributionCannotReplaceValidHistoryAndMergeKeepsValidSources() = runBlocking {
        val first = chat(listOf(LumoMessage("assistant", "First", replySource = ReplySource.lumo(LumoModel.LITE))), "lumo")
        val second = chat(listOf(LumoMessage("assistant", "Second", replySource = ReplySource.BRAVE)), "ask_brave")
        ChatHistoryStore.save(app, first)
        val invalid = first.copy(updatedAt = first.updatedAt + 1,
            messages = listOf(first.messages.single().copy(replySource = ReplySource("lumo", "Bad\nName"))))
        try { ChatHistoryStore.save(app, invalid); fail("Invalid new attribution must be rejected") }
        catch (_: IOException) { }
        assertEquals(first.messages, requireNotNull(ChatHistoryStore.load(app, first.id)).messages)
        val merged = ChatHistoryMerge.prepare(listOf(first, second), WorkspaceId.DEFAULT)
        ChatHistoryStore.save(app, merged)
        val restored = requireNotNull(ChatHistoryStore.load(app, merged.id))
        assertEquals(setOf(ReplySource.lumo(LumoModel.LITE), ReplySource.BRAVE), restored.messages.map { it.replySource }.toSet())
    }
}
