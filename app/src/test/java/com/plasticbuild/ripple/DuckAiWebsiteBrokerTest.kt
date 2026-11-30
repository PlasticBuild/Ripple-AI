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
import kotlin.coroutines.EmptyCoroutineContext

/** Fake public page receipts exercise the real broker; no models, website or WebView are run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class DuckAiWebsiteBrokerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val parent = SupervisorJob(); val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(10_000) { while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }; work.await() } }
        finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun CoroutineScope.ask(broker: DuckAiWebsiteBroker, history: List<LumoMessage>, update: (String) -> Unit = {}, permit: BackgroundResponsePermit? = null) =
        async(context = permit ?: EmptyCoroutineContext, start = CoroutineStart.UNDISPATCHED) { runCatching {
            withContext(broker.requests) { DuckAiWebsiteRequests.request(history, update, {}) }
        } }
    private fun mount(broker: DuckAiWebsiteBroker): Any = Any().also { broker.attach(it, true) }
    private fun history() = listOf(LumoMessage("user", "Earlier synthetic question"), LumoMessage("assistant", "Earlier synthetic answer"))
    private fun probe(users: Int = 1, images: Int = 0) = DuckAiWebsiteActions.Probe(123, "", "6 Luna", true, false, true, true, false, 0, 0, users, images, -1)
    private fun poll(broker: DuckAiWebsiteBroker, text: String = "Synthetic website answer", done: Boolean = true, users: Int = 1, attempt: Boolean = true, images: Int = 0) {
        val r = requireNotNull(broker.pending)
        if (r.document == 0L) { r.document = 123; r.baselineResponse = "old-assistant-message-0-1" }
        if (attempt && !r.sendAttempted) { r.modelVerified = true; r.filled = true; broker.beginSend(r) }
        broker.observed(r, 123, DuckAiWebsiteContract.Observation("READY", requireNotNull(r.wire), "new-assistant-message-0-2", text, r.model.title, done, 0), probe(users, images))
    }

    private class FakePage : DuckAiWebsitePageHandle {
        var runningState = true
        var closes = 0
        override fun attach(): android.webkit.WebView = error("No UI or website in this broker regression")
        override fun setRunning(running: Boolean) { this.runningState = running }
        override fun detach() { runningState = false }
        override fun close() { closes++ }
    }

    @Test fun completedPhotoContinueSurvivesAgentSwitchWithoutResendingItsPhotoOrHistory() = onMain {
        val pages = mutableListOf<FakePage>()
        val broker = DuckAiWebsiteBroker(app, false, createPage = { _, _, _ -> FakePage().also(pages::add) }) { true }
        val host = mount(broker)
        val photo = LumoAttachment("Original selected area", listOf(LumoImage("synthetic-photo-bytes")))
        val original = listOf(
            LumoMessage("user", "HIDDEN INITIAL PROMPT", listOf(photo), displayText = null, id = "original-crop"),
            LumoMessage("assistant", "Visible Google answer"),
            LumoMessage("user", "Remember the codeword violet. Describe the image in one short sentence."))
        val file = java.io.File.createTempFile("duck-owner-", ".jpg", app.cacheDir).also { it.writeBytes(byteArrayOf(1)) }
        val upload = DuckAiPhotoUpload(android.net.Uri.parse("content://synthetic/crop.jpg"), file, 16, 16)
        try {
            assertTrue(broker.approveScreenContinuation(original, "original-crop") { true })
            val projected = withContext(broker.requests) { DuckAiWebsiteRequests.prepare(original) }
            val first = async(start = CoroutineStart.UNDISPATCHED) { withContext(broker.requests) {
                DuckAiWebsiteRequests.request(projected, {}, {}, upload)
            } }
            val page = broker.page() as FakePage
            val firstRequest = requireNotNull(broker.pending)
            firstRequest.chooserConsumed = true; firstRequest.previewStamp = 16 to 16
            assertFalse(requireNotNull(firstRequest.wire).contains("HIDDEN INITIAL PROMPT"))
            poll(broker, "Violet. The image says Welcome.", images = 1)
            poll(broker, "Violet. The image says Welcome.", images = 1)
            val firstReply = first.await().text
            val followHistory = original + LumoMessage("assistant", firstReply) +
                LumoMessage("user", "What codeword did I mention, and what words are visible in the image?")
            val follow = ask(broker, followHistory)
            assertTrue(requireNotNull(broker.pending).retainedModel); assertNull(broker.pending?.photo)
            poll(broker, "Violet and Welcome."); poll(broker, "Violet and Welcome.")
            val secondReply = follow.await().getOrThrow().text
            val epoch = broker.pageEpoch
            val shared = broker.sharedTranscript.toList()

            broker.detach(host) // CTS switches to Google while retaining the native Duck transcript.
            assertFalse(page.runningState); assertEquals(0, page.closes)
            assertFalse(broker.canDispatchQueued()); assertNull(broker.pending)
            assertEquals(epoch, broker.pageEpoch); assertEquals(shared, broker.sharedTranscript)
            val resumed = mount(broker)
            assertSame(page, broker.page()); assertEquals(1, pages.size); assertTrue(page.runningState)
            broker.detach(host) // A delayed old Compose disposal cannot retire the replacement host.
            assertTrue(broker.canDispatchQueued()); assertTrue(page.runningState)
            val question = "Write 40 numbered tips for clear technical writing. Give three sentences for each tip. End with WRITING COMPLETE."
            val finalHistory = followHistory + LumoMessage("assistant", secondReply) + LumoMessage("user", question)
            val last = ask(broker, finalHistory)
            val next = requireNotNull(broker.pending)
            assertEquals(question, next.wire); assertFalse(next.reviewHistory); assertTrue(next.retainedModel)
            assertNull(next.photo); assertFalse(next.attachAttempted); assertFalse(next.sendAttempted)
            assertEquals(epoch, broker.pageEpoch); assertEquals(1, pages.size)
            poll(broker, "WRITING COMPLETE."); poll(broker, "WRITING COMPLETE.")
            assertEquals("WRITING COMPLETE.", last.await().getOrThrow().text)
            broker.paused(resumed); assertFalse(page.runningState); assertEquals(0, page.closes)
            broker.clearTransient(); assertEquals(1, page.closes); assertFalse(broker.started)
            // Destroying a document also retires its photo receipts. The same old
            // crop cannot silently become known to a replacement web document.
            broker.resumed(resumed)
            assertTrue(ask(broker, finalHistory).await().isFailure)
            assertNull(broker.pending); assertEquals(1, pages.size)
        } finally { broker.close(); upload.close() }
    }

    @Test fun idlePageIsBoundToItsConversationAndRetiresOnModelChangeOrRendererLoss() = onMain {
        val pages = mutableListOf<FakePage>()
        val broker = DuckAiWebsiteBroker(app, false, createPage = { _, _, _ -> FakePage().also(pages::add) }) { true }
        val host = mount(broker)
        try {
            val result = ask(broker, listOf(LumoMessage("user", "Question")))
            val firstPage = broker.page() as FakePage
            poll(broker); poll(broker); result.await().getOrThrow()
            val epoch = broker.pageEpoch
            broker.paused(host); assertFalse(firstPage.runningState); assertEquals(0, firstPage.closes)
            DuckAiSettings.setModel(app, "gpt-5.4-mini")
            broker.resumed(host)
            assertEquals(1, firstPage.closes); assertFalse(broker.started); assertTrue(broker.pageEpoch > epoch)
            val next = ask(broker, listOf(LumoMessage("user", "Fresh question")))
            val secondPage = broker.page() as FakePage
            val newEpoch = broker.pageEpoch
            broker.pageClosed(epoch); assertSame(secondPage, broker.page()) // Old callback cannot retire the replacement.
            broker.pageClosed(newEpoch)
            assertTrue(next.await().isFailure); assertEquals(1, secondPage.closes); assertFalse(broker.started)
            val final = ask(broker, listOf(LumoMessage("user", "Another fresh question")))
            val finalPage = broker.page() as FakePage
            poll(broker); poll(broker); final.await().getOrThrow()
            broker.detach(host); assertEquals(0, finalPage.closes)
            broker.close(); assertEquals(listOf(1, 1, 1), pages.map { it.closes })
        } finally { broker.close() }
    }

    @Test fun completedConversationParkingKeepsPhotoReceiptsUntilExplicitStop() = onMain {
        // The real CTS New chat choice parks the source through prepareAgentSwitch before
        // Compose detaches its pane. Testing detach alone misses an unconditional Stop here.
        val conversation = LumoConversation(app, null, null, provider = ChatProvider.DUCK)
        val broker = conversation.duckWebsite
        val host = mount(broker)
        val photo = LumoAttachment("Original selected area", listOf(LumoImage("synthetic-photo-bytes")))
        val original = listOf(
            LumoMessage("user", "HIDDEN INITIAL PROMPT", listOf(photo), displayText = null, id = "original-crop"),
            LumoMessage("assistant", "Visible Google answer"),
            LumoMessage("user", "Remember the codeword violet. Reply only VIOLET READY."))
        val file = java.io.File.createTempFile("duck-park-", ".jpg", app.cacheDir).also { it.writeBytes(byteArrayOf(1)) }
        val upload = DuckAiPhotoUpload(android.net.Uri.parse("content://synthetic/crop.jpg"), file, 16, 16)
        try {
            conversation.restore(original, "Genuine unsent draft")
            conversation.retainScreenSeed("original-crop")
            assertTrue(broker.approveScreenContinuation(conversation.historyMessages(), "original-crop") { true })
            val projected = withContext(broker.requests) { DuckAiWebsiteRequests.prepare(conversation.historyMessages()) }
            val first = async(start = CoroutineStart.UNDISPATCHED) { withContext(broker.requests) {
                DuckAiWebsiteRequests.request(projected, {}, {}, upload)
            } }
            requireNotNull(broker.pending).also { it.chooserConsumed = true; it.previewStamp = 16 to 16 }
            poll(broker, "VIOLET READY.", images = 1); poll(broker, "VIOLET READY.", images = 1)
            conversation.messages.add(LumoMessage("assistant", first.await().text))
            conversation.messages.add(LumoMessage("user", "What is our codeword and what question appears in the original image?"))
            val follow = ask(broker, conversation.historyMessages())
            assertTrue(requireNotNull(broker.pending).retainedModel)
            poll(broker, "Violet. What caught your eye?"); poll(broker, "Violet. What caught your eye?")
            conversation.messages.add(LumoMessage("assistant", follow.await().getOrThrow().text))
            val history = conversation.historyMessages()
            val shared = broker.sharedTranscript.toList()
            val epoch = broker.pageEpoch

            assertFalse(conversation.busy)
            val hold = conversation.holdAgentSwitch()
            val payload = conversation.prepareAgentSwitch(hold)
            conversation.releaseAgentSwitch(hold, resume = false)
            assertTrue(broker.started); assertEquals(epoch, broker.pageEpoch)
            assertEquals(history, conversation.historyMessages())
            assertEquals("Genuine unsent draft", payload.draft)
            assertEquals("Genuine unsent draft", conversation.draft)
            assertEquals(shared, broker.sharedTranscript); assertNull(broker.pending)
            broker.detach(host)
            mount(broker)
            assertTrue(broker.started); assertEquals(epoch, broker.pageEpoch)

            val question = "Write 40 numbered tips for clear technical writing. Give three sentences for each tip. End with WRITING COMPLETE."
            conversation.messages.add(LumoMessage("user", question))
            val last = ask(broker, conversation.historyMessages())
            requireNotNull(broker.pending).also {
                assertEquals(question, it.wire); assertTrue(it.retainedModel); assertFalse(it.reviewHistory)
                assertNull(it.photo); assertFalse(it.attachAttempted); assertFalse(it.sendAttempted)
            }
            poll(broker, "WRITING COMPLETE."); poll(broker, "WRITING COMPLETE.")
            assertEquals("WRITING COMPLETE.", last.await().getOrThrow().text)
            conversation.stop()
            assertFalse(broker.started); assertTrue(broker.pageEpoch > epoch)
            assertTrue(ask(broker, conversation.historyMessages()).await().isFailure)
            assertNull(broker.pending)
        } finally { conversation.close(); upload.close() }
    }

    @Test fun firstUseNeedsOneOwnedNativeSendAndAnActualNewUserAcknowledgement() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }; mount(broker)
        val updates = mutableListOf<String>()
        val result = ask(broker, listOf(LumoMessage("user", "Current synthetic question")), updates::add)
        try {
            val r = requireNotNull(broker.pending)
            assertFalse(r.sendAttempted)
            poll(broker, attempt = false); poll(broker, attempt = false)
            assertFalse(result.isCompleted); assertFalse(r.acknowledged)
            r.modelVerified = true; r.filled = true
            assertTrue(broker.beginSend(r)); assertFalse(broker.beginSend(r))
            poll(broker, users = 0); assertFalse(r.acknowledged)
            poll(broker); assertTrue(r.acknowledged); assertFalse(result.isCompleted)
            poll(broker); assertEquals("Synthetic website answer", result.await().getOrThrow().text)
            assertEquals(listOf("Synthetic website answer"), updates)
            broker.clearTransient(); assertFalse(broker.started)
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun importedHistoryWaitsForExactNativeReviewBeforeThePageStarts() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }; mount(broker)
        val result = ask(broker, history() + LumoMessage("user", "Current question"))
        try {
            val r = requireNotNull(broker.pending)
            assertTrue(r.reviewHistory); assertNull(r.wire); assertFalse(broker.started)
            broker.review(r, true)
            assertTrue(requireNotNull(r.wire).contains("Earlier synthetic question"))
            assertFalse(r.sendAttempted)
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun newChatSharesOnlyCurrentQuestionAndLaterLiveFollowupsNeedNoRepeatedReview() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }; mount(broker)
        val imported = history() + LumoMessage("user", "Current question")
        val first = ask(broker, imported)
        broker.review(requireNotNull(broker.pending), false)
        assertEquals("Current question", broker.pending?.wire)
        poll(broker); poll(broker)
        val reply = first.await().getOrThrow()
        assertEquals(listOf("Current question", reply.text), broker.sharedTranscript.map { it.text })
        val follow = ask(broker, imported + LumoMessage("assistant", reply.text) + LumoMessage("user", "Follow up"))
        try { assertFalse(requireNotNull(broker.pending).reviewHistory); assertTrue(requireNotNull(broker.pending).retainedModel); assertEquals("Follow up", broker.pending?.wire) }
        finally { broker.close(); follow.cancelAndJoin() }
    }

    @Test fun answerStyleUsesTheWireWithoutBreakingCanonicalFollowupReuse() = onMain {
        withContext(WebsiteFinalAnswerStyle(FunModePrompt.finalAnswerStyle(FunMode.JOHN_JOHN))) {
            val style = requireNotNull(currentCoroutineContext()[WebsiteFinalAnswerStyle]).text
            val broker = DuckAiWebsiteBroker(app, false) { true }; mount(broker)
            val firstQuestion = LumoMessage("user", "First visible question")
            val first = ask(broker, listOf(firstQuestion))
            try {
                assertEquals("First visible question\n\n$style", broker.pending?.wire)
                poll(broker); poll(broker)
                val reply = first.await().getOrThrow()
                val liveEpoch = broker.pageEpoch
                val followupQuestion = LumoMessage("user", "Follow up")
                val followupStyle = FunModePrompt.finalAnswerStyle(FunMode.MATT)
                val followup = async(context = WebsiteFinalAnswerStyle(followupStyle), start = CoroutineStart.UNDISPATCHED) {
                    runCatching { withContext(broker.requests) {
                        DuckAiWebsiteRequests.request(listOf(firstQuestion, LumoMessage("assistant", reply.text), followupQuestion), {}, {})
                    } }
                }
                try {
                    val pending = requireNotNull(broker.pending)
                    assertTrue(pending.retainedModel)
                    assertFalse(pending.reviewHistory)
                    assertEquals(liveEpoch, broker.pageEpoch)
                    assertEquals("First visible question", pending.history.first().text)
                    assertEquals("Follow up\n\n$followupStyle", pending.wire)
                    assertFalse(pending.wire.orEmpty().contains("pigeon analogy"))
                    assertEquals("First visible question", firstQuestion.text)
                    assertEquals("Follow up", followupQuestion.text)
                } finally { followup.cancelAndJoin() }
            } finally { broker.close(); first.cancelAndJoin() }
        }
    }

    @Test fun oversizedStyledCurrentIsRefusedBeforeReviewOrWireCreation() = onMain {
        withContext(WebsiteFinalAnswerStyle(FunModePrompt.finalAnswerStyle(FunMode.JOHN_JOHN))) {
            val broker = DuckAiWebsiteBroker(app, false) { true }; mount(broker)
            val result = ask(broker, history() + LumoMessage("user", "x".repeat(48_000)))
            val pending = broker.pending
            if (pending != null) broker.review(pending, false)
            val completed = result.isCompleted
            broker.clearTransient()
            assertTrue("The styled current message must fail its own website bound", completed)
            assertTrue(result.await().isFailure)
            assertNull(broker.pending)
            assertFalse(broker.started)
            broker.close()
        }
    }

    @Test fun selectingAnotherModelCreatesFreshPageAndRequiresExactContinueOrNewChat() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }; mount(broker)
        val question = LumoMessage("user", "Synthetic question")
        val first = ask(broker, listOf(question))
        poll(broker); poll(broker)
        val reply = first.await().getOrThrow()
        val epoch = broker.pageEpoch
        DuckAiSettings.setModel(app, "gpt-5.4-mini")
        val next = ask(broker, listOf(question, LumoMessage("assistant", reply.text), LumoMessage("user", "Follow up")))
        try {
            val request = requireNotNull(broker.pending)
            assertEquals("gpt-5.4-mini", request.model.id)
            assertFalse(request.retainedModel); assertTrue(request.reviewHistory)
            assertNull(request.wire); assertFalse(broker.started)
            assertTrue(broker.pageEpoch > epoch)
            broker.review(request, true)
            assertTrue(requireNotNull(request.wire).contains("Synthetic question"))
            assertFalse(request.sendAttempted)
        } finally { broker.close(); next.cancelAndJoin() }
    }

    @Test fun explicitContinueGrantIsExactCurrentOneUseAndRetiredByStop() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }
        broker.approveHistory(history()); mount(broker)
        val result = ask(broker, history() + LumoMessage("user", "Current question"))
        try {
            assertFalse(requireNotNull(broker.pending).reviewHistory)
            assertTrue(requireNotNull(broker.pending?.wire).contains("Earlier synthetic answer"))
            broker.clearTransient(); assertTrue(result.await().isFailure)
            val retry = ask(broker, history() + LumoMessage("user", "Current question"))
            try { assertTrue(requireNotNull(broker.pending).reviewHistory); assertNull(broker.pending?.wire) }
            finally { broker.clearTransient(); retry.cancelAndJoin() }
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun changedDestinationOrSnapshotCannotUseContinueAuthorization() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }; mount(broker)
        var current = true
        broker.approveHistory(history()) { current }; current = false
        val result = ask(broker, history() + LumoMessage("user", "Question"))
        try { assertTrue(requireNotNull(broker.pending).reviewHistory); assertNull(broker.pending?.wire) }
        finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun modelChangeAndOldDocumentCannotCompleteOrResendTheCurrentTurn() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }; mount(broker)
        val result = ask(broker, listOf(LumoMessage("user", "Question")))
        val old = requireNotNull(broker.pending)
        old.document = 123
        DuckAiSettings.setModel(app, "mistral-small-2603")
        broker.observed(old, 123, DuckAiWebsiteContract.Observation("READY", "Question", "new-assistant-message-0-2", "Wrong owner", "GPT-6 Luna", true, 0), probe())
        assertTrue(result.await().isFailure); assertFalse(old.sendAttempted)
        broker.close()
    }

    @Test fun acknowledgedBackgroundReadUsesOnlyItsCapturedLeaseAndNewHiddenSendFails() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }; val host = mount(broker)
        val result = ask(broker, listOf(LumoMessage("user", "Question")), permit = BackgroundResponsePermit { true })
        poll(broker, "Partial", false)
        broker.paused(host); assertTrue(broker.backgroundAllowed())
        poll(broker); poll(broker); assertTrue(result.await().isSuccess)
        val next = ask(broker, listOf(LumoMessage("user", "Hidden next")))
        assertTrue(next.await().isFailure); broker.close()
    }

    @Test fun unacknowledgedPauseAndExpiredLeaseRetireWithoutPublishingOrAutomaticRetry() = onMain {
        for (ack in listOf(false, true)) {
            var lease = true
            val broker = DuckAiWebsiteBroker(app, false) { true }; val host = mount(broker)
            val result = ask(broker, listOf(LumoMessage("user", "Question")), permit = BackgroundResponsePermit { lease })
            if (ack) poll(broker, "Partial", false)
            val old = requireNotNull(broker.pending)
            broker.paused(host)
            if (ack) { lease = false; broker.observed(old, 123, DuckAiWebsiteContract.Observation("READY", "Question", "new-assistant-message-0-2", "Late", "GPT-6 Luna", true, 0), probe()) }
            assertTrue(BackgroundResponseExit.reason(requireNotNull(result.await().exceptionOrNull())) != null)
            assertFalse(broker.started); broker.close()
        }
    }

    @Test fun unknownModelsAndHiddenOrUnsupportedInputAreRetainedWithoutAWebsiteSend() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }; mount(broker)
        for (history in listOf(listOf(LumoMessage("user", "Hidden", displayText = null)),
            listOf(LumoMessage("user", "Question", listOf(LumoAttachment("Private file", text = "Synthetic contents")))))) {
            assertTrue(ask(broker, history).await().isFailure); assertNull(broker.pending); assertFalse(broker.started)
        }
        app.getSharedPreferences("circle_custom", 0).edit().putString(DuckAiSettings.MODEL_KEY, "unknown-model").commit()
        assertTrue(ask(broker, listOf(LumoMessage("user", "Question"))).await().isFailure)
        assertNull(broker.pending); broker.close()
    }

    @Test fun nativeSubmissionIsOneUseAndCannotStartBeforeVerifiedForegroundPreparation() = onMain {
        val broker = DuckAiWebsiteBroker(app, false) { true }; val host = mount(broker)
        val result = ask(broker, listOf(LumoMessage("user", "Question")))
        val request = requireNotNull(broker.pending)
        try {
            assertFalse(broker.beginSend(request))
            request.modelVerified = true; assertFalse(broker.beginSend(request))
            request.filled = true; assertTrue(broker.beginSend(request)); assertFalse(broker.beginSend(request))
            broker.paused(host)
            assertTrue(result.await().isFailure)
            assertFalse(broker.beginSend(request)); assertFalse(broker.started)
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun passivePreloadCreatesNoDuckPageAndNeverBorrowsNativeSendAuthorization() {
        val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            assertNull(LumoSupport.prepareOnlinePreload(app, bitmap, ChatProvider.DUCK))
            assertFalse(bitmap.isRecycled)
        } finally { bitmap.recycle() }
    }
}
