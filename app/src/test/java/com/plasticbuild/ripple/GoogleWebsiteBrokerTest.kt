package com.plasticbuild.ripple

import android.graphics.Bitmap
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.Duration
import kotlin.coroutines.EmptyCoroutineContext

/** Actual broker/state and synthetic DOM observations; no WebView, website or private history. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GoogleWebsiteBrokerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ChatRoutingSettings.setLocalOnly(app, false)
        EngineSupport.setEnabled(app, "Google", true)
    }
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val parent = SupervisorJob()
        val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(10_000) {
            while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            work.await()
        } } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun CoroutineScope.ask(broker: GoogleWebsiteBroker, history: List<LumoMessage>, update: (String) -> Unit = {}, permit: BackgroundResponsePermit? = null) =
        async(context = permit ?: EmptyCoroutineContext, start = CoroutineStart.UNDISPATCHED) { runCatching { withContext(broker.requests) {
            GoogleWebsiteRequests.request(history, update) {}
        } } }
    private fun mount(broker: GoogleWebsiteBroker): Any = Any().also { broker.attach(it, true) }
    private fun observed(text: String = "Synthetic Google answer", complete: Boolean = true, response: Long = 2) =
        GoogleAiPage.Observation("ready", 100.0, text, complete, emptyList(), response = response)
    private fun acknowledge(broker: GoogleWebsiteBroker) {
        val state = broker.state
        val pending = requireNotNull(state.pending)
        state.rememberImageBaseline(observed("Old synthetic answer", response = 1))
        state.sent(pending, state.revision)
    }
    private fun poll(broker: GoogleWebsiteBroker, value: GoogleAiPage.Observation = observed()) {
        val state = broker.state; state.observeAnswer(value); broker.observed(state, value)
    }
    private fun imported() = listOf(LumoMessage("user", "Earlier public question"), LumoMessage("assistant", "Earlier public reply"))

    @Test fun explicitCurrentQuestionUsesActualAcknowledgementAndTwoOwnedCompletedObservations() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
        val updates = mutableListOf<String>()
        val result = ask(broker, listOf(LumoMessage("user", "Current public question")), updates::add)
        try {
            assertTrue(broker.started); assertFalse(requireNotNull(broker.pending).reviewHistory)
            poll(broker); poll(broker)
            assertFalse("No reply before actual Send acknowledgement", result.isCompleted)
            acknowledge(broker); poll(broker)
            assertFalse(result.isCompleted)
            poll(broker)
            assertEquals("Synthetic Google answer", result.await().getOrThrow().text)
            assertEquals(listOf("Synthetic Google answer"), updates)
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun retainedPageStopsObservationAfterEachReplyAndWakesForTheNextOwnedTurn() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
        assertFalse(broker.observationAllowed())
        val question = LumoMessage("user", "First public question")
        val first = ask(broker, listOf(question))
        try {
            val owner = broker.state
            val token = broker.browserToken()
            assertTrue(broker.observationAllowed())
            acknowledge(broker); poll(broker)
            assertTrue("The answer still needs its second stable read", broker.observationAllowed())
            poll(broker)
            val reply = first.await().getOrThrow()
            assertTrue(broker.started)
            assertFalse(broker.observationAllowed())
            val followup = ask(broker, listOf(question, LumoMessage("assistant", reply.text), LumoMessage("user", "Follow up")))
            try {
                assertSame(owner, broker.state)
                assertEquals(token, broker.browserToken())
                assertTrue(broker.observationAllowed())
                val accepted = requireNotNull(owner.pending)
                assertEquals("Follow up", accepted.text)
                owner.rememberImageBaseline(observed())
                owner.sent(accepted, owner.revision)
                val next = observed("Second public answer", response = 3)
                poll(broker, next); poll(broker, next)
                assertEquals(next.answer, followup.await().getOrThrow().text)
                assertFalse(broker.observationAllowed())
            } finally { followup.cancelAndJoin() }
        } finally { broker.close(); first.cancelAndJoin() }
    }

    @Test fun importedHistoryWaitsForExactReviewBeforeAnyPageOrComposerIsStarted() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
        val history = imported() + LumoMessage("user", "Current public question")
        val result = ask(broker, history)
        try {
            val request = requireNotNull(broker.pending)
            assertTrue(request.reviewHistory); assertFalse(request.submitted)
            assertFalse(broker.observationAllowed())
            assertFalse(broker.started); assertNull(broker.state.pending)
            assertEquals(history.map { it.displayText }, request.history.map { it.displayText })
            broker.review(request, true)
            assertTrue(request.submitted)
            assertTrue(requireNotNull(broker.state.pending).text.contains("Earlier public question"))
            acknowledge(broker); poll(broker); poll(broker)
            assertTrue(result.await().isSuccess)
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun explicitNewChatSendsOnlyCurrentQuestionThenKeepsTheConsentedLiveContext() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
        val history = imported() + LumoMessage("user", "New question")
        val first = ask(broker, history)
        val request = requireNotNull(broker.pending)
        broker.review(request, false)
        assertEquals("New question", broker.state.pending?.text)
        assertTrue(broker.state.pending?.history.isNullOrEmpty())
        acknowledge(broker); poll(broker); poll(broker)
        val reply = first.await().getOrThrow()
        assertEquals(listOf("New question", reply.text), broker.sharedTranscript.map { it.text })
        assertFalse(broker.sharedTranscript.any { it.text.contains("Earlier public") })
        val followup = ask(broker, history + LumoMessage("assistant", reply.text) + LumoMessage("user", "Follow up"))
        try {
            assertFalse(requireNotNull(broker.pending).reviewHistory)
            assertEquals("Follow up", broker.state.pending?.text)
            assertTrue(broker.state.pending?.history.isNullOrEmpty())
        } finally { broker.close(); followup.cancelAndJoin() }
    }

    @Test fun answerStyleIsSentAndReviewedWithoutBreakingCanonicalFollowupReuse() = onMain {
        withContext(WebsiteFinalAnswerStyle(FunModePrompt.finalAnswerStyle(FunMode.JOHN_JOHN))) {
            val style = requireNotNull(currentCoroutineContext()[WebsiteFinalAnswerStyle]).text
            val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
            val firstQuestion = LumoMessage("user", "First visible question")
            val first = ask(broker, listOf(firstQuestion))
            try {
                assertEquals("First visible question\n\n$style", broker.state.pending?.text)
                assertEquals("First visible question\n\n$style", broker.pending?.history?.last()?.text)
                acknowledge(broker); poll(broker); poll(broker)
                val reply = first.await().getOrThrow()
                val livePage = broker.state
                val followupQuestion = LumoMessage("user", "Follow up")
                val followupStyle = FunModePrompt.finalAnswerStyle(FunMode.MATT)
                val followup = async(context = WebsiteFinalAnswerStyle(followupStyle), start = CoroutineStart.UNDISPATCHED) {
                    runCatching { withContext(broker.requests) {
                        GoogleWebsiteRequests.request(listOf(firstQuestion, LumoMessage("assistant", reply.text), followupQuestion), {}, {})
                    } }
                }
                try {
                    val pending = requireNotNull(broker.pending)
                    assertFalse(pending.reviewHistory)
                    assertSame(livePage, broker.state)
                    assertEquals("First visible question", pending.history.first().text)
                    assertEquals("Follow up\n\n$followupStyle", broker.state.pending?.text)
                    assertFalse(broker.state.pending?.text.orEmpty().contains("pigeon analogy"))
                    assertEquals("First visible question", firstQuestion.text)
                    assertEquals("Follow up", followupQuestion.text)
                } finally { followup.cancelAndJoin() }
            } finally { broker.close(); first.cancelAndJoin() }
        }
    }

    @Test fun affirmativeContinueGrantIsExactSingleUseAndSurvivesFirstHostAttachment() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }
        val history = imported()
        broker.approveHistory(history)
        mount(broker)
        val result = ask(broker, history + LumoMessage("user", "Current question"))
        try {
            assertFalse(requireNotNull(broker.pending).reviewHistory)
            assertTrue(requireNotNull(broker.state.pending).text.contains("Earlier public reply"))
            broker.clearTransient(); assertTrue(result.await().isFailure)
            val afterStop = ask(broker, history + LumoMessage("user", "Current question"))
            try { assertTrue(requireNotNull(broker.pending).reviewHistory); assertNull(broker.state.pending) }
            finally { broker.clearTransient(); afterStop.cancelAndJoin() }
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun changedHistoryOrRevokedDestinationCannotUseTheContinueGrant() = onMain {
        for (changed in listOf(true, false)) {
            val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
            var current = true
            val original = imported()
            broker.approveHistory(original) { current }
            if (!changed) current = false
            val history = if (changed) listOf(original.first().copy(text = "Changed", displayText = "Changed"), original.last()) else original
            val result = ask(broker, history + LumoMessage("user", "Current question"))
            try { assertTrue(requireNotNull(broker.pending).reviewHistory); assertFalse(broker.started) }
            finally { broker.close(); result.cancelAndJoin() }
        }
    }

    @Test fun overBudgetHistoryKeepsNewChatAvailableAndNeverTruncatesAnApprovedSeed() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
        val history = listOf(LumoMessage("user", "x".repeat(2001)), LumoMessage("assistant", "Reply"), LumoMessage("user", "Current question"))
        val result = ask(broker, history)
        try {
            val request = requireNotNull(broker.pending)
            assertNotNull(request.historyError); assertFalse(broker.started)
            assertEquals(2001, request.history.first().text.length)
            broker.review(request, false)
            assertEquals("Current question", broker.state.pending?.text)
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun hostPausePreservesCallbackPartialAsTypedExitAndOldOwnerCannotCompleteNewRequest() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; val mount = mount(broker)
        val updates = mutableListOf<String>()
        val result = ask(broker, listOf(LumoMessage("user", "Question")), updates::add)
        acknowledge(broker)
        val oldState = broker.state
        poll(broker, observed("Partial public answer", complete = false))
        broker.paused(mount)
        assertTrue(BackgroundResponseExit.reason(requireNotNull(result.await().exceptionOrNull())) != null)
        assertEquals(listOf("Partial public answer"), updates)
        broker.resumed(mount)
        val next = ask(broker, listOf(LumoMessage("user", "New question")))
        try { broker.observed(oldState, observed()); assertFalse(next.isCompleted); assertNotSame(oldState, broker.state) }
        finally { broker.close(); next.cancelAndJoin() }
    }

    @Test fun photoReplyWaitsForItsOwnedLookupThenDetachesAndRetiresOnlyNewUnpublishedPixels() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
        val question = LumoMessage("user", "Show me a lion")
        val result = ask(broker, listOf(question))
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            acknowledge(broker); poll(broker); poll(broker)
            assertFalse(result.isCompleted)
            assertTrue(broker.observationAllowed())
            val photo = requireNotNull(broker.state.photoWork)
            val attachment = LumoAttachment("Google photo", listOf(LumoImage("synthetic-unused", bitmap)))
            assertTrue(broker.state.publishGooglePhotos(photo, attachment)); broker.state.finishGooglePhotoWork(photo)
            poll(broker); poll(broker)
            val reply = result.await().getOrThrow()
            assertSame(attachment, reply.attachments.single())
            assertTrue(broker.state.googlePhotoCards.isEmpty())
            val followup = ask(broker, listOf(question, LumoMessage("assistant", reply.text, reply.attachments), LumoMessage("user", "Alternatives please")))
            assertFalse(requireNotNull(broker.pending).reviewHistory)
            assertEquals("Alternatives please", broker.state.pending?.text)
            broker.clearTransient(); followup.cancelAndJoin()
            reply.discard(); reply.discard(); assertTrue(bitmap.isRecycled)
        } finally { broker.close(); result.cancelAndJoin(); if (!bitmap.isRecycled) bitmap.recycle() }
    }

    @Test fun publishedReplyPixelsAreNotRecycledBySubsequentBrokerRetirement() {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val reply = GoogleWebsiteReply("Answer", listOf(LumoAttachment("Google photo", listOf(LumoImage("synthetic", bitmap)))))
        try { reply.markPublished(); reply.discard(); assertFalse(bitmap.isRecycled) }
        finally { bitmap.recycle() }
    }

    @Test fun unsupportedAttachmentsAndHiddenContextFailBeforeAnyWebsiteRequestExists() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
        for (history in listOf(listOf(LumoMessage("user", "Question", listOf(LumoAttachment("private.txt", text = "Private fixture")))),
            listOf(LumoMessage("assistant", "Hidden", displayText = null), LumoMessage("user", "Question")),
            listOf(LumoMessage("assistant", "Summary", id = "summary-fixture"), LumoMessage("user", "Question")))) {
            assertTrue(ask(broker, history).await().isFailure); assertNull(broker.pending); assertFalse(broker.started)
        }
        broker.close()
    }

    @Test fun capturedBackgroundPermitContinuesOnlyAnAlreadyAcknowledgedReadAndNeverANewSend() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; val mount = mount(broker)
        val result = ask(broker, listOf(LumoMessage("user", "Question")), permit = BackgroundResponsePermit { true })
        acknowledge(broker)
        val owner = broker.state
        poll(broker, observed("Partial", complete = false))
        broker.paused(mount)
        assertTrue(broker.backgroundAllowed()); assertSame(owner, broker.state); assertFalse(result.isCompleted)
        assertTrue(broker.observationAllowed())
        poll(broker); poll(broker)
        assertEquals("Synthetic Google answer", result.await().getOrThrow().text)
        assertFalse(broker.observationAllowed())
        val next = ask(broker, listOf(LumoMessage("user", "A new hidden question")))
        assertTrue(next.await().isFailure); assertNull(broker.pending)
        broker.close()
    }

    @Test fun backgroundPermitCannotStartAnUnacknowledgedSendAndExpiryCannotBeRevived() = onMain {
        for (acknowledged in listOf(false, true)) {
            var lease = true
            val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; val mount = mount(broker)
            val result = ask(broker, listOf(LumoMessage("user", "Question")), permit = BackgroundResponsePermit { lease })
            if (acknowledged) acknowledge(broker)
            val old = broker.state
            broker.paused(mount)
            if (acknowledged) {
                assertTrue(broker.backgroundAllowed())
                lease = false
                broker.observed(old, observed("Partial", complete = false))
            }
            assertTrue(BackgroundResponseExit.reason(requireNotNull(result.await().exceptionOrNull())) != null)
            broker.resumed(mount)
            assertFalse(broker.backgroundAllowed()); assertNotSame(old, broker.state)
            broker.close()
        }
    }

    @Test fun referencePhotoCardsKeepTheirVisibleContextWithoutBecomingGoogleUploads() = runBlocking {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val jpeg = java.io.ByteArrayOutputStream().use { bytes ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, bytes)
            android.util.Base64.encodeToString(bytes.toByteArray(), android.util.Base64.NO_WRAP)
        }
        bitmap.recycle()
        val card = VisualAppearanceCard.attachment(VisualAppearanceLookup.Report("lion", listOf(
            VisualAppearanceLookup.SourceResult(OnlineSource.BRAVE, "https://search.brave.com/images?q=lion",
                "Lion resting in grass", "https://photos.example.com/lion", "https://photos.example.com/lion.jpg",
                jpeg, "Thumbnail fetched from this source result", true))))
        try {
            val original = LumoMessage("assistant", "Image results for a lion", listOf(card))
            val next = LumoMessage("user", "Tell me about lions")
            val visible = GoogleWebsiteContract.visible(listOf(original, next))
            assertTrue(visible.first().attachments.isEmpty())
            assertTrue(visible.first().text.contains("Lion resting in grass"))
            assertTrue(visible.first().text.contains("https://photos.example.com/lion"))
            assertFalse(visible.first().text.contains(VisualAppearanceCard.PREFIX))
            assertSame(card, original.attachments.single())
            assertFalse(card.images.single().preview!!.isRecycled)
            assertTrue(runCatching { GoogleWebsiteContract.input(listOf(original.copy(role = "user"), next)) }.isFailure)
            assertTrue(runCatching { GoogleWebsiteContract.visible(listOf(original.copy(attachments = listOf(card.copy(text = VisualAppearanceCard.PREFIX + "{}"))), next)) }.isFailure)
        } finally { card.discard() }
    }

    @Test fun ownedReferenceCardFollowupReusesTheLiveGooglePageWithoutClaimingCaptionsWereShared() = onMain {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val jpeg = java.io.ByteArrayOutputStream().use { bytes ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, bytes)
            android.util.Base64.encodeToString(bytes.toByteArray(), android.util.Base64.NO_WRAP)
        }
        bitmap.recycle()
        val card = VisualAppearanceCard.attachment(VisualAppearanceLookup.Report("lion", listOf(
            VisualAppearanceLookup.SourceResult(OnlineSource.GOOGLE, "https://www.google.com/search?tbm=isch&q=lion",
                "Lion resting in grass", "https://photos.example.com/lion", "https://photos.example.com/lion.jpg",
                jpeg, "Thumbnail fetched from this source result", true))))
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
        val question = LumoMessage("user", "Show me a lion")
        val response = ask(broker, listOf(question))
        try {
            acknowledge(broker); poll(broker); poll(broker)
            val work = requireNotNull(broker.state.photoWork)
            assertTrue(broker.state.publishGooglePhotos(work, card)); broker.state.finishGooglePhotoWork(work)
            poll(broker); poll(broker)
            val reply = response.await().getOrThrow()
            assertSame(card, reply.attachments.single())
            assertEquals(reply.text, broker.sharedTranscript.last().text)
            assertFalse(broker.sharedTranscript.last().text.contains("Reference photos for"))
            val livePage = broker.state
            val followup = ask(broker, listOf(question, LumoMessage("assistant", reply.text, reply.attachments),
                LumoMessage("user", "Compare lions and tigers")))
            try {
                assertFalse(requireNotNull(broker.pending).reviewHistory)
                assertSame(livePage, broker.state)
                assertEquals("Compare lions and tigers", broker.state.pending?.text)
                assertFalse(card.images.single().preview!!.isRecycled)
            } finally { broker.clearTransient(); followup.cancelAndJoin() }
        } finally { broker.close(); response.cancelAndJoin(); card.discard() }
    }

    @Test fun unknownRestoredAssistantPhotosAreNotExportedOrTreatedAsLiveGoogleOutput() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }; mount(broker)
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            val photo = LumoAttachment("Restored photo", listOf(LumoImage("synthetic", bitmap)))
            val result = ask(broker, listOf(LumoMessage("assistant", "Earlier reply", listOf(photo)), LumoMessage("user", "Follow up")))
            assertTrue(result.await().isFailure); assertNull(broker.pending); assertFalse(broker.started)
            assertFalse(bitmap.isRecycled)
        } finally { broker.close(); bitmap.recycle() }
    }
}
