package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.time.Duration
import java.util.UUID

/** Actual Send/retry/status/history paths, synthetic detector and local review; no network/native weights. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ObjectDetectionConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        ChatRoutingSettings.setLocalOnly(app, true)
    }
    private fun result(bitmap: Bitmap) = ObjectDetectionResult(bitmap.width, bitmap.height,
        listOf(ObjectDetectionBox("person", .91f, .1f, .1f, .4f, .9f)), 12L, 6L)
    private fun chat(provider: ChatProvider = ChatProvider.LOCAL, detector: suspend (Context, Bitmap) -> ObjectDetectionResult) =
        LumoConversation(app, null, null, homeChat = true, provider = provider,
            completion = ChatCompletionBackend { _, history, prompt, _, _ ->
                assertTrue(prompt.contains("uncertain evidence"))
                assertTrue(prompt.contains("local_object_observations"))
                assertEquals(1, history.last().attachments.flatMap { it.images }.size)
                "Checked the photo against the detector's suggestions."
            },
            placeLookup = { _, _ -> error("Object detection must not contact a place service") }, objectDetector = detector)
    private fun runMainTest(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val completed = work.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(15_000) {
                while (!completed.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            }
            completed.await()
        } finally { work.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun until(condition: () -> Boolean) { withTimeout(5_000) { while (!condition()) delay(1) } }
    private suspend fun photo(): LumoAttachment {
        val input = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        return try { LumoAttachments.fromBitmap(input, "Synthetic photo") } finally { input.recycle() }
    }

    @Test fun eitherProviderRunsDetectorAndLocalReviewUnderLocalOnly() = runMainTest {
        for (provider in listOf(ChatProvider.LOCAL, ChatProvider.LUMO)) {
            var calls = 0; val owner = chat(provider) { _, bitmap -> calls++; result(bitmap) }
            val attachment = photo()
            try {
                assertTrue(owner.stageAttachment { attachment })
                assertTrue(owner.send("Please detect objects in this photo")); until { !owner.busy }
                assertNull(owner.error); assertEquals(1, calls); assertEquals(1, owner.submitted)
                val user = owner.messages.first(); val reply = owner.messages.last()
                assertSame(attachment, user.attachments.single()); assertTrue(owner.stagedAttachments.isEmpty())
                assertEquals(RequestPhase.COMPLETED, user.request!!.phase)
                assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), user.request!!.events.map { it.phase })
                assertEquals(listOf(ObjectDetectionRequest.TOOL, "Local AI"), reply.tools)
                assertEquals("Checked the photo against the detector's suggestions.", reply.text)
                val card = ObjectDetectionRequest.card(reply.attachments.single())!!
                assertEquals(6L, card.result.inferenceMs)
                assertSame(attachment.images.single(), ObjectDetectionRequest.sourceImage(card, owner.messages))
                assertTrue(reply.attachments.all { it.images.isEmpty() }); assertNull(owner.onlineConsentPending)
                assertTrue(ChatRoutingSettings.localOnly(app)); assertFalse(attachment.images.single().preview!!.isRecycled)
            } finally { owner.close(); attachment.discard() }
        }
    }
    @Test fun detectorOffReturnsHonestAppReplyWithoutAnyToolOrProviderAttempt() = runMainTest {
        ObjectDetectionSettings.setEnabled(app, false)
        var calls = 0; val owner = chat { _, bitmap -> calls++; result(bitmap) }; val attachment = photo()
        try {
            owner.stageAttachment { attachment }; assertTrue(owner.send("count objects in this photo")); until { !owner.busy }
            assertEquals(0, calls); assertNull(owner.error)
            assertTrue(owner.messages.last().text.contains("Object detection is off"))
            assertTrue(owner.messages.last().tools.isEmpty()); assertTrue(owner.messages.last().attachments.isEmpty())
            assertTrue(owner.messages.first().request!!.events.isEmpty())
            assertNull(owner.onlineConsentPending)
        } finally { owner.close(); attachment.discard() }
    }
    @Test fun historicalPhotoIsNeverSilentlyUsedForNewCurrentTurnRequest() = runMainTest {
        var calls = 0; val owner = chat { _, bitmap -> calls++; result(bitmap) }; val attachment = photo()
        try {
            val old = LumoMessage("user", "An older photo", listOf(attachment))
            owner.restore(listOf(old, LumoMessage("assistant", "Earlier reply")), "")
            assertTrue(owner.send("detect objects")); until { !owner.busy }
            assertEquals(0, calls); assertTrue(owner.messages.last().text.contains("Only the image attached to that request"))
            assertTrue(owner.messages.last().tools.isEmpty()); assertTrue(owner.messages.last().attachments.isEmpty())
            assertSame(attachment, owner.messages.first().attachments.single())
        } finally { owner.close(); attachment.discard() }
    }
    @Test fun stoppedGenerationCannotPublishLateBoxesOrChangeNewTurnStatus() = runMainTest {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        var calls = 0
        val owner = chat { _, bitmap ->
            calls++; val answer = result(bitmap); entered.complete(Unit)
            try { withContext(NonCancellable) { release.await() }; answer } finally { finished.complete(Unit) }
        }
        val attachment = photo()
        try {
            owner.stageAttachment { attachment }; owner.send("detect objects in this photo"); until { entered.isCompleted }
            owner.stop()
            assertEquals(RequestPhase.INTERRUPTED, owner.messages.first().request!!.phase)
            assertEquals(ToolPhase.CANCELLED, owner.messages.first().request!!.events.last().phase)
            assertTrue(owner.send("count objects")); until { !owner.busy }
            val accepted = owner.messages.toList()
            release.complete(Unit); until { finished.isCompleted }; delay(30)
            assertEquals(accepted, owner.messages.toList()); assertEquals(1, calls)
            assertFalse(owner.objectDetectionActive); assertNull(owner.error)
            assertTrue(owner.messages.none { it.attachments.any { attachment -> ObjectDetectionRequest.card(attachment) != null } })
        } finally { release.complete(Unit); owner.close(); attachment.discard() }
    }
    @Test fun foregroundPauseKeepsOriginalPhotoAndNeedsExplicitRetry() = runMainTest {
        val entered = CompletableDeferred<Unit>(); var calls = 0
        val owner = chat { _, bitmap ->
            if (++calls == 1) { entered.complete(Unit); awaitCancellation() }
            result(bitmap)
        }
        val attachment = photo()
        try {
            owner.stageAttachment { attachment }; owner.send("identify objects in this photo"); until { entered.isCompleted }
            val user = owner.messages.first(); owner.draft = "Separate unsent follow-up"; owner.pauseObjectDetection()
            delay(30); assertEquals(1, calls); assertFalse(owner.busy)
            assertTrue(owner.retryNotice!!.contains("Tap Retry")); assertEquals(RequestPhase.INTERRUPTED, owner.messages.first().request!!.phase)
            owner.retry(); until { !owner.busy }
            assertEquals(2, calls); assertEquals(1, owner.submitted); assertNull(owner.retryNotice)
            assertEquals(user.id, owner.messages.first().id); assertEquals(user.text, owner.messages.first().text)
            assertSame(attachment, owner.messages.first().attachments.single())
            assertEquals("Separate unsent follow-up", owner.draft)
            assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
        } finally { owner.close(); attachment.discard() }
    }
    @Test fun restoredInterruptedDetectorNeverResendsUntilExplicitRetry() = runMainTest {
        var calls = 0; val owner = chat { _, bitmap -> calls++; result(bitmap) }; val attachment = photo()
        try {
            val user = LumoMessage("user", "detect objects in this photo", listOf(attachment), request = ChatRequestState(
                events = listOf(ToolEvent(ObjectDetectionRequest.TOOL, ToolPhase.STARTED))))
            owner.restore(listOf(user), "Saved draft"); owner.start(); delay(30)
            assertEquals(0, calls); assertFalse(owner.busy); assertTrue(owner.retryNotice!!.contains("Nothing was sent again"))
            assertEquals(RequestPhase.INTERRUPTED, owner.messages.first().request!!.phase)
            owner.retry(); until { !owner.busy }
            assertEquals(1, calls); assertEquals(user.id, owner.messages.first().id)
            assertEquals(user.text, owner.messages.first().text); assertSame(attachment, owner.messages.first().attachments.single())
            assertEquals("Saved draft", owner.draft); assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
        } finally { owner.close(); attachment.discard() }
    }
    @Test fun disablingWhileDetectorRunsDiscardsResultAndRecordsFailureWithoutSuccess() = runMainTest {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = chat { _, bitmap -> entered.complete(Unit); release.await(); result(bitmap) }; val attachment = photo()
        try {
            owner.stageAttachment { attachment }; owner.send("detect objects"); until { entered.isCompleted }
            ObjectDetectionSettings.setEnabled(app, false); release.complete(Unit); until { !owner.busy }
            assertTrue(owner.error!!.contains("turned off")); assertEquals(listOf("user"), owner.messages.map { it.role })
            assertEquals(RequestPhase.FAILED, owner.messages.first().request!!.phase)
            assertEquals(listOf(ToolPhase.STARTED, ToolPhase.FAILED), owner.messages.first().request!!.events.map { it.phase })
        } finally { release.complete(Unit); owner.close(); attachment.discard() }
    }
    @Test fun persistedResultKeepsSourceReferenceAndNeverRunsDetectorOnRestore() = runMainTest {
        var calls = 0; val owner = chat { _, bitmap -> calls++; result(bitmap) }; val attachment = photo()
        val id = UUID.randomUUID().toString(); var restored: LumoConversation? = null
        try {
            owner.stageAttachment { attachment }; owner.send("detect objects"); until { !owner.busy }
            val now = System.currentTimeMillis()
            ChatHistoryStore.save(app, StoredLumoChat(id, "", now, now, owner.historyMessages(), provider = "local"))
            val saved = ChatHistoryStore.load(app, id)!!
            val card = ObjectDetectionRequest.card(saved.messages.last().attachments.single())!!
            val source = ObjectDetectionRequest.sourceImage(card, saved.messages)!!
            assertEquals(attachment.images.single().jpeg, source.jpeg); assertTrue(saved.messages.last().attachments.single().images.isEmpty())
            restored = chat { _, bitmap -> calls++; result(bitmap) }
            restored.restore(saved.messages, "Unsent draft"); restored.start(); delay(30)
            assertEquals(1, calls); assertFalse(restored.busy); assertEquals(saved.messages, restored.messages.toList())
            assertEquals("Unsent draft", restored.draft)
        } finally { restored?.close(); owner.close(); attachment.discard(); ChatHistoryStore.delete(app, id) }
    }
    @Test fun newPdfReceiptCannotAppendStaleFailedProviderStreamingAfterIt() = runMainTest {
        ChatRoutingSettings.setLocalOnly(app, false)
        val emitted = CompletableDeferred<Unit>(); val fail = CompletableDeferred<Unit>()
        val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LUMO,
            completion = ChatCompletionBackend { _, _, _, _, update ->
                update("Synthetic unfinished answer"); emitted.complete(Unit); fail.await(); throw IOException("Synthetic transport failure")
            })
        try {
            owner.send("Ordinary synthetic question"); until { emitted.isCompleted && owner.streaming.isNotBlank() }
            fail.complete(Unit); until { !owner.busy }
            assertTrue(owner.historyMessages().last().text.contains("unfinished"))
            assertTrue(owner.recordPdfWorkspaceRequest("edit PDF text", PdfWorkspace.EDIT_TEXT, PdfWorkspaceResult(PdfWorkspaceStatus.READY)))
            assertEquals("", owner.streaming); assertEquals(owner.messages.toList(), owner.historyMessages())
            assertEquals(PdfWorkspace.EDIT_TEXT, PdfWorkspaceTool.card(owner.messages.last())!!.first)
            owner.stop(); assertEquals(owner.messages.toList(), owner.historyMessages())
            assertTrue(owner.messages.none { it.text == "Synthetic unfinished answer" })
        } finally { fail.complete(Unit); owner.close() }
    }
}
