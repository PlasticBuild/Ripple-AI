package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/** Build 60 batch 2: translation host ownership, chat photos for Ask Brave, model preparation, streamed prose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class Build60CoreFixesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    private fun photo(document: LumoDocument? = null, images: Int = 1, name: String = "IMG_0001.HEIC") =
        LumoAttachment(name, List(images) { LumoImage("/9j/AAAA") }, document = document)
    private fun failure(proof: RustInferenceRetirementProof? = RustInferenceRetirementProof.TERMINAL,
        kind: RustInferenceFailureKind = RustInferenceFailureKind.DEADLINE) = LocalInferenceFailure.fromWorker(
        RustInferenceWorkerFailure(11, 9, kind, RustInferenceWorkerProtocol.TIMEOUT, proof), 9, 7)

    // (A) Whole-screen translation owns its Ask Brave page while it covers the capture.
    @Test fun aCoveringWindowOwnsTheBrokerHostAndReleaseReturnsIt() {
        val broker = BraveWebsiteBroker(app, ghost = false) { true }
        val translation = Any(); val other = Any()
        assertTrue(broker.hostedBy(null))
        broker.claimHost(translation)
        assertFalse("The covered capture host must not mount the page", broker.hostedBy(null))
        assertTrue(broker.hostedBy(translation))
        broker.releaseHost(other)
        assertTrue("Only the owner can release its claim", broker.hostedBy(translation))
        broker.releaseHost(translation)
        assertTrue(broker.hostedBy(null))
    }

    @Test fun translationShowsItsAttentionCardOnlyForAnApprovedPageThatNeedsThePerson() {
        val request = BraveWebsiteBroker.Request("Translate", emptyList(), BraveWebsitePurpose.SCREEN_TEXT, emptySet(), {})
        assertFalse(ScreenTranslationBrave.needsPerson(null))
        request.error("Needs attention")
        assertFalse("A review dialog shows its own error", ScreenTranslationBrave.needsPerson(request))
        request.approved("prompt", "session")
        assertFalse(ScreenTranslationBrave.needsPerson(request))
        request.error("Brave AI needs attention.")
        assertTrue(ScreenTranslationBrave.needsPerson(request))
        request.error(null); request.manual(true)
        assertTrue(ScreenTranslationBrave.needsPerson(request))
    }

    // (B) Main-chat photos: exact latest-turn photo only; the imported original is never the upload.
    @Test fun importedHeicPhotoWithItsOriginalIsAnOrdinaryChatPhoto() {
        val heic = photo(LumoDocument.fromBytes(byteArrayOf(1, 2, 3), "image/heic"))
        val choice = BraveWebsitePhotoTurn.choose(LumoMessage("user", "What is this?", listOf(heic)), null)
        assertTrue(choice is BraveWebsitePhotoTurn.Photo)
        assertSame(heic, (choice as BraveWebsitePhotoTurn.Photo).attachment)
        assertTrue(BraveWebsitePhotoTurn.choose(LumoMessage("user", "Hi"), null) is BraveWebsitePhotoTurn.TextOnly)
    }

    @Test fun ctsCaptureStaysIdentityBoundAndAnEqualCopyIsOnlyAChatPhoto() {
        val crop = photo(name = "Screen selection")
        assertTrue(BraveWebsitePhotoTurn.choose(LumoMessage("user", "Explain", listOf(crop)), crop) is BraveWebsitePhotoTurn.Capture)
        assertTrue(BraveWebsitePhotoTurn.choose(LumoMessage("user", "Explain", listOf(crop.copy())), crop) is BraveWebsitePhotoTurn.Photo)
    }

    @Test fun filesSeveralPhotosAndNonImageOriginalsAreRefusedWithoutUpload() {
        val refused = listOf(
            listOf(photo(), photo()),
            listOf(photo(images = 2)),
            listOf(LumoAttachment("notes.txt", text = "private")),
            listOf(photo(LumoDocument.fromBytes(byteArrayOf(1), "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))))
        refused.forEach { attachments ->
            val choice = BraveWebsitePhotoTurn.choose(LumoMessage("user", "Explain", attachments), null)
            assertTrue(choice is BraveWebsitePhotoTurn.Refused)
            assertTrue((choice as BraveWebsitePhotoTurn.Refused).message.contains("nothing was uploaded"))
        }
    }

    @Test fun chatPhotoWithoutAMountedTranscriptCapabilityFailsBeforeStatusOrUpload() = runBlocking {
        var uploads = 0
        val text = BraveWebsiteRequests { _, _, _, _ -> error("A photo turn must not fall back to text") }
        val image = BraveWebsiteImageRequests { _, _, _ -> uploads++; error("Not a CTS crop") }
        val result = kotlinx.coroutines.withContext(text + image) { runCatching {
            BraveWebsiteNative.complete(app, listOf(LumoMessage("user", "What is this?", listOf(photo()))),
                BraveWebsitePurpose.ANSWER, { fail("No status before refusal") }, null, { fail("No publication") },
                onlineMediaMode = OnlineMediaMode.ERASE_METADATA)
        } }.exceptionOrNull()
        assertTrue(result is IOException); assertTrue(result!!.message!!.contains("nothing was uploaded"))
        assertEquals(0, uploads)
        val helper = runCatching { BraveWebsiteNative.complete(app, listOf(LumoMessage("user", "What is this?", listOf(photo()))),
            BraveWebsitePurpose.RESEARCH, { fail("No status") }, null, { fail("No publication") }) }.exceptionOrNull()
        assertTrue("Helpers and research never upload a chat photo", helper is IOException)
    }

    @Test fun chatPhotoMayCarryVisibleEarlierTextButCaptureImagesNever() {
        val history = listOf(BraveVisibleMessage("user", "Earlier question", hasAttachments = true),
            BraveVisibleMessage("assistant", "Earlier answer"))
        assertEquals(history, BraveWebsiteContract.automaticHistory("What is in this photo?", history,
            BraveWebsitePurpose.CHAT_PHOTO, "", emptySet()))
        assertTrue(BraveWebsiteContract.automaticHistory("Explain", history, BraveWebsitePurpose.CAPTURE_IMAGE, "", emptySet()).isEmpty())
        val prompt = BraveWebsiteContract.prompt("What is in this photo?", history, true, false, BraveWebsitePurpose.CHAT_PHOTO, "", emptySet())
        assertTrue(prompt.contains("Only the photo attached to the current request was uploaded"))
        assertFalse("A photo turn never offers app tool proposals", prompt.contains("ripple_tool"))
        assertEquals(setOf(BraveWebsitePurpose.CAPTURE_IMAGE, BraveWebsitePurpose.CHAT_PHOTO), BraveWebsiteBroker.imagePurposes)
    }

    @Test fun descriptionOnlyPhotoTurnUsesOnlyTheLabelledLocalSummaryRecord() {
        val prepared = "What is in this photo?\n\n" + org.json.JSONObject().put("type", "local_attachment_summary")
            .put("attachment", 1).put("status", "local_summary").put("summary", "A red bicycle against a wall.")
            .put("original_uploaded", false)
        assertEquals("A red bicycle against a wall.", BraveWebsitePhotoDescription.summary(prepared))
        assertNull(BraveWebsitePhotoDescription.summary("{\"type\":\"local_attachment_summary\",\"summary\":\"x\",\"original_uploaded\":true}"))
        assertNull(BraveWebsitePhotoDescription.summary("No record"))
        val query = BraveWebsitePhotoDescription.query(null, "A red bicycle.")
        assertTrue(query.startsWith(BraveWebsiteNative.PHOTO_ONLY_QUESTION))
        assertTrue(query.contains("the photo itself was not uploaded"))
    }

    // (C) Model preparation is visible beside the composer and only gates Send in a local chat.
    @Test fun preparationTextNamesTheModelAndGatesOnlyLocalSendWhileLoading() {
        val loading = LocalModelPreparationState("quality", LocalModelPreparationPhase.LOADING)
        assertTrue(LocalModelPreparationText.message(loading)!!.contains(LocalModelCatalog.quality.title))
        assertTrue(LocalModelPreparationText.blocksSend(loading, localChat = true))
        assertFalse(LocalModelPreparationText.blocksSend(loading, localChat = false))
        assertFalse(LocalModelPreparationText.blocksSend(loading.copy(phase = LocalModelPreparationPhase.ERROR), true))
        assertNull(LocalModelPreparationText.message(LocalModelPreparationState()))
        assertTrue(LocalModelPreparationText.message(loading.copy(phase = LocalModelPreparationPhase.ERROR))!!.contains("try again"))
    }

    // (D) Completed, guarded sentences may stay visible while a delayed online recovery helper runs.
    @Test fun completedSentencesDropTheUnfinishedTail() {
        assertEquals("One fact. Two facts!", GuardedLocalAnswerStream.completedSentences("One fact. Two facts! Three unfin"))
        assertEquals("", GuardedLocalAnswerStream.completedSentences("No sentence end yet"))
        assertEquals("Version 3.5 is current.", GuardedLocalAnswerStream.completedSentences("Version 3.5 is current. It ships"))
    }

    @Test fun everyFailureClearsTheReplyStreamAndOnlyRecoverableOnesOfferAPreviewCandidate() = runBlocking {
        for ((thrown, candidate) in listOf<Pair<Exception, String>>(failure() to "A safe first sentence here.",
            failure(proof = null) to "", IOException("Synthetic") to "")) {
            val shown = mutableListOf<String>(); val displayed = mutableListOf<String>()
            val preview = LocalRecoveryPreview(displayed::add)
            val result = kotlinx.coroutines.withContext(preview) { runCatching {
                LocalAnswerStreaming.generate("Answer briefly.", shown::add) { delta ->
                    delta("A safe first sentence here. And an unfinished second ")
                    throw thrown
                } }.exceptionOrNull() }
            assertSame(thrown, result)
            assertEquals("The reply stream itself never keeps failed text", "", shown.last())
            assertTrue("Nothing is displayed until a helper is admitted", displayed.isEmpty())
            preview.publish()
            assertEquals(candidate.takeIf { it.isNotEmpty() }?.let(::listOf) ?: emptyList<String>(), displayed)
        }
    }

    private fun snapshot() = AssistantHelpRecoverySnapshot(7, "turn7:policy1", ChatProvider.LUMO, true, true, true)
    private suspend fun failingPrimary(shown: (String) -> Unit): String =
        LocalAnswerStreaming.generate("Answer briefly.", shown) { delta ->
            delta("Apples grow on trees. They are")
            throw failure()
        }

    @Test fun delayedHelperShowsOnlyTheDisplayPreviewThenTheVerifiedAnswerReplacesIt() = runBlocking<Unit> {
        val shown = mutableListOf<String>(); var display = ""
        val helperStarted = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val turn = async(LocalRecoveryPreview { display = it }) {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                listOf(LumoMessage("user", "What is an apple?")), { false }, { false },
                AssistantHelpRecoveryBackend { _, recheck ->
                    helperStarted.complete(Unit); release.await(); recheck(); "An apple is a fruit."
                }, shown::add, primary = { failingPrimary(shown::add) })
        }
        helperStarted.await(); yield()
        assertEquals("Completed guarded sentences are visible while the helper waits", "Apples grow on trees.", display)
        // Genuine streaming before the failure is legitimate; what matters is that the reply stream was
        // cleared on failure and stays empty while the helper waits, with the preview held separately.
        assertTrue("The local answer really streamed first", shown.any { it.contains("Apples grow") })
        assertEquals("The reply stream is empty while the helper waits", "", shown.last())
        release.complete(Unit)
        assertEquals("An apple is a fruit.", turn.await())
        assertEquals("An apple is a fruit.", shown.last()); assertEquals("", display)
    }

    @Test fun noHelperHelperFailureAndCancellationNeverLeaveThePreview() = runBlocking<Unit> {
        // No admitted helper: nothing is ever displayed.
        var displayed = mutableListOf<String>()
        val declined = kotlinx.coroutines.withContext(LocalRecoveryPreview(displayed::add)) { runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), false,
                listOf(LumoMessage("user", "What is an apple?")), { false }, { false },
                AssistantHelpRecoveryBackend { _, _ -> error("Not admitted") }, {}, primary = { failingPrimary {} })
        }.exceptionOrNull() }
        assertTrue(declined is LocalInferenceFailure); assertTrue(displayed.none(String::isNotEmpty))
        // Helper failure: shown while waiting, then cleared.
        displayed = mutableListOf()
        val failed = kotlinx.coroutines.withContext(LocalRecoveryPreview(displayed::add)) { runCatching {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                listOf(LumoMessage("user", "What is an apple?")), { false }, { false },
                AssistantHelpRecoveryBackend { _, _ -> throw IOException("Synthetic helper failure") }, {},
                primary = { failingPrimary {} })
        }.exceptionOrNull() }
        assertTrue(failed is IOException)
        assertEquals(listOf("Apples grow on trees.", ""), displayed)
        // Stop/revocation while the helper waits: cancellation clears it.
        var display = ""
        val waiting = CompletableDeferred<Unit>()
        val turn = async(LocalRecoveryPreview { display = it }) {
            AssistantPrimaryRecovery.complete(ChatProvider.LOCAL, AssistantRecoveryOwner(7, ::snapshot), true,
                listOf(LumoMessage("user", "What is an apple?")), { false }, { false },
                AssistantHelpRecoveryBackend { _, _ -> waiting.complete(Unit); kotlinx.coroutines.awaitCancellation() }, {},
                primary = { failingPrimary {} })
        }
        waiting.await(); yield(); assertEquals("Apples grow on trees.", display)
        turn.cancel(); turn.join()
        assertEquals("", display)
    }

    // Brave screen work: only a paused host's cancellation may restart; timeouts and declines are visible.
    private val image = android.graphics.Bitmap.createBitmap(40, 24, android.graphics.Bitmap.Config.ARGB_8888)
    private val nodes = listOf(com.plasticbuild.ripple.ui.components.TextNode("0", "sakalı", android.graphics.Rect(1, 2, 10, 6),
        listOf(com.plasticbuild.ripple.ui.components.Word("sakalı", 0, 0, 6, android.graphics.RectF(1f, 2f, 10f, 6f)))))
    private fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    private fun braveScreen(outcomes: MutableList<() -> Nothing?>, calls: IntArray) = ScreenProcessing(app, image, { nodes }, { true },
        warm = { _, _ -> }, providerRequest = { id, input, _, source, target, _, _, _ ->
            assertEquals("ask_brave", id); calls[0]++
            outcomes.removeFirstOrNull()?.invoke()
            OnlineScreenResult(input, emptyList(), emptyList(), source, target)
        })

    @Test fun onlyAHostPauseCancellationRestartsAndOnlyWhenThatHostResumes() {
        val calls = intArrayOf(0)
        val p = braveScreen(mutableListOf({ throw BraveWebsiteHostPaused() }), calls)
        try {
            p.start(); p.selectForFeature(ProcessingMode.BRAVE, translation = true); idle()
            assertEquals(1, calls[0]); assertTrue(p.hostPaused); assertNull(p.state.value.failure)
            p.refreshNetwork(); idle()
            assertEquals("Nothing restarts while the host is away", 1, calls[0])
            p.hostResumed(); idle()
            assertEquals(2, calls[0]); assertFalse(p.hostPaused); assertNotNull(p.result())
            p.hostResumed(); idle(); assertEquals("A finished result is never re-sent", 2, calls[0])
        } finally { p.close(); idle() }
    }

    @Test fun timeoutDeclineAndErrorsAreVisibleAndNeverRepeatedByResume() {
        for (outcome in listOf<() -> Nothing?>({ throw BraveWebsiteTimeout() },
            { throw kotlinx.coroutines.CancellationException("Review declined") }, { throw IOException("Page refused") })) {
            val calls = intArrayOf(0)
            val p = braveScreen(mutableListOf(outcome), calls)
            try {
                p.start(); p.selectForFeature(ProcessingMode.BRAVE, translation = true); idle()
                assertEquals(1, calls[0]); assertFalse(p.hostPaused)
                assertNotNull(p.state.value.failure)
                assertTrue(p.state.value.translationDetail.orEmpty().contains("Using local results"))
                p.hostResumed(); p.refreshNetwork(); idle()
                assertEquals("No silent automatic repeat", 1, calls[0])
                p.retry(); idle()
                assertEquals("An explicit Retry asks again", 2, calls[0])
            } finally { p.close(); idle() }
        }
        val timeout: Throwable = BraveWebsiteTimeout()
        assertFalse(timeout is kotlinx.coroutines.CancellationException)
    }

    // Readiness: a retired or unsupported NPU pack alone does not make Local AI a viable default.
    @Test fun viableLocalDefaultIgnoresUnselectedRetiredPacksAndUnsupportedNpu() {
        val retired = OptionalTextModelCatalog.profiles.first().id
        val npu = LocalModelCatalog.liteRtGemma4Sm8750.id
        assertFalse(LocalModelReadiness(setOf(retired)).viableChoiceExists(null, false))
        assertTrue("A saved manual retired choice still works", LocalModelReadiness(setOf(retired)).viableChoiceExists(retired, false))
        assertFalse(LocalModelReadiness(setOf(npu)).viableChoiceExists(npu, npuSupported = false))
        assertFalse(LocalModelReadiness(setOf(npu)).viableChoiceExists(null, npuSupported = true))
        assertFalse("Removed LiteRT storage tombstone is never viable",
            LocalModelReadiness(setOf(npu)).viableChoiceExists(npu, npuSupported = true))
        assertTrue(LocalModelReadiness(setOf("lfm3_vl_2b_q4")).viableChoiceExists("quality", false))
        // Removed LFM2.5 storage tombstones are never viable, even as the saved manual choice.
        assertFalse(LocalModelReadiness(setOf("balanced")).viableChoiceExists("balanced", false))
        assertFalse(LocalModelReadiness(setOf("high_quality")).viableChoiceExists("high_quality", false))
        // Root retired the Qwen text packs too; like any retired pack they count only as the saved manual choice.
        assertFalse(LocalModelReadiness(setOf(LocalModelCatalog.qwen35Text.id)).viableChoiceExists(null, false))
        assertTrue(LocalModelReadiness(setOf("max_quality")).viableChoiceExists(null, false))
        assertFalse(LocalModelReadiness().viableChoiceExists(null, true))
    }
}
