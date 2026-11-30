package com.plasticbuild.ripple

import android.os.Looper
import androidx.activity.ComponentActivity
import android.graphics.Bitmap
import android.graphics.Color
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.UUID
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class LocalMessageEditTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            operation.await()
        } } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun awaitIdle(chat: LumoConversation) { withTimeout(10_000) { while (chat.busy) delay(10) } }
    private fun prefs(history: Boolean = false) {
        app.getSharedPreferences("circle_custom", 0).edit().clear().putBoolean("chat_history_saving", history)
            .putBoolean("assistant_help_enabled", false).commit()
        ForegroundReplyFixture.pin(app)
    }
    private fun completed(text: String) = LumoMessage("user", text, request = ChatRequestState(phase = RequestPhase.COMPLETED))
    private fun conversation(provider: ChatProvider = ChatProvider.LOCAL, backend: ChatCompletionBackend) =
        LumoConversation(app, null, null, homeChat = true, provider = provider, completion = backend)
    private fun pdf(vararg rotations: Int): LumoAttachment {
        PDFBoxResourceLoader.init(app)
        val bytes = PDDocument().use { doc ->
            rotations.forEach { rotation -> doc.addPage(PDPage().apply { this.rotation = rotation }) }
            ByteArrayOutputStream().also(doc::save).toByteArray()
        }
        return LumoAttachment("Edit source.pdf", pdf = LumoPdf.fromBytes(bytes))
    }

    @Test fun olderEditBuildsOnlyPrefixAndRevisedTurnWithoutTouchingOriginalList() {
        val original = listOf(completed("Earlier context"), LumoMessage("assistant", "Earlier answer"), completed("Old question"),
            LumoMessage("assistant", "Old answer"), completed("Later user"), LumoMessage("assistant", "Later answer"))
        val selected = LocalMessageEdit.select(original, original[2].id, "unsent")!!
        val next = LocalMessageEdit.prefix(selected) + LocalMessageEdit.revised(selected, "Revised question")
        assertTrue(selected.older); assertEquals(3, next.size); assertEquals(original.take(2), next.take(2))
        assertEquals("Revised question", next.last().text); assertTrue(next.last().responseRegeneration)
        assertFalse(next.any { it.text.contains("Later") }); assertEquals("Old question", original[2].text)
    }
    @Test fun selectionRejectsGeneratedTaskRowsAndAcceptsAttachmentOnlyOwnTurn() {
        val generated = completed("Generated subtask").copy(taskPlanTaskId = UUID.randomUUID().toString())
        assertNull(LocalMessageEdit.select(listOf(generated), generated.id, ""))
        val attachment = LumoAttachment("notes.txt", text = "Original document")
        val own = LumoMessage("user", LumoConversation.ATTACHMENT_PROMPT, listOf(attachment), displayText = null)
        val selected = LocalMessageEdit.select(listOf(own), own.id, "")!!
        val revised = LocalMessageEdit.revised(selected, "Explain this document differently")
        assertEquals(listOf(attachment), revised.attachments); assertEquals("Explain this document differently", revised.displayText)
        assertNull(LocalMessageEdit.select(listOf(LumoMessage("assistant", "Answer")), "missing", ""))
    }
    @Test fun referenceEditKeepsCopiedWordsAsReferenceRatherThanClockInstructions() {
        val selected = LumoMessage("user", SelectedTextSearch.task("Copied words"), displayText = "Copied words", selectedTextReference = true)
        val edit = LocalMessageEdit.select(listOf(selected), selected.id, "")!!
        val next = LocalMessageEdit.revised(edit, "set an alarm for 7am")
        assertTrue(next.selectedTextReference); assertTrue(next.text.contains("reference"))
        assertEquals("set an alarm for 7am", next.displayText)
        assertFalse(LocalMessageEdit.requiresNewAction(next.displayText!!, true))
    }
    @Test fun clockAndMixedClockEditRequireSeparateNewRequest() {
        assertTrue(LocalMessageEdit.requiresNewAction("can you please set a 10 minute timer?", false))
        assertTrue(LocalMessageEdit.requiresNewAction("set an alarm for 7am; explain leap years", false))
        assertFalse(LocalMessageEdit.requiresNewAction("Explain how an alarm clock works", false))
        assertFalse(LocalMessageEdit.requiresNewAction("What is the current date?", false))
    }
    @Test fun staleSelectionRejectsChangedTextStatusAndMessageOrder() {
        val first = completed("Original")
        val original = listOf(first, LumoMessage("assistant", "Answer"))
        val selected = LocalMessageEdit.select(original, first.id, "")!!
        assertTrue(LocalMessageEdit.matches(selected, original))
        assertFalse(LocalMessageEdit.matches(selected, listOf(first.copy(text = "Changed"), original.last())))
        assertFalse(LocalMessageEdit.matches(selected, original.reversed()))
        assertFalse(LocalMessageEdit.matches(selected, original + completed("New user")))
    }
    @Test fun cancelledLastTurnEditRegeneratesActualRevisedTextAndPrecedingContext() = onMain {
        prefs(); val inputs = mutableListOf<List<LumoMessage>>()
        val chat = conversation(backend = ChatCompletionBackend { _, history, prompt, _, _ ->
            inputs += history; assertTrue(prompt.contains(LocalMessageEdit.REGENERATION_INSTRUCTION)); "Revised answer"
        })
        val prior = completed("Context to retain")
        val target = completed("Cancelled old prompt").copy(request = ChatRequestState(phase = RequestPhase.INTERRUPTED))
        try {
            chat.restore(listOf(prior, LumoMessage("assistant", "Prior answer"), target, LumoMessage("assistant", "Old partial")), "draft before")
            assertEquals(0, chat.sentMessageRevision)
            assertTrue(chat.beginMessageEdit(target.id)); assertEquals("Cancelled old prompt", chat.draft)
            assertTrue(chat.resendEditedMessage("Revised actual prompt")); awaitIdle(chat)
            assertEquals(1, chat.sentMessageRevision)
            assertEquals(1, inputs.size); assertEquals(listOf("Context to retain", "Prior answer", "Revised actual prompt"), inputs.single().map { it.text })
            assertEquals("Revised answer", chat.messages.last().text); assertNull(chat.editingMessageId)
            assertFalse(chat.messages.any { it.text == "Old partial" }); assertFalse(chat.canRestorePreviousEditVersion)
        } finally { chat.close() }
    }
    @Test fun editStopsLateOldBackendAndCannotAppendItsObsoleteAnswer() = onMain {
        prefs(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var calls = 0
        val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, update ->
            calls++
            if (calls == 1) { entered.complete(Unit); withContext(NonCancellable) { release.await() }; update("Obsolete stream"); "Obsolete answer" }
            else "Current revised answer"
        })
        try {
            assertTrue(chat.send("Old request")); withTimeout(10_000) { entered.await() }
            val id = chat.messages.single().id
            assertTrue(chat.beginMessageEdit(id)); assertFalse(chat.busy)
            assertTrue(chat.resendEditedMessage("New request")); awaitIdle(chat)
            release.complete(Unit); delay(30)
            assertEquals("Current revised answer", chat.messages.last().text)
            assertFalse(chat.messages.any { it.text.startsWith("Obsolete") }); assertEquals("", chat.streaming)
        } finally { release.complete(Unit); chat.close() }
    }
    @Test fun olderHistoryOffEditAndRestorePreserveLaterUserMessagesWithoutSendingAgain() = onMain {
        prefs(); var calls = 0
        val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ -> calls++; "New answer" })
        val first = completed("First request"); val last = completed("Later request")
        val original = listOf(first, LumoMessage("assistant", "First answer"), last, LumoMessage("assistant", "Later answer"))
        try {
            chat.restore(original, "Unsent draft"); assertTrue(chat.beginMessageEdit(first.id))
            assertTrue(chat.resendEditedMessage("Edited first request")); awaitIdle(chat)
            assertTrue(chat.canRestorePreviousEditVersion); assertEquals(2, chat.messages.size)
            assertTrue(chat.restorePreviousEditVersion()); assertEquals(original, chat.messages.toList())
            assertEquals("Unsent draft", chat.draft); assertEquals(1, calls)
        } finally { chat.close() }
    }
    @Test fun cancelEditRestoresDraftAndNeverCallsProvider() = onMain {
        prefs(); var calls = 0
        val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ -> calls++; "Never" })
        val own = completed("Own text")
        try {
            chat.restore(listOf(own), "Composer draft"); assertTrue(chat.beginMessageEdit(own.id)); chat.draft = "Uncommitted changes"
            chat.cancelMessageEdit(); assertEquals("Composer draft", chat.draft); assertEquals(own.text, chat.messages.single().text)
            assertEquals(0, calls); assertNull(chat.editingMessageId)
        } finally { chat.close() }
    }
    @Test fun stagedNewAttachmentBlocksEditWithoutMergingOrDiscardingIt() = onMain {
        prefs(); val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ -> "Never" })
        val own = completed("Own text"); val staged = LumoAttachment("new.txt", text = "Unsent new file")
        try {
            chat.restore(listOf(own), "Unsent"); chat.stagedAttachments += staged
            assertFalse(chat.beginMessageEdit(own.id)); assertEquals(listOf(staged), chat.stagedAttachments.toList())
            assertEquals("Unsent", chat.draft); assertEquals(own, chat.messages.single())
        } finally { chat.close() }
    }
    @Test fun unrelatedEarlierClockReceiptDoesNotBlockPlainLatestEdit() = onMain {
        prefs(); val inputs = mutableListOf<List<LumoMessage>>()
        val chat = conversation(backend = ChatCompletionBackend { _, history, _, _, _ -> inputs += history; "Plain revised answer" })
        val clock = completed("Start a 10 minute timer").copy(request = ChatRequestState(phase = RequestPhase.COMPLETED,
            events = listOf(ToolEvent(HomeClockActions.TOOL, ToolPhase.SUCCEEDED))))
        val target = completed("Explain boats")
        try {
            chat.restore(listOf(clock, LumoMessage("assistant", "Sent to Clock", tools = listOf(HomeClockActions.TOOL)), target), "")
            assertTrue(chat.beginMessageEdit(target.id)); assertTrue(chat.resendEditedMessage("Explain smaller boats")); awaitIdle(chat)
            assertEquals(clock, chat.messages.first()); assertEquals(1, inputs.size)
            assertEquals("Explain smaller boats", inputs.single().last().text)
        } finally { chat.close() }
    }
    @Test fun editedClockRequestStaysDraftAndDoesNotCreateReceiptOrInference() = onMain {
        prefs(); var calls = 0
        val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ -> calls++; "Never" })
        val own = completed("Explain clocks")
        try {
            chat.restore(listOf(own, LumoMessage("assistant", "A clock tells time")), "")
            assertTrue(chat.beginMessageEdit(own.id)); chat.draft = "set a timer for ten minutes"
            assertFalse(chat.resendEditedMessage(chat.draft)); assertEquals(0, calls); assertEquals(2, chat.messages.size)
            assertEquals(own.id, chat.editingMessageId); assertTrue(chat.editNotice!!.contains("separate new request"))
        } finally { chat.close() }
    }
    @Test fun missingRegisteredArchiveOwnerFailsClosedBeforeOlderContextTruncation() = onMain {
        prefs(history = true); var calls = 0
        val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ -> calls++; "Never" })
        val first = completed("Original first"); val original = listOf(first, completed("Later original"))
        try {
            chat.restore(original, ""); assertTrue(chat.beginMessageEdit(first.id)); assertTrue(chat.resendEditedMessage("Changed")); awaitIdle(chat)
            assertEquals(original, chat.messages.toList()); assertEquals(first.id, chat.editingMessageId)
            assertEquals(0, calls); assertTrue(chat.editNotice!!.contains("no longer available"))
        } finally { chat.close() }
    }
    @Test fun regenerationMarkerRoundTripsThroughRealHistoryAndChangesRevision() = onMain {
        prefs(history = true); val id = UUID.randomUUID().toString(); val own = completed("Original")
        val selected = LocalMessageEdit.select(listOf(own), own.id, "")!!
        val revised = LocalMessageEdit.revised(selected, "Revised")
        val now = System.currentTimeMillis(); val record = StoredLumoChat(id, "Edited", now, now, listOf(revised), provider = "local")
        try {
            ChatHistoryStore.save(app, record)
            val read = ChatHistoryStore.loadForMaintenance(app, id)!!
            assertTrue(read.messages.single().responseRegeneration); assertEquals("Revised", read.messages.single().text)
            val revision = ChatContentRevision(now)
            val before = revision.version(listOf(own), "", "local", ChatOrigin.APP, now)
            val after = revision.version(listOf(own.copy(responseRegeneration = true)), "", "local", ChatOrigin.APP, now)
            assertTrue(after > before)
        } finally { ChatHistoryStore.delete(app, id) }
    }
    @Test fun archivedVersionKeepsOriginalTextAttachmentsAndClockReceiptOnActualDisk() = onMain {
        prefs(history = true); val id = UUID.randomUUID().toString(); val now = System.currentTimeMillis()
        val file = LumoAttachment("source.txt", text = "Original file data")
        val own = completed("Original request").copy(attachments = listOf(file))
        val receipt = LumoMessage("assistant", "Sent to Clock", tools = listOf(HomeClockActions.TOOL))
        val archived = LocalMessageEdit.archive(listOf(own, receipt, completed("Later user")), id)
        try {
            ChatHistoryStore.save(app, StoredLumoChat(id, "Before edit", now, now, archived, provider = "local"))
            val read = ChatHistoryStore.loadForMaintenance(app, id)!!
            assertEquals(archived, read.messages); assertEquals("Later user", read.messages.last().text)
            assertEquals(listOf(file), read.messages.first().attachments); assertEquals(receipt, read.messages[1])
        } finally { ChatHistoryStore.delete(app, id) }
    }
    @Test fun everyStatelessOnlineApiReceivesRebuiltPrefixSelectedModelAndNoLaterTurns() {
        val original = listOf(completed("Retained context"), LumoMessage("assistant", "Earlier answer"), completed("Old latest"),
            LumoMessage("assistant", "REMOVED_OBSOLETE_SUFFIX"), completed("REMOVED_LATER_USER"))
        val selection = LocalMessageEdit.select(original, original[2].id, "")!!
        val next = LocalMessageEdit.prefix(selection) + LocalMessageEdit.revised(selection, "REVISED_LATEST")
        for (kind in listOf(ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.CLAUDE, ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE)) {
            val record = ProviderRecord("custom_test", "Chosen", kind, "chosen-model", if (kind == ProviderKind.OPENAI_COMPATIBLE) "https://example.test/v1" else "")
            val request = OnlineProviderProtocol.request(record, next, LocalMessageEdit.REGENERATION_INSTRUCTION)
            val raw = request.bytes.toString(Charsets.UTF_8); val json = JSONObject(raw)
            assertTrue(kind.toString(), raw.contains("Retained context")); assertTrue(raw.contains("REVISED_LATEST"))
            assertFalse(raw.contains("REMOVED_")); assertFalse(json.has("previous_response_id")); assertFalse(json.has("conversation"))
            if (kind == ProviderKind.GEMINI) assertTrue(request.url.contains("chosen-model")) else assertEquals("chosen-model", json.getString("model"))
        }
        val lumo = LumoProtocol.payload(next, systemPrompt = LocalMessageEdit.REGENERATION_INSTRUCTION, visualSearchPrompt = false, model = "selected-lumo")
        assertEquals("selected-lumo", lumo.getString("model")); assertFalse(lumo.toString().contains("REMOVED_"))
        assertEquals(4, lumo.getJSONArray("messages").length())
    }
    @Test fun onlineEditedResendUsesSameProviderAndRebuiltText() = onMain {
        prefs(); val seen = mutableListOf<List<LumoMessage>>()
        val chat = conversation(ChatProvider.LUMO, ChatCompletionBackend { _, history, _, _, _ -> seen += history; "Online revised answer" })
        val own = completed("Old online prompt")
        try {
            chat.restore(listOf(own, LumoMessage("assistant", "Obsolete online answer")), "")
            assertTrue(chat.beginMessageEdit(own.id)); assertTrue(chat.resendEditedMessage("New online prompt")); awaitIdle(chat)
            assertEquals(ChatProvider.LUMO, chat.provider); assertEquals("New online prompt", seen.single().single().text)
            assertEquals("Online revised answer", chat.messages.last().text)
        } finally { chat.close() }
    }
    @Test fun plainNewSendAfterRegenerationDoesNotInheritEditedTurnMode() = onMain {
        prefs(); val prompts = mutableListOf<String>()
        val chat = conversation(backend = ChatCompletionBackend { _, _, prompt, _, _ -> prompts += prompt; "Answer" })
        val own = completed("Old prompt")
        try {
            chat.restore(listOf(own), ""); chat.beginMessageEdit(own.id); chat.resendEditedMessage("Revised prompt"); awaitIdle(chat)
            assertTrue(chat.send("A fresh ordinary question")); awaitIdle(chat)
            assertTrue(prompts.first().contains(LocalMessageEdit.REGENERATION_INSTRUCTION))
            assertFalse(prompts.last().contains(LocalMessageEdit.REGENERATION_INSTRUCTION))
            assertFalse(chat.messages.last { it.role == "user" }.responseRegeneration)
        } finally { chat.close() }
    }
    @Test fun compatibilityOptionDefaultsOffAndCannotAlterOrdinaryOrLocalRequests() {
        prefs(); assertFalse(MessageEditPreferences.enabled(app))
        assertEquals("", MessageEditPreferences.instruction(true, false, false))
        assertEquals(LocalMessageEdit.REGENERATION_INSTRUCTION, MessageEditPreferences.instruction(true, false, true))
        for (local in listOf(true, false)) assertEquals("", MessageEditPreferences.instruction(false, local, true))
        // Imported-local connections use the same resolved local boundary as the built-in provider.
        assertEquals(MessageEditPreferences.instruction(true, true, false), MessageEditPreferences.instruction(true, true, true))
        assertTrue(MessageEditPreferences.instruction(true, true, false).isNotBlank())
    }
    @Test fun everyOnlinePayloadGetsCompatibilityHintOnlyWhenEnabledAndNeverDiscardedSuffix() {
        val original = listOf(completed("Before edit context"), completed("Replace me"), LumoMessage("assistant", "OMITTED_SUFFIX"))
        val selection = LocalMessageEdit.select(original, original[1].id, "")!!
        val history = LocalMessageEdit.prefix(selection) + LocalMessageEdit.revised(selection, "Revised exact prompt")
        for (kind in listOf(ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.CLAUDE, ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE)) {
            for (enabled in listOf(false, true)) {
                val hint = MessageEditPreferences.instruction(true, false, enabled)
                val record = ProviderRecord("custom_case", "Custom online", kind, "selected-model", if (kind == ProviderKind.OPENAI_COMPATIBLE) "https://example.test/v1" else "")
                val request = OnlineProviderProtocol.request(record, history, "System" + hint)
                val raw = request.bytes.toString(Charsets.UTF_8)
                assertEquals(enabled, raw.contains("response regeneration")); assertFalse(raw.contains("OMITTED_SUFFIX"))
                assertTrue(raw.contains("Revised exact prompt"))
            }
        }
        for (enabled in listOf(false, true)) {
            val hint = MessageEditPreferences.instruction(true, false, enabled)
            val lumo = LumoProtocol.payload(history, systemPrompt = "System" + hint, visualSearchPrompt = false, model = "selected-lumo")
            assertEquals(enabled, lumo.toString().contains("response regeneration")); assertFalse(lumo.toString().contains("OMITTED_SUFFIX"))
            assertEquals("selected-lumo", lumo.getString("model"))
        }
    }
    @Test fun onlineRegenerationRetryReadsCurrentCompatibilityChoiceWithoutReintroducingOldAnswer() = onMain {
        prefs(); val prompts = mutableListOf<String>(); var calls = 0
        val chat = conversation(ChatProvider.LUMO, ChatCompletionBackend { _, history, prompt, _, _ ->
            calls++; prompts += prompt; assertEquals("Revised online", history.last().text)
            assertFalse(history.any { it.text == "Obsolete answer" })
            if (calls == 1) throw java.io.IOException("Synthetic transport failure") else "Retried revised answer"
        })
        val own = completed("Old online")
        try {
            chat.restore(listOf(own, LumoMessage("assistant", "Obsolete answer")), "")
            chat.beginMessageEdit(own.id); chat.resendEditedMessage("Revised online"); awaitIdle(chat)
            assertFalse(prompts.single().contains(LocalMessageEdit.REGENERATION_INSTRUCTION))
            app.getSharedPreferences("circle_custom", 0).edit().putBoolean(MessageEditPreferences.KEY, true).commit()
            chat.retry(explicitOnline = true); awaitIdle(chat)
            assertEquals(2, calls); assertTrue(prompts.last().contains(LocalMessageEdit.REGENERATION_INSTRUCTION))
            assertEquals("Retried revised answer", chat.messages.last().text)
        } finally { chat.close() }
    }
    @Test fun stopAfterLatestEditCancelsRealGenerationHandleRatherThanFinishedEditorJob() = onMain {
        prefs(); val entered = CompletableDeferred<Unit>(); val cancelled = CompletableDeferred<Unit>()
        val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ ->
            entered.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        })
        val own = completed("Old prompt")
        try {
            chat.restore(listOf(own), ""); chat.beginMessageEdit(own.id); chat.resendEditedMessage("Revised prompt")
            withTimeout(10_000) { entered.await() }; assertTrue(chat.busy)
            chat.stop(); withTimeout(10_000) { cancelled.await() }
            assertFalse(chat.busy); assertEquals("Revised prompt", chat.messages.single().text)
            assertTrue(chat.messages.single().responseRegeneration)
        } finally { chat.close() }
    }
    @Test fun revisedPdfUsesActualPrefixAttachmentAndNeverOmittedLaterOutputOrModel() = onMain {
        prefs(); val source = pdf(0, 90); val omitted = pdf(180)
        val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ -> error("A PDF regeneration must execute the local document tool") })
        val target = completed("Rotate PDF page 1 clockwise")
        val original = listOf(LumoMessage("user", "Original PDF", listOf(source)), LumoMessage("assistant", "Attached"),
            target, LumoMessage("assistant", "Old PDF output", listOf(omitted)), completed("Later question"), LumoMessage("assistant", "Later answer"))
        try {
            chat.restore(original, ""); assertTrue(chat.beginMessageEdit(target.id))
            assertTrue(chat.resendEditedMessage("Extract PDF page 2")); awaitIdle(chat)
            assertNull(chat.error); assertEquals(4, chat.messages.size)
            assertEquals(listOf(LocalPdfTool.NAME), chat.messages.last().tools)
            PDDocument.load(chat.messages.last().attachments.single().pdf!!.bytes).use { doc ->
                assertEquals(1, doc.numberOfPages); assertEquals(90, doc.getPage(0).rotation)
            }
            PDDocument.load(source.pdf!!.bytes).use { assertEquals(2, it.numberOfPages) }
            assertFalse(chat.messages.any { it.text == "Later question" || it.text == "Old PDF output" })
            assertTrue(chat.canRestorePreviousEditVersion)
        } finally { chat.close() }
    }
    @Test fun restoredEditedPdfRetryRecomputesTheLocalToolFromDurableRevisedSpan() = onMain {
        prefs(); val source = pdf(0, 90)
        val user = completed("Extract PDF page 2").copy(responseRegeneration = true,
            request = ChatRequestState(phase = RequestPhase.FAILED))
        val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ -> error("Restored PDF retry must not fall through to a model") })
        try {
            chat.restore(listOf(LumoMessage("user", "Original PDF", listOf(source)), LumoMessage("assistant", "Attached"), user), "")
            chat.retry(); awaitIdle(chat); assertNull(chat.error)
            assertEquals(listOf(LocalPdfTool.NAME), chat.messages.last().tools)
            PDDocument.load(chat.messages.last().attachments.single().pdf!!.bytes).use { doc ->
                assertEquals(1, doc.numberOfPages); assertEquals(90, doc.getPage(0).rotation)
            }
            assertTrue(chat.messages.last { it.role == "user" }.responseRegeneration)
        } finally { chat.close() }
    }
    @Test fun editedObjectRequestUsesItsRetainedCurrentPhotoAndRealToolBoundary() = onMain {
        prefs(); ObjectDetectionSettings.setEnabled(app, true); var calls = 0
        val input = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val photo = try { LumoAttachments.fromBitmap(input, "Edit photo") } finally { input.recycle() }
        val chat = LumoConversation(app, null, null, homeChat = true,
            completion = ChatCompletionBackend { _, _, _, _, _ -> error("Object regeneration must not ask a model to claim detection") },
            objectDetector = { _, bitmap -> calls++; ObjectDetectionResult(bitmap.width, bitmap.height, emptyList(), 12L, 6L) })
        val user = LumoMessage("user", "Describe this photo", listOf(photo))
        try {
            chat.restore(listOf(user, LumoMessage("assistant", "Old description")), "")
            assertTrue(chat.beginMessageEdit(user.id)); assertTrue(chat.resendEditedMessage("detect objects in this photo")); awaitIdle(chat)
            assertNull(chat.error); assertEquals(1, calls); assertEquals(listOf(ObjectDetectionRequest.TOOL), chat.messages.last().tools)
            val card = ObjectDetectionRequest.card(chat.messages.last().attachments.single())!!
            assertEquals(user.id, card.sourceMessageId); assertEquals(40, card.result.width)
            assertSame(photo.images.single(), ObjectDetectionRequest.sourceImage(card, chat.messages))
        } finally { chat.close(); photo.discard() }
    }
    @Test fun editingSettingChangeOrExternalHandoffRequiresANewSendWhileLocalPdfAndReadQuestionsRemainEligible() {
        assertTrue(LocalMessageEdit.requiresNewAction("Turn on chat history saving", false))
        assertTrue(LocalMessageEdit.requiresNewAction("open Wi-Fi settings", false))
        assertTrue(LocalMessageEdit.requiresNewAction("dial 1234567", false))
        assertTrue(LocalMessageEdit.requiresNewAction("open Maps for Istanbul", false))
        assertFalse(LocalMessageEdit.requiresNewAction("What is chat history saving?", false))
        assertFalse(LocalMessageEdit.requiresNewAction("Extract PDF page 2", false))
        assertFalse(LocalMessageEdit.requiresNewAction("detect objects in this photo", false))
    }
    @Test fun restoredEditedSettingMutationGetsAnHonestNoticeWithoutModelOrPreferenceChange() = onMain {
        prefs(); val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ -> error("A prohibited edit must not be represented as a model-completed action") })
        val user = completed("Turn on chat history saving").copy(responseRegeneration = true,
            request = ChatRequestState(phase = RequestPhase.FAILED))
        try {
            chat.restore(listOf(user), ""); chat.retry(); awaitIdle(chat)
            assertEquals(LocalMessageEdit.NEW_ACTION_NOTICE, chat.messages.last().text)
            assertFalse(app.getSharedPreferences("circle_custom", 0).getBoolean("chat_history_saving", true))
            assertTrue(chat.messages.last().tools.isEmpty()); assertNull(chat.error)
        } finally { chat.close() }
    }
    @Test fun onlineEditedPhotoStillWaitsForExistingMediaConsentAndDenialNeverCallsProvider() = onMain {
        prefs(); OnlineMediaSettings.setAskEveryTime(app, true)
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean(MessageEditPreferences.KEY, true).commit()
        val input = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val photo = try { LumoAttachments.fromBitmap(input, "Private edit photo") } finally { input.recycle() }
        var calls = 0; val chat = conversation(ChatProvider.LUMO, ChatCompletionBackend { _, _, _, _, _ -> calls++; "Never without consent" })
        val own = LumoMessage("user", "Old photo prompt", listOf(photo))
        try {
            chat.restore(listOf(own, LumoMessage("assistant", "Old photo answer")), "")
            assertTrue(chat.beginMessageEdit(own.id)); assertTrue(chat.resendEditedMessage("Explain this photo differently"))
            withTimeout(10_000) { while (!chat.mediaConsentPending) delay(10) }
            assertEquals(0, calls); assertSame(photo, chat.messages.single().attachments.single())
            chat.chooseOnlineMedia(null); awaitIdle(chat); assertEquals(0, calls)
            assertFalse(chat.mediaConsentPending); assertTrue(OnlineMediaSettings.askEveryTime(app))
            assertEquals(OnlineMediaMode.ERASE_METADATA, OnlineMediaSettings.mode(app))
        } finally { chat.close(); photo.discard() }
    }
    @Test fun historyOffPreviousVersionRestoreRehydratesBoundedPhotoPreviewWithoutChangingContentOrSending() = onMain {
        prefs(); var calls = 0
        val input = Bitmap.createBitmap(1200, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val photo = try { LumoAttachments.fromBitmap(input, "Retained previous photo") } finally { input.recycle() }
        val first = completed("Explain boats")
        val original = listOf(first, LumoMessage("assistant", "Original answer"),
            completed("Original photo caption").copy(attachments = listOf(photo)), LumoMessage("assistant", "Original photo answer"))
        val chat = conversation(backend = ChatCompletionBackend { _, _, _, _, _ -> calls++; "Revised answer" })
        var restoredPreview: Bitmap? = null
        try {
            chat.restore(original, "Original unsent draft")
            assertTrue(chat.beginMessageEdit(first.id)); assertTrue(chat.resendEditedMessage("Explain small boats")); awaitIdle(chat)
            assertEquals(1, calls); assertTrue(chat.canRestorePreviousEditVersion)
            assertFalse(chat.messages.any { it.attachments.isNotEmpty() })
            assertTrue(chat.restorePreviousEditVersion())
            assertEquals(1, calls); assertEquals(LocalMessageEdit.encoded(original), LocalMessageEdit.encoded(chat.messages.toList()))
            assertEquals("Original unsent draft", chat.draft)
            val restored = chat.messages[2].attachments.single().images.single()
            assertEquals(photo.images.single().jpeg, restored.jpeg)
            restoredPreview = restored.preview
            assertNotNull(restoredPreview); assertFalse(restoredPreview!!.isRecycled)
            assertNotSame(photo.images.single().preview, restoredPreview)
            assertTrue(maxOf(restoredPreview!!.width, restoredPreview!!.height) <= 640)
            assertTrue(restoredPreview!!.allocationByteCount <= 24 * 1024 * 1024)
            assertFalse(app.getSharedPreferences("circle_custom", 0).getBoolean("chat_history_saving", true))
            assertTrue(chat.messages.none { it.responseRegeneration }); assertFalse(chat.busy)
        } finally { chat.close(); restoredPreview?.takeUnless { it.isRecycled }?.recycle(); photo.discard() }
    }
    @Test fun cancelEditRestoresFailedRetryAfterChangingSelectionWithoutRunningIt() = onMain {
        prefs(); var calls = 0
        val seen = mutableListOf<List<LumoMessage>>()
        val chat = conversation(backend = ChatCompletionBackend { _, history, _, _, _ ->
            calls++; seen += history
            if (calls == 1) throw java.io.IOException("Synthetic failed request") else "Explicit retry answer"
        })
        val earlier = completed("Earlier retained question")
        try {
            chat.restore(listOf(earlier, LumoMessage("assistant", "Earlier retained answer")), "")
            assertTrue(chat.send("Failed latest question")); awaitIdle(chat)
            assertEquals(1, calls); assertEquals(RequestPhase.FAILED, chat.messages.last().request!!.phase)
            val failed = chat.messages.toList(); val target = failed.last()
            chat.draft = "Unsent original draft"
            assertTrue(chat.beginMessageEdit(target.id)); chat.draft = "Uncommitted revised latest"
            chat.retry(); delay(20); assertEquals(1, calls)
            assertTrue(chat.beginMessageEdit(earlier.id)); chat.draft = "Uncommitted revised earlier"
            chat.cancelMessageEdit(); delay(20)
            assertNull(chat.editingMessageId); assertEquals("Unsent original draft", chat.draft)
            assertEquals(failed, chat.messages.toList()); assertEquals(1, calls); assertFalse(chat.busy)
            chat.retry(); awaitIdle(chat)
            assertEquals(2, calls); assertEquals("Explicit retry answer", chat.messages.last().text)
            assertEquals(listOf("Earlier retained question", "Earlier retained answer", "Failed latest question"), seen.last().map { it.text })
            assertFalse(chat.messages.any { it.text.startsWith("Uncommitted") })
        } finally { chat.close() }
    }
    @Test fun cancelEditKeepsPausedTaskPlanUsableAndBlocksPlanActionsWhileEditing() = onMain {
        prefs(); val seen = mutableListOf<String>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val host = activity.get()
        val chat = conversation(backend = ChatCompletionBackend { _, history, _, _, _ ->
            seen += history.last().text; "A concise boat answer."
        })
        try {
            assertTrue(chat.send("Explain boat names; tell me which name is shortest"))
            assertTrue(seen.isEmpty()); chat.stop()
            val root = chat.messages.single(); assertTrue(chat.currentTaskPlan()!!.paused)
            chat.draft = "Original unsent draft"
            assertTrue(chat.beginMessageEdit(root.id))
            val plan = chat.currentTaskPlan()!!; val before = chat.messages.toList()
            chat.taskPlanForeground(host, 1); chat.continueTaskPlan(plan.id, host)
            chat.selectTaskPlanReply(plan.id, plan.tasks[0].id)
            chat.skipTaskPlanTask(plan.id, plan.tasks[0].id)
            chat.retryTaskPlanTask(plan.id, plan.tasks[0].id); chat.cancelTaskPlan(plan.id)
            assertEquals(false, chat.tryTaskPlanSend("Explain waves; tell me one wave fact", host))
            chat.retry(); delay(20)
            assertEquals(plan, chat.currentTaskPlan()); assertEquals(before, chat.messages.toList())
            assertTrue(seen.isEmpty()); assertFalse(chat.busy)
            chat.cancelMessageEdit(); delay(20)
            assertEquals("Original unsent draft", chat.draft); assertEquals(plan, chat.currentTaskPlan())
            assertTrue(seen.isEmpty()); assertNull(chat.editingMessageId)
            chat.taskPlanForeground(host, 2); assertTrue(seen.isEmpty())
            chat.continueTaskPlan(plan.id, host); awaitIdle(chat)
            assertEquals(listOf("Explain boat names"), seen)
            assertEquals(LocalTaskStatus.ANSWERED, chat.currentTaskPlan()!!.tasks[0].status)
            assertEquals(LocalTaskStatus.PENDING, chat.currentTaskPlan()!!.tasks[1].status)
            chat.taskPlanForeground(host, 3); awaitIdle(chat)
            assertEquals(listOf("Explain boat names", "tell me which name is shortest"), seen)
            assertTrue(chat.currentTaskPlan()!!.tasks.all { it.status == LocalTaskStatus.ANSWERED })
            assertTrue(chat.messages.all { HomeClockActions.TOOL !in it.tools && it.request?.events.orEmpty().none { event -> event.name == HomeClockActions.TOOL } })
        } finally { chat.close(); host.finish(); activity.pause().stop().destroy() }
    }
}
