package com.plasticbuild.ripple

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ChatProvidersTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun localFailureNeverFallsBackToAnOnlineRequest() = runBlocking {
        var onlineCalls = 0
        val router = ChatProviderRouter(
            ChatCompletionBackend { _, _, _, _, _ -> onlineCalls++; "Unexpected cloud response" },
            ChatCompletionBackend { _, _, _, _, _ -> throw IOException("Model is not installed") },
        )
        val error = runCatching { router.complete(ChatProvider.LOCAL, app, listOf(LumoMessage("user", "Private question")), "Local", false) {} }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(0, onlineCalls)
    }

    @Test fun cancellationDoesNotChangeProviders() = runBlocking {
        var onlineCalls = 0
        val router = ChatProviderRouter(
            ChatCompletionBackend { _, _, _, _, _ -> onlineCalls++; "Unexpected" },
            ChatCompletionBackend { _, _, _, _, _ -> throw CancellationException("Stopped") },
        )
        val error = runCatching { router.complete(ChatProvider.LOCAL, app, emptyList(), "Local", false) {} }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(0, onlineCalls)
    }

    @Test fun explicitOnlineSelectionUsesOnlyTheOnlineBackend() = runBlocking {
        var localCalls = 0
        val updates = mutableListOf<String>()
        val router = ChatProviderRouter(
            ChatCompletionBackend { _, _, _, _, update -> update("An answer"); "An answer" },
            ChatCompletionBackend { _, _, _, _, _ -> localCalls++; "Unexpected" },
        )
        assertEquals("An answer", router.complete(ChatProvider.LUMO, app, emptyList(), "Online", false) { updates += it })
        assertEquals(listOf("An answer"), updates)
        assertEquals(0, localCalls)
    }

    @Test fun localInputKeepsOriginalPhotoBytesUnicodeDocumentsAndRoles() = runBlocking {
        val bytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
        val photo = LumoAttachment("Photo", listOf(LumoImage(Base64.encodeToString(bytes, Base64.NO_WRAP))))
        val document = LumoAttachment("Notes", text = "Türkçe: sakalı test etmek")
        val history = listOf(
            LumoMessage("user", "Read this", listOf(photo, document)),
            LumoMessage("assistant", "An earlier reply"),
            LumoMessage("user", "Continue in English"),
        )
        val messages = LocalChatInput.messages(history, "A neutral assistant")
        assertEquals(listOf("user", "assistant", "user"), messages.map { it.role })
        assertArrayEquals(bytes, messages.first().images.single())
        assertTrue(messages.first().text.contains("Türkçe: sakalı test etmek"))
        assertEquals("An earlier reply", messages[1].text)
    }

    @Test fun localInputRejectsExcessHistoryInsteadOfDroppingIt() = runBlocking {
        val history = List(49) { LumoMessage(if (it % 2 == 0) "user" else "assistant", "Message $it") }
        assertTrue(runCatching { LocalChatInput.messages(history, "Assistant") }.exceptionOrNull() is IOException)
    }

    @Test fun latestNativeReminderNeverChangesStoredMessagesOrEarlierTurns() = runBlocking {
        val history = listOf(LumoMessage("user", "First question"), LumoMessage("assistant", "First reply"), LumoMessage("user", "Use Maps"))
        val native = LocalChatInput.messages(history, "Assistant", "Ripple request context: use approved tools.")
        assertEquals("First question", native.first().text)
        assertEquals("First reply", native[1].text)
        assertEquals("Ripple request context: use approved tools.\n\nUse Maps", native.last().text)
        assertEquals("Use Maps", history.last().text)
        assertEquals("Use Maps", history.last().displayText)
        assertEquals("Use Maps", LocalChatInput.messages(history, "Assistant").last().text)
    }

    @Test fun localInputRejectsTooManyPhotosBeforeDecodingAny() = runBlocking {
        val attachments = listOf(LumoAttachment("Photos", List(5) { LumoImage("invalid photo bytes") }))
        val error = runCatching { LocalChatInput.messages(listOf(LumoMessage("user", "Look", attachments)), "Assistant") }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(error!!.message!!.contains("four photos"))
    }

    @Test fun localInputCountsDocumentAndSystemTextAgainstItsLimit() = runBlocking {
        val message = LumoMessage("user", "Read", listOf(LumoAttachment("Long document", text = "x".repeat(64 * 1024))))
        val error = runCatching { LocalChatInput.messages(listOf(message), "A system instruction") }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(error!!.message!!.contains("too long"))
    }

    @Test fun olderChatsDefaultToLumo() {
        assertEquals(ChatProvider.LUMO, ChatProvider.fromKey(null))
        assertEquals(ChatProvider.LUMO, ChatProvider.fromKey(""))
        assertEquals(ChatProvider.LOCAL, ChatProvider.fromKey("local"))
    }
}
