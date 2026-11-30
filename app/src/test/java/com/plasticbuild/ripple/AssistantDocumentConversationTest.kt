package com.plasticbuild.ripple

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
import java.time.Duration

/** Actual Send/Stop/restore routing with bundled schemas; no browser, engine, model or upload. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantDocumentConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var providerCalls = 0

    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        // The dedicated background case below sets this preference itself.
        ForegroundReplyFixture.pin(app)
        providerCalls = 0
    }
    private fun pdf(label: String) = LumoAttachment("$label.pdf", pdf = LumoPdf.fromBytes("%PDF-1.4\n$label".toByteArray()))
    private fun video() = LumoAttachment("Synthetic.mp4", document = LumoDocument.fromBytes(
        byteArrayOf(0, 0, 0, 16, 102, 116, 121, 112, 105, 115, 111, 109), "video/mp4"))
    private fun chat(provider: ChatProvider = ChatProvider.LOCAL,
        processor: suspend (AssistantPdfPlan, List<LumoAttachment>, (String) -> Unit) -> List<LumoAttachment>) =
        LumoConversation(app, null, null, homeChat = true, provider = provider,
            completion = ChatCompletionBackend { _, _, _, _, _ -> providerCalls++; error("Document routes must not call an AI provider") },
            placeLookup = { _, _ -> error("Document routes must not call a place provider") }, documentProcessor = processor,
            documentToolsAvailable = { true })

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val task = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(20_000) {
                while (!task.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            }
            task.await()
        } finally { scope.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun finished(owner: LumoConversation) = withTimeout(10_000) { while (owner.busy) delay(1) }
    private fun noDone(owner: LumoConversation) = assertFalse(owner.messages.any { it.role == "assistant" && it.text.startsWith("Done.") })

    @Test fun explicitRememberSendPersistsWithoutAutomaticLearningOrOnlineProviderCall() = onMain {
        UserMemoryStore.save(app, "")
        UserMemoryStore.setAutoLearn(app, false)
        ChatRoutingSettings.setLocalOnly(app, true)
        val owner = chat(ChatProvider.LUMO) { _, _, _ -> error("Remember must not execute a document job") }
        try {
            assertTrue(owner.send("Remember that I prefer metric measurements.")); finished(owner)
            assertEquals(0, providerCalls); assertNull(owner.error)
            assertEquals(1, UserMemoryStore.state.value.explicitRequests.size)
            assertTrue(UserMemoryStore.state.value.explicitRequests.single().text.contains("metric measurements"))
            assertTrue(UserMemoryStore.prompt(app, "measurements", 2200, ChatProvider.LOCAL).contains("metric measurements"))
            val before = UserMemoryStore.state.value.explicitRequests
            val restored = chat(ChatProvider.LUMO) { _, _, _ -> error("Restoring cannot execute a job") }
            try {
                restored.restore(listOf(LumoMessage("user", "Remember that I prefer another unit.", request = ChatRequestState(phase = RequestPhase.RUNNING))), "")
                delay(30); UserMemoryStore.refresh(app)
                assertFalse(restored.busy)
                assertEquals(before, UserMemoryStore.state.value.explicitRequests)
                assertEquals(RequestPhase.INTERRUPTED, restored.messages.single().request!!.phase)
                restored.retry(); finished(restored); UserMemoryStore.refresh(app)
                assertEquals(before, UserMemoryStore.state.value.explicitRequests)
                assertEquals(0, providerCalls)
                assertTrue(restored.messages.last().text.contains("wasn't run again"))
            } finally { restored.close() }
        } finally { owner.close(); UserMemoryStore.save(app, "") }
    }

    @Test fun explicitRememberInGhostOrExcludedChatDoesNotPersistOrContactProvider() = onMain {
        UserMemoryStore.save(app, "")
        for (ghost in listOf(false, true)) {
            val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                ghost = ghost, initiallyNoLearning = !ghost,
                completion = ChatCompletionBackend { _, _, _, _, _ -> providerCalls++; error("A blocked memory is handled by Ripple") })
            try {
                assertTrue(owner.send("Please remember that I prefer concise replies.")); finished(owner)
                assertNull(owner.error); assertTrue(UserMemoryStore.state.value.explicitRequests.isEmpty())
                assertEquals("", UserMemoryStore.document.value); assertEquals(0, providerCalls)
                assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
            } finally { owner.close() }
        }
    }

    @Test fun bundledRealDocumentPackRoutesToTheProcessorThroughTheDefaultGate() = onMain {
        // Debug unit-test assets carry the bundled pack ZIP, so the default availability gate
        // (installed || bundled) must dispatch the job; the job's own prepare() does the setup.
        assertFalse(DocumentToolPack.installed(app)); assertTrue(DocumentToolPack.bundled(app))
        val original = pdf("BUNDLED_ORIGINAL"); val result = pdf("BUNDLED_COMPRESSED")
        var calls = 0
        val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, _ -> providerCalls++; error("Document routes must not call AI") },
            documentProcessor = { plan, inputs, _ ->
                calls++; assertEquals("compress-pdf", plan.steps.single().tool)
                assertEquals(listOf(original.pdf!!.id), inputs.map { it.pdf!!.id }); listOf(result) })
        try {
            assertTrue(owner.stageAttachment { original }); assertTrue(owner.send("Compress this PDF")); finished(owner)
            assertEquals(1, calls); assertEquals(0, providerCalls); assertNull(owner.error)
            assertFalse(owner.messages.any { it.text == DocumentToolPack.INSTALL_MESSAGE })
            assertSame(result, owner.messages.last().attachments.single())
        } finally { owner.close() }
    }

    @Test fun unavailableDocumentToolsDoNotDispatchAnInjectedProcessorOrAProvider() = onMain {
        assertFalse(DocumentToolPack.installed(app))
        for (convert in listOf(false, true)) {
            val original = if (convert) video() else pdf("ABSENT_PACK_ORIGINAL")
            val question = if (convert) "Convert this video to WebM" else "Compress this PDF"
            var calls = 0
            val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                completion = ChatCompletionBackend { _, _, _, _, _ -> providerCalls++; error("Missing tools must not call AI") },
                documentToolsAvailable = { false },
                documentProcessor = { _, _, _ -> calls++; error("Missing tools must not execute the injected processor") })
            try {
                assertTrue(owner.stageAttachment { original }); assertTrue(owner.send(question)); finished(owner)
                assertEquals(0, calls); assertEquals(0, providerCalls); assertNull(owner.error)
                assertEquals(DocumentToolPack.INSTALL_MESSAGE, owner.messages.last().text)
                assertTrue(owner.messages.last().attachments.isEmpty()); assertTrue(owner.messages.last().tools.isEmpty())
                assertSame(original, owner.messages.first().attachments.single())
                assertNull(owner.conversionConsentPending); assertNull(owner.onlineConsentPending); assertNull(owner.mediaConsentToken)
                assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
            } finally { owner.close() }
        }
    }

    @Test fun ordinaryComparisonAfterAnAttachmentStillReachesTheChatProvider() = onMain {
        val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, _ -> providerCalls++; "Lions live in prides; tigers are usually solitary." },
            documentToolsAvailable = { false },
            documentProcessor = { _, _, _ -> error("A subject comparison is not a document operation") })
        try {
            owner.restore(listOf(LumoMessage("user", "Show me a lion"),
                LumoMessage("assistant", "A lion", listOf(LumoAttachment("Lion.png", images = listOf(LumoImage("AA==")))))), "")
            assertTrue(owner.send("Compare lions and tigers in five short bullet points.")); finished(owner)
            assertEquals(1, providerCalls); assertNull(owner.error)
            assertTrue(owner.messages.last().text.contains("prides"))
            assertFalse(owner.messages.last().text.contains(DocumentToolPack.INSTALL_MESSAGE))
        } finally { owner.close() }
    }

    @Test fun compressUsesDocumentToolForLocalAndOnlineProviderEvenInLocalOnly() = onMain {
        for (provider in listOf(ChatProvider.LOCAL, ChatProvider.LUMO)) for (localOnly in listOf(false, true)) {
            ChatRoutingSettings.setLocalOnly(app, localOnly)
            val original = pdf("ORIGINAL"); val result = pdf("COMPRESSED")
            var calls = 0
            val owner = chat(provider) { plan, inputs, progress ->
                calls++; assertEquals("compress-pdf", plan.steps.single().tool)
                assertEquals(listOf(original.pdf!!.id), inputs.map { it.pdf!!.id })
                progress("Synthetic local progress"); listOf(result)
            }
            try {
                assertTrue(owner.stageAttachment { original }); assertTrue(owner.send("Compress this PDF")); finished(owner)
                assertEquals(1, calls); assertEquals(0, providerCalls); assertNull(owner.error)
                assertNull(owner.mediaConsentToken); assertNull(owner.onlineConsentPending); assertNull(owner.conversionConsentPending)
                assertEquals(result.pdf!!.id, owner.messages.last().attachments.single().pdf!!.id)
                assertEquals(listOf(AssistantPdfTools.NAME), owner.messages.last().tools)
                assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
            } finally { owner.close() }
        }
    }

    @Test fun exactCatalogRequestRunsWithoutAProviderOrHelperAndReturnsTheOwnedResult() = onMain {
        for (provider in listOf(ChatProvider.LOCAL, ChatProvider.LUMO)) for (localOnly in listOf(false, true)) {
            ChatRoutingSettings.setLocalOnly(app, localOnly)
            AssistantHelpSettings.setLocalEnabled(app, true)
            val original = pdf("CATALOG_ORIGINAL"); val returned = pdf("CATALOG_RESULT")
            var calls = 0
            val owner = chat(provider) { plan, inputs, _ ->
                calls++; assertEquals("compress-pdf", plan.steps.single().tool)
                assertEquals(listOf(original.pdf!!.id), inputs.map { it.pdf!!.id })
                listOf(returned)
            }
            try {
                assertTrue(owner.stageAttachment { original })
                assertTrue(owner.send("Use Compress")); finished(owner)
                assertEquals(1, calls); assertEquals(0, providerCalls); assertNull(owner.error)
                assertNull(owner.mediaConsentToken); assertNull(owner.onlineConsentPending)
                assertNull(owner.conversionConsentPending); assertNull(owner.visualDocument)
                assertEquals(returned.pdf!!.id, owner.messages.last().attachments.single().pdf!!.id)
                assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
            } finally { owner.close() }
        }
    }

    @Test fun missingWatermarkTextClarifiesWithoutExecutingOrCallingProvider() = onMain {
        var calls = 0
        val owner = chat { _, _, _ -> calls++; listOf(pdf("SHOULD_NOT_EXIST")) }
        try {
            owner.stageAttachment { pdf("ORIGINAL") }; assertTrue(owner.send("Add a watermark to this PDF")); finished(owner)
            assertEquals(0, calls); assertEquals(0, providerCalls); assertNull(owner.error)
            assertTrue(owner.messages.last().text.contains("text", true)); assertTrue(owner.messages.last().attachments.isEmpty())
            assertTrue(owner.messages.last().tools.isEmpty()); noDone(owner)
        } finally { owner.close() }
    }

    @Test fun followupUsesMostRecentReturnedBatchInsteadOfOriginalAttachment() = onMain {
        val original = pdf("ORIGINAL"); val first = pdf("RETURNED_ONE"); val second = pdf("RETURNED_TWO")
        val observed = mutableListOf<List<String>>()
        val owner = chat { _, inputs, _ ->
            observed += inputs.map { it.pdf!!.id }
            if (observed.size == 1) listOf(first, second) else listOf(pdf("FINAL"))
        }
        try {
            owner.stageAttachment { original }; assertTrue(owner.send("Compress this PDF")); finished(owner)
            assertTrue(owner.send("Compress these PDFs")); finished(owner)
            assertEquals(listOf(listOf(original.pdf!!.id), listOf(first.pdf!!.id, second.pdf!!.id)), observed)
            assertNull(owner.error); assertEquals(0, providerCalls)
            assertArrayEquals("%PDF-1.4\nORIGINAL".toByteArray(), original.pdf.bytes)
        } finally { owner.close() }
    }

    @Test fun stopRejectsFileReturnedByAnUncooperativeLateProcessor() = onMain {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val returned = CompletableDeferred<Unit>()
        val owner = chat { _, _, _ ->
            entered.complete(Unit)
            withContext(NonCancellable) { release.await(); returned.complete(Unit); listOf(pdf("LATE_RESULT")) }
        }
        try {
            owner.stageAttachment { pdf("ORIGINAL") }; assertTrue(owner.send("Compress this PDF")); entered.await()
            owner.stop(); release.complete(Unit); returned.await(); delay(30)
            assertFalse(owner.busy); assertNull(owner.conversionConsentPending); noDone(owner)
            assertTrue(owner.messages.filter { it.role == "assistant" }.all { it.attachments.isEmpty() })
            assertEquals(RequestPhase.INTERRUPTED, owner.messages.last { it.role == "user" }.request!!.phase)
        } finally { release.complete(Unit); owner.close() }
    }

    @Test fun closedChatCannotPublishLateFilesOrBeReopenedBySend() = onMain {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val returned = CompletableDeferred<Unit>()
        val owner = chat { _, _, _ ->
            entered.complete(Unit)
            withContext(NonCancellable) { release.await(); returned.complete(Unit); listOf(pdf("LATE_RESULT")) }
        }
        try {
            owner.stageAttachment { pdf("ORIGINAL") }; assertTrue(owner.send("Compress this PDF")); entered.await()
            owner.close(); release.complete(Unit); returned.await(); delay(30)
            assertTrue(owner.messages.isEmpty()); assertFalse(owner.canExportFiles()); assertFalse(owner.send("Compress this PDF"))
            assertNull(owner.conversionConsentPending); assertEquals(0, providerCalls)
        } finally { release.complete(Unit); owner.close() }
    }
    @Test fun leavingChatCancelsItsLocalDocumentJobEvenWhenBackgroundRepliesAreEnabled() = onMain {
        for (background in listOf(false, true)) {
            BackgroundResponseSettings.setEnabled(app, background)
            ConversionFallbackSettings.setEnabled(app, true)
            val entered = CompletableDeferred<Unit>(); val canceled = CompletableDeferred<Unit>()
            val owner = chat { _, _, _ ->
                entered.complete(Unit)
                try { awaitCancellation() } finally { canceled.complete(Unit) }
            }
            try {
                owner.stageAttachment { pdf("ORIGINAL") }; assertTrue(owner.send("Compress this PDF")); entered.await()
                assertEquals(ToolPhase.STARTED, owner.messages.last { it.role == "user" }.request!!.events.last().phase)
                owner.pauseForegroundTools(); canceled.await(); finished(owner)
                assertTrue(owner.retryNotice.orEmpty().contains("Document processing paused after leaving Ripple"))
                assertNull(owner.conversionConsentPending); noDone(owner)
                assertEquals(0, providerCalls)
            } finally { owner.close() }
        }
    }

    @Test fun restoringInterruptedDocumentRequestNeverExecutesOrSendsItAgain() = onMain {
        var calls = 0
        val owner = chat { _, _, _ -> calls++; listOf(pdf("SHOULD_NOT_EXIST")) }
        try {
            owner.restore(listOf(LumoMessage("user", "Compress this PDF", listOf(pdf("ORIGINAL")),
                request = ChatRequestState(phase = RequestPhase.RUNNING))), "Retained draft")
            delay(30)
            assertEquals(0, calls); assertEquals(0, providerCalls); assertFalse(owner.busy)
            assertEquals("Retained draft", owner.draft); assertTrue(owner.error.orEmpty().contains("Nothing was sent again"))
            assertEquals(RequestPhase.INTERRUPTED, owner.messages.single().request!!.phase)
        } finally { owner.close() }
    }

    @Test fun emptyOrUnverifiedToolResultsCannotProduceDone() = onMain {
        for (result in listOf(emptyList(), listOf(LumoAttachment("Unverified.txt", text = "NOT A VERIFIED FILE")))) {
            val owner = chat { _, _, _ -> result }
            try {
                owner.stageAttachment { pdf("ORIGINAL") }; assertTrue(owner.send("Compress this PDF")); finished(owner)
                assertTrue(owner.error.orEmpty().contains("no verified file")); noDone(owner)
                assertEquals(RequestPhase.FAILED, owner.messages.last { it.role == "user" }.request!!.phase)
                assertTrue(owner.messages.filter { it.role == "assistant" }.all { it.attachments.isEmpty() })
            } finally { owner.close() }
        }
        assertEquals(0, providerCalls)
    }

    @Test fun capabilityQuestionReturnsActualInventoryWithoutModelOrExecutor() = onMain {
        var calls = 0
        val modelStatus = LocalModelManager.status.value
        val owner = chat(ChatProvider.LUMO) { _, _, _ -> calls++; error("Inventory must not run an engine") }
        try {
            assertTrue(owner.send("What can you do?")); finished(owner)
            val answer = owner.messages.last().text
            assertTrue(answer.contains("automatic PDF operations")); assertTrue(answer.contains("interactive tools"))
            assertTrue(answer.contains("247 distinct extensions")); assertTrue(answer.contains("Online conversion fallback: off"))
            assertTrue(answer.contains("not run any tool, loaded a model or contacted a service"))
            assertEquals(modelStatus, LocalModelManager.status.value); assertEquals(0, calls); assertEquals(0, providerCalls)
            assertNull(owner.conversionConsentPending); assertNull(owner.onlineConsentPending)
        } finally { owner.close() }
    }

    @Test fun localFailureWithDefaultOffNeverOffersUpload() = onMain {
        assertFalse(ConversionFallbackSettings.enabled(app))
        var calls = 0
        val owner = chat { _, _, _ -> calls++; throw AssistantPdfJobs.LocalConversionUnavailable("Synthetic local failure") }
        try {
            owner.stageAttachment { video() }; assertTrue(owner.send("Convert this video to WebM")); finished(owner)
            assertEquals(1, calls); assertNull(owner.conversionConsentPending); assertNull(owner.onlineConsentPending)
            assertTrue(owner.error.orEmpty().contains("Synthetic local failure")); noDone(owner); assertEquals(0, providerCalls)
        } finally { owner.close() }
    }

    @Test fun stopCancelsConversionWithoutOfferingFallbackEvenWhenEnabled() = onMain {
        ConversionFallbackSettings.setEnabled(app, true)
        val entered = CompletableDeferred<Unit>(); val canceled = CompletableDeferred<Unit>()
        val owner = chat { _, _, _ ->
            entered.complete(Unit)
            try { awaitCancellation() } finally { canceled.complete(Unit) }
        }
        try {
            owner.stageAttachment { video() }; assertTrue(owner.send("Convert this video to WebM")); entered.await()
            owner.stop(); canceled.await(); delay(30)
            assertNull(owner.conversionConsentPending); assertFalse(owner.busy); noDone(owner)
            assertEquals(0, providerCalls); assertTrue(owner.messages.filter { it.role == "assistant" }.all { it.attachments.isEmpty() })
        } finally { owner.close() }
    }

    @Test fun ghostPhotoConversionFailureNeverOffersOriginalUploadEvenWhenFallbackIsEnabled() = onMain {
        ConversionFallbackSettings.setEnabled(app, true)
        for (preview in listOf(true, false)) {
            var calls = 0
            val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL, ghost = true,
                completion = ChatCompletionBackend { _, _, _, _, _ -> error("Conversion must not call a provider") },
                documentProcessor = { _, _, _ -> calls++; throw AssistantPdfJobs.LocalConversionUnavailable("Synthetic local failure") },
                documentToolsAvailable = { true })
            val original = LumoAttachment("Private.webp", images = if (preview) listOf(LumoImage("AA==")) else emptyList(),
                document = LumoDocument.fromBytes("synthetic-original".toByteArray(), "image/webp"))
            try {
                assertTrue(owner.stageAttachment { original }); assertTrue(owner.send("Convert this file to MP4")); finished(owner)
                assertEquals(1, calls); assertNull(owner.conversionConsentPending); assertNull(owner.onlineConsentPending)
                assertTrue(owner.error.orEmpty().contains("original photo was not uploaded")); noDone(owner)
                assertArrayEquals("synthetic-original".toByteArray(), original.document!!.bytes)
            } finally { owner.close() }
        }
    }
}
