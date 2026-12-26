package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Color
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
import java.io.IOException
import java.time.Duration

/** Real capture reset/start/save paths. Completion is replaced before start: no HTTP, JNI or website. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class CaptureFreshSelectionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val saved = mutableListOf<StoredLumoChat>()
    private val providers = listOf(ChatProvider.LOCAL, ChatProvider.LUMO, ChatProvider.BRAVE, ChatProvider.DUCK)
    private fun chat(url: String) = requireNotNull(LumoSupport.conversation(url))
    private fun <T> onMain(block: suspend () -> T): T = runBlocking {
        val owner = SupervisorJob()
        val result = CoroutineScope(owner + Dispatchers.Main.immediate).async { block() }
        try {
            withTimeout(15_000) {
                while (!result.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            }
            result.await()
        } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun settled(owner: LumoConversation) {
        withTimeout(10_000) { while (owner.busy) delay(10) }
    }
    private fun completion(owner: LumoConversation, backend: ChatCompletionBackend) {
        LumoConversation::class.java.getDeclaredField("completion").apply { isAccessible = true }.set(owner, backend)
    }
    private fun selected(provider: ChatProvider, text: String = "Synthetic original selected words", ghost: Boolean = false) =
        requireNotNull(LumoSupport.prepareCaptureNative(app, provider, text = text, ghost = ghost))
    private fun completed(url: String, draft: String = "Keep this unsent draft") = chat(url).also {
        it.restore(listOf(LumoMessage("user", "An earlier followup"), LumoMessage("assistant", "An earlier answer")), draft)
        assertTrue(it.setDraftSelection(draft, 3, 9))
    }
    @Before fun setup() {
        LumoSupport.endSession()
        app.getSharedPreferences("circle_custom", 0).edit().clear().putBoolean("assistant_help_enabled", false).commit()
        ForegroundReplyFixture.pin(app)
        EngineSupport.NAMES.forEach { EngineSupport.setEnabled(app, it, true) }
        LumoSupport.saveChat = { _, record -> saved += record }
    }
    @After fun cleanup() {
        LumoSupport.saveChat = { _, record -> saved += record }
        LumoSupport.endSession()
        onMain {
            try { LumoSupport.awaitRetiredSearchArchives() } catch (_: IOException) { }
            LumoSupport.retryPendingArchives(); LumoSupport.awaitRetiredSearchArchives()
        }
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
    }

    @Test fun allFourNativeCaptureProvidersReprocessOnlyExactOriginalTextOnceAndKeepDraftCursor() = onMain {
        val original = "  Synthetic selected phrase & 中文\nsecond line  "
        val context = "SECONDARY CONTEXT: synthetic selected reference"
        for (provider in providers) {
            val before = selected(provider, original); val source = completed(before)
            val after = LumoSupport.startFreshCaptureSearch(app, before, provider, text = original, quietContext = context)
            val next = chat(after); var calls = 0; var history = emptyList<LumoMessage>(); var prompt = ""
            assertNull(LumoSupport.conversation(before)); assertFalse(source.canExportFiles())
            assertTrue(next.messages.isEmpty()); assertEquals(0, next.submitted)
            assertEquals("Keep this unsent draft", next.draft); assertEquals(ChatComposerSelection(3, 9), next.draftSelection)
            assertEquals(provider, next.provider); assertFalse(next.ghost)
            completion(next, ChatCompletionBackend { _, sent, system, visual, _ ->
                calls++; history = sent; prompt = system; assertFalse(visual); "Synthetic fresh selection answer"
            })
            next.start(); settled(next); next.start(); settled(next)
            assertNull(next.error); assertEquals(1, calls); assertEquals(1, next.submitted)
            val seed = next.messages.single { it.role == "user" }
            assertEquals(original, seed.displayText); assertEquals(SelectedTextSearch.task(original), seed.text)
            assertTrue(seed.selectedTextReference); assertEquals(seed.id, next.screenSeedMessageId)
            assertEquals(1, history.size); assertTrue(history.single().text.contains(original)); assertTrue(history.single().attachments.isEmpty())
            assertTrue(prompt.contains(SelectedTextSearch.FOCUS)); assertEquals(provider.isLocal, prompt.contains(context))
            assertFalse(prompt.contains("An earlier answer")); assertFalse(history.single().text.contains("Keep this unsent draft"))
            assertEquals("Keep this unsent draft", next.draft); assertEquals(ChatComposerSelection(3, 9), next.draftSelection)
            assertTrue(saved.any { it.provider == provider.key && it.messages.any { m -> m.text == "An earlier answer" } })
            LumoSupport.closeSearchConversation(after)
        }
    }

    @Test fun allFourNativeCaptureProvidersEncodeTheOriginalCropAgainWithoutReplayingOldAttachments() = onMain {
        val crop = Bitmap.createBitmap(24, 12, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE); setPixel(0, 0, Color.RED) }
        val expected = LumoAttachments.fromBitmap(crop)
        try {
            for (provider in providers) {
                val before = requireNotNull(LumoSupport.prepareCaptureNative(app, provider, bitmap = crop))
                val source = chat(before)
                source.restore(listOf(LumoMessage("user", "Old followup", attachments = listOf(LumoAttachment("Old file", text = "Do not replay"))),
                    LumoMessage("assistant", "Old answer")), "Unsent crop draft")
                val after = LumoSupport.startFreshCaptureSearch(app, before, provider, bitmap = crop)
                val next = chat(after); var calls = 0; var sentImages = emptyList<LumoImage>()
                assertTrue(next.messages.isEmpty()); assertTrue(next.stagedAttachments.isEmpty()); assertEquals(0, next.submitted)
                completion(next, ChatCompletionBackend { _, sent, _, visual, _ ->
                    calls++; assertTrue(visual); assertEquals(1, sent.size)
                    assertEquals(LumoConversation.INITIAL_IMAGE_PROMPT, sent.single().text)
                    assertEquals(1, sent.single().attachments.size); assertNull(sent.single().attachments.single().text)
                    sentImages = sent.single().attachments.single().images; "Synthetic fresh image answer"
                })
                next.start(); settled(next); next.start()
                assertNull(next.error); assertEquals(1, calls); assertEquals(1, next.submitted)
                assertEquals(expected.images.single().jpeg, sentImages.single().jpeg)
                assertEquals("Unsent crop draft", next.draft); assertFalse(crop.isRecycled); assertEquals(Color.RED, crop.getPixel(0, 0))
                assertEquals(next.messages.first().id, next.screenSeedMessageId)
                LumoSupport.closeSearchConversation(after)
            }
        } finally { expected.discard(); crop.recycle() }
    }

    @Test fun localOnlyOnlineCaptureResetKeepsUnsentDraftAndStagesOriginalCropWithoutSending() = onMain {
        ChatRoutingSettings.setLocalOnly(app, true)
        val crop = Bitmap.createBitmap(16, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        try {
            for (provider in providers.filterNot { it.isLocal }) {
                val before = requireNotNull(LumoSupport.prepareCaptureNative(app, provider, bitmap = crop))
                completed(before, "Keep manual send unsent")
                val next = chat(LumoSupport.startFreshCaptureSearch(app, before, provider, bitmap = crop))
                var calls = 0
                completion(next, ChatCompletionBackend { _, _, _, _, _ -> calls++; error("Must not send automatically under Local only") })
                next.start(); settled(next); next.start()
                assertEquals(0, calls); assertEquals(0, next.submitted); assertTrue(next.messages.isEmpty())
                assertEquals("Keep manual send unsent", next.draft); assertEquals(ChatComposerSelection(3, 9), next.draftSelection)
                assertEquals(1, next.stagedAttachments.size); assertEquals(1, next.stagedAttachments.single().images.size)
                assertFalse(crop.isRecycled)
                LumoSupport.endSession()
            }
        } finally { ChatRoutingSettings.setLocalOnly(app, false); crop.recycle() }
    }

    @Test fun localOnlyTextWithRetainedQuestionSendsOriginalReferenceOnlyOnExplicitSend() = onMain {
        ChatRoutingSettings.setLocalOnly(app, true)
        val original = "  Copied reference with 中文 & punctuation.  "
        val question = "Explain the selected reference simply."
        try {
            for (provider in providers.filterNot { it.isLocal }) {
                val before = selected(provider, original); completed(before, question)
                val next = chat(LumoSupport.startFreshCaptureSearch(app, before, provider, text = original))
                var calls = 0; var sent = emptyList<LumoMessage>()
                completion(next, ChatCompletionBackend { _, history, _, _, _ -> calls++; sent = history; "Synthetic manual answer" })
                next.start(); settled(next); next.start()
                assertEquals(0, calls); assertTrue(next.messages.isEmpty()); assertEquals(question, next.draft)
                assertTrue(next.send(next.draft, explicitOnline = true)); settled(next)
                assertNull(next.error); assertEquals(1, calls); assertEquals(1, next.submitted)
                assertEquals(2, sent.size); assertTrue(sent[0].selectedTextReference)
                assertEquals(SelectedTextSearch.task(original), sent[0].text)
                assertEquals(question, sent[1].text); assertFalse(sent[1].selectedTextReference)
                val accepted = next.messages.filter { it.role == "user" }
                assertEquals(listOf(original, question), accepted.map { it.displayText })
                assertEquals(accepted.first().id, next.screenSeedMessageId)
                assertTrue(next.send("A later ordinary question", explicitOnline = true)); settled(next)
                assertEquals(2, calls); assertEquals(1, next.messages.count { it.selectedTextReference })
                LumoSupport.endSession()
            }
        } finally { ChatRoutingSettings.setLocalOnly(app, false) }
    }

    @Test fun emptyManualTextDraftPrefillsOriginalAndSendsItOnceWithoutAnExtraReference() = onMain {
        ChatRoutingSettings.setLocalOnly(app, true)
        val original = "Original selected words remain available"
        try {
            for (provider in providers.filterNot { it.isLocal }) {
                val before = selected(provider, original)
                chat(before).restore(listOf(LumoMessage("user", "Prior"), LumoMessage("assistant", "Old answer")), "")
                val next = chat(LumoSupport.startFreshCaptureSearch(app, before, provider, text = original))
                var calls = 0; var sent = emptyList<LumoMessage>()
                completion(next, ChatCompletionBackend { _, history, _, _, _ -> calls++; sent = history; "Synthetic answer" })
                next.start(); settled(next); next.start()
                assertEquals(original, next.draft); assertTrue(next.messages.isEmpty()); assertEquals(0, calls)
                assertTrue(next.send(next.draft, explicitOnline = true)); settled(next)
                assertNull(next.error); assertEquals(1, calls); assertEquals(1, sent.size)
                assertEquals(SelectedTextSearch.task(original), sent.single().text)
                assertTrue(next.messages.first().selectedTextReference); assertEquals(original, next.messages.first().displayText)
                LumoSupport.endSession()
            }
        } finally { ChatRoutingSettings.setLocalOnly(app, false) }
    }

    @Test fun ghostLumoCaptureNewChatStagesOriginalAndKeepsTextReferenceWithoutAutomaticOnlineSend() = onMain {
        val crop = Bitmap.createBitmap(16, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        try {
            val imageBefore = requireNotNull(LumoSupport.prepareCaptureNative(app, ChatProvider.LUMO, bitmap = crop, ghost = true))
            completed(imageBefore, "Keep private crop draft")
            val imageNext = chat(LumoSupport.startFreshCaptureSearch(app, imageBefore, ChatProvider.LUMO, bitmap = crop))
            var calls = 0
            completion(imageNext, ChatCompletionBackend { _, _, _, _, _ -> calls++; error("No automatic private upload") })
            imageNext.start(); settled(imageNext)
            assertEquals(0, calls); assertEquals(0, imageNext.submitted); assertTrue(imageNext.messages.isEmpty())
            assertTrue(imageNext.ghost); assertEquals("Keep private crop draft", imageNext.draft)
            assertEquals(1, imageNext.stagedAttachments.single().images.size)
            LumoSupport.endSession()
            val textBefore = selected(ChatProvider.LUMO, "Original private selected text", ghost = true)
            completed(textBefore, "Keep private text draft")
            val textNext = chat(LumoSupport.startFreshCaptureSearch(app, textBefore, ChatProvider.LUMO, text = "Original private selected text"))
            completion(textNext, ChatCompletionBackend { _, _, _, _, _ -> calls++; error("No automatic private reference send") })
            textNext.start(); settled(textNext)
            assertEquals(0, calls); assertEquals(0, textNext.submitted); assertTrue(textNext.messages.isEmpty())
            assertTrue(textNext.ghost); assertEquals("Keep private text draft", textNext.draft)
        } finally { crop.recycle() }
    }

    @Test fun duckManualReferenceUsesActualVisibleProjectionAndExactGrantAfterRequestStateChanges() = onMain {
        ChatRoutingSettings.setLocalOnly(app, true)
        try {
            val original = "Exact original selected text"
            val question = "Explain these words in one sentence."
            val before = selected(ChatProvider.DUCK, original); completed(before, question)
            val next = chat(LumoSupport.startFreshCaptureSearch(app, before, ChatProvider.DUCK, text = original))
            val broker = next.duckWebsite; broker.attach(Any(), true)
            var calls = 0
            completion(next, ChatCompletionBackend { _, history, _, _, update ->
                calls++
                val visible = DuckAiWebsiteInput.visible(history)
                assertEquals(listOf(original, question), visible.map { it.text })
                DuckAiWebsiteRequests.request(history, update, {}).text
            })
            next.start(); assertTrue(next.messages.isEmpty()); assertEquals(0, calls)
            assertTrue(next.send(next.draft, explicitOnline = true))
            withTimeout(10_000) { while (broker.pending == null) delay(10) }
            val request = requireNotNull(broker.pending)
            assertFalse("Current explicit Send already reviewed exactly this live reference/question pair", request.reviewHistory)
            assertNotNull(next.messages.last().request)
            assertNotNull(request.wire); assertTrue(request.wire!!.contains(original)); assertTrue(request.wire!!.contains(question))
            assertFalse(request.wire!!.contains("<selected_text>")); assertFalse(request.wire!!.contains("An earlier answer"))
            request.document = 123; request.baselineResponse = "previous-assistant"
            request.modelVerified = true; request.filled = true; broker.beginSend(request)
            val probe = DuckAiWebsiteActions.Probe(123, "", "6 Luna", true, false, true, true, false, 0, 0, 1, 0, -1)
            repeat(2) { broker.observed(request, 123, DuckAiWebsiteContract.Observation("READY", requireNotNull(request.wire),
                "new-assistant", "Synthetic owned Duck reply", request.model.title, true, 0), probe) }
            settled(next)
            assertNull(next.error); assertEquals(1, calls); assertEquals(1, next.submitted)
            assertEquals("Synthetic owned Duck reply", next.messages.last().text)
            assertEquals(listOf(original, question), next.messages.filter { it.role == "user" }.map { it.displayText })
        } finally { ChatRoutingSettings.setLocalOnly(app, false) }
    }

    @Test fun retainedSelectionDoesNotResetCurrentGhostOrInheritPermanentDefaultForAnotherCapture() = onMain {
        for (ghost in listOf(true, false)) {
            val before = selected(ChatProvider.LOCAL, ghost = ghost); completed(before)
            GhostPreferences.setKeepOn(app, !ghost)
            val after = LumoSupport.startFreshCaptureSearch(app, before, ChatProvider.LOCAL, text = "Exact original reference")
            assertEquals(ghost, chat(after).ghost); assertEquals("Keep this unsent draft", chat(after).draft)
            assertTrue(chat(after).messages.isEmpty()); assertEquals(0, chat(after).submitted)
            LumoSupport.closeSearchConversation(after)
        }
    }

    @Test fun queuedAcceptedMessagesAndPendingFilesCannotBeDiscardedByCaptureNewChat() = onMain {
        val before = selected(ChatProvider.LOCAL); val previous = completed(before)
        val queued = QueuedChatMessage(text = "Keep accepted queued text")
        previous.queuedMessages += queued
        assertTrue(runCatching { LumoSupport.startFreshCaptureSearch(app, before, previous.provider, text = "Original") }.exceptionOrNull() is IOException)
        assertSame(previous, chat(before)); assertSame(queued, previous.queuedMessages.single()); assertTrue(saved.isEmpty())
        previous.queuedMessages.clear()
        val attachment = LumoAttachment("Pending file", text = "Keep local")
        assertTrue(previous.stageAttachment { attachment })
        assertTrue(runCatching { LumoSupport.startFreshCaptureSearch(app, before, previous.provider, text = "Original") }.exceptionOrNull() is IOException)
        assertSame(previous, chat(before)); assertSame(attachment, previous.stagedAttachments.single())
        assertEquals("Keep this unsent draft", previous.draft)
    }

    @Test fun failedSaveChangedDraftAndStaleSelectionDuringSaveLeaveTheOriginalOwner() = onMain {
        val before = selected(ChatProvider.LOCAL); val previous = completed(before)
        LumoSupport.saveChat = { _, _ -> throw IOException("Synthetic storage refusal") }
        assertTrue(runCatching { LumoSupport.startFreshCaptureSearch(app, before, previous.provider, text = "Original") }.exceptionOrNull() is IOException)
        assertSame(previous, chat(before)); assertTrue(previous.canExportFiles())
        LumoSupport.saveChat = { _, record -> saved += record; previous.draft = "Changed during saving" }
        assertTrue(runCatching { LumoSupport.startFreshCaptureSearch(app, before, previous.provider, text = "Original") }.exceptionOrNull() is IOException)
        assertSame(previous, chat(before)); assertEquals("Changed during saving", previous.draft)
        var selectionCurrent = true
        LumoSupport.saveChat = { _, record -> saved += record; selectionCurrent = false }
        assertTrue(runCatching { LumoSupport.startFreshCaptureSearch(app, before, previous.provider, text = "Original", stillCurrent = { selectionCurrent }) }.exceptionOrNull() is IOException)
        assertSame(previous, chat(before)); assertEquals(0, previous.submitted)
    }

    @Test fun exactRetainedDraftUpdatesSelectedTextCacheWithoutRestoringRetiredSeed() = onMain {
        val session = SelectedTextSearchSession("Original selected reference")
        try {
            val before = requireNotNull(session.prepare(app, "Local AI")); completed(before)
            val after = LumoSupport.startFreshCaptureSearch(app, before, ChatProvider.LOCAL, text = session.text)
            assertFalse(session.replacePreparedChat("Local AI", before, after))
            assertFalse(session.replacePreparedChat("Local AI", before, after, retainedDraft = "Other draft"))
            assertTrue(session.replacePreparedChat("Local AI", before, after, retainedDraft = "Keep this unsent draft"))
            assertEquals(after, session.prepare(app, "Local AI")); assertNull(LumoSupport.conversation(before))
            session.close(); assertNull(LumoSupport.conversation(after))
        } finally { session.close() }
    }

    @Test fun absentAmbiguousOrRecycledInputAndWrongProviderNeverRetireSource() = onMain {
        val before = selected(ChatProvider.LOCAL); val previous = completed(before)
        assertTrue(runCatching { LumoSupport.startFreshCaptureSearch(app, before, previous.provider) }.isFailure)
        val crop = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        assertTrue(runCatching { LumoSupport.startFreshCaptureSearch(app, before, previous.provider, text = "Both", bitmap = crop) }.isFailure)
        crop.recycle()
        assertTrue(runCatching { LumoSupport.startFreshCaptureSearch(app, before, previous.provider, bitmap = crop) }.isFailure)
        assertTrue(runCatching { LumoSupport.startFreshCaptureSearch(app, before, ChatProvider.DUCK, text = "Original") }.exceptionOrNull() is IOException)
        assertSame(previous, chat(before)); assertTrue(previous.canExportFiles()); assertTrue(saved.isEmpty())
    }
}
