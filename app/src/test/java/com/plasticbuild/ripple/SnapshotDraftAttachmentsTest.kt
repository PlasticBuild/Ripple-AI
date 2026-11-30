package com.plasticbuild.ripple

import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SnapshotDraftAttachmentsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    /** Production returns from decoding IO to Android Main. Robolectric pauses that
     * looper, so a plain runBlocking on its main test thread cannot resume the return. */
    private fun runMainTest(block: suspend () -> Unit) = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val result = work.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(15_000) {
                while (!result.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(5) }
            }
            result.await()
        } finally { work.cancel() }
    }
    private fun conversation() = LumoConversation(app, null, null, homeChat = true,
        provider = ChatProvider.LOCAL, completion = ChatCompletionBackend { _, _, _, _, _ -> error("Draft attachment must not send") })
    private fun photo(id: String) = LumoAttachment(id, images = listOf(LumoImage("cGhvdG8=")))

    @Test fun selectedPhotosFillRemovableDraftWithoutSendingOrChangingTypedText() = runMainTest {
        val chat = conversation()
        try {
            chat.draft = "My unsent question"
            assertTrue(SnapshotDraftAttachments.stage(chat, listOf("one", "two"), prepare = ::photo))
            assertEquals(listOf("one", "two"), chat.stagedAttachments.map { it.name })
            assertEquals("My unsent question", chat.draft)
            assertTrue(chat.messages.isEmpty()); assertEquals(0, chat.submitted)
            chat.removeStagedAttachment(chat.stagedAttachments.first())
            assertEquals(listOf("two"), chat.stagedAttachments.map { it.name })
        } finally { chat.close() }
    }

    @Test fun sixPendingLimitIsCheckedBeforePreparingAnyNewPhoto() = runMainTest {
        val chat = conversation(); var prepares = 0
        try {
            assertTrue(SnapshotDraftAttachments.stage(chat, listOf("existing"), prepare = ::photo))
            val failure = runCatching { SnapshotDraftAttachments.stage(chat, (1..6).map(Int::toString)) {
                prepares++; photo(it)
            } }.exceptionOrNull()
            assertTrue(failure is IOException); assertEquals(0, prepares)
            assertEquals(listOf("existing"), chat.stagedAttachments.map { it.name })
        } finally { chat.close() }
    }

    @Test fun failedPhotoDecodePublishesNoPartialBatchAndPreservesEarlierDraft() = runMainTest {
        val chat = conversation()
        try {
            SnapshotDraftAttachments.stage(chat, listOf("existing"), prepare = ::photo)
            val failure = runCatching { SnapshotDraftAttachments.stage(chat, listOf("one", "broken")) {
                if (it == "broken") throw IOException("Synthetic decode failure") else photo(it)
            } }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(listOf("existing"), chat.stagedAttachments.map { it.name })
            assertTrue(chat.messages.isEmpty()); assertEquals(0, chat.submitted)
        } finally { chat.close() }
    }

    @Test fun changedRecipientCannotReceivePreparedBatch() = runMainTest {
        val chat = conversation()
        try {
            val failure = runCatching { SnapshotDraftAttachments.stage(chat, listOf("one", "two"), accept = { false }, prepare = ::photo) }.exceptionOrNull()
            assertTrue(failure is IOException); assertTrue(chat.stagedAttachments.isEmpty())
            assertTrue(chat.messages.isEmpty())
        } finally { chat.close() }
    }

    @Test fun byteLimitRejectsWholeBatchWithoutRemovingExistingDraftPhotos() = runMainTest {
        val chat = conversation()
        try {
            SnapshotDraftAttachments.stage(chat, listOf("existing"), prepare = ::photo)
            val failure = runCatching { SnapshotDraftAttachments.stage(chat, listOf("one", "oversized")) {
                if (it == "oversized") LumoAttachment(it, text = "x".repeat(12 * 1024 * 1024 + 1)) else photo(it)
            } }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(listOf("existing"), chat.stagedAttachments.map { it.name })
            assertTrue(chat.messages.isEmpty())
        } finally { chat.close() }
    }

    @Test fun duplicateSelectedIdsPrepareOnePhotoEach() = runMainTest {
        val chat = conversation(); var prepares = 0
        try {
            assertTrue(SnapshotDraftAttachments.stage(chat, listOf("one", "one", "two")) { prepares++; photo(it) })
            assertEquals(2, prepares); assertEquals(2, chat.stagedAttachments.size)
        } finally { chat.close() }
    }
}
