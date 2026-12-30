package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.TimeoutCancellationException

/** Protocol-state fixtures; no browser, HTTP, model or native runtime is launched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GoogleAiIntentQueueTest {
    private fun result(state: String) = """{"state":"$state","document":12345}"""
    private fun click(state: GoogleAiSearchState, value: GoogleAiSearchState.Pending = state.pending!!) {
        val fill = state.beginDomAttempt(value, state.revision, false)!!
        state.domResult(value, state.revision, 12345.0, result("filled"), fill)
        val submit = state.beginDomAttempt(value, state.revision, true)!!
        state.domResult(value, state.revision, 12345.0, result("sent"), submit)
    }
    @Test fun localOnlyFromTheStartExposesManualReviewWithoutAutomaticDelivery() {
        val state = GoogleAiSearchState()
        state.updateDispatchPolicy("local only", true, false)
        state.responding = true
        state.editDraft("Review before sending")
        assertTrue(state.send())
        assertTrue(state.queueHeld)
        state.responding = false
        assertFalse(state.dispatchQueued())
        assertNull(state.pending)
        state.resumeQueued()
        assertEquals("Review before sending", state.pending!!.text)
        assertFalse(state.queueHeld)
    }

    @Test fun pastedWindowsLinesAreSentWithTheirTabsAndLineBreaksIntact() {
        val state=GoogleAiSearchState()
        state.editDraft("Row\tValue\r\nApple\t42\rPear\t8")
        assertTrue(state.send())
        assertEquals("Row\tValue\nApple\t42\nPear\t8",state.pending!!.text)
        state.editDraft("second\r\nline")
        assertTrue(state.send())
        assertEquals("second\nline",state.queuedMessages.single().text)
        assertEquals("",state.draft)
        state.editDraft("keep\u0000this")
        assertFalse(state.send())
        assertEquals("keep\u0000this",state.draft)
    }

    @Test fun recallIsExactAndNeverOverwritesNewerTextOrSendsIt() {
        val state=GoogleAiSearchState()
        state.draft="Current"; assertTrue(state.send())
        val turn=state.pending
        state.draft="first"; assertTrue(state.send())
        val old=state.queuedMessages.toList()
        state.draft="second"; assertTrue(state.send())
        assertFalse(state.recallQueue(old))
        val current=state.queuedMessages.toList()
        state.editDraft("keep this draft")
        state.editDraft("x".repeat(16_001))
        assertEquals("keep this draft",state.draft)
        assertNotNull(state.draftNotice)
        assertFalse(state.recallQueue(current))
        assertEquals(current,state.queuedMessages.toList())
        assertEquals("keep this draft",state.draft)
        state.editDraft("")
        val hold=state.holdForSwitch()
        assertFalse(state.recallQueue(current))
        state.releaseSwitch(hold,true)
        assertTrue(state.recallQueue(current))
        assertSame(turn,state.pending)
        assertEquals("first\n\nsecond",state.draft)
        assertNull(state.draftNotice)
        assertTrue(state.queuedMessages.isEmpty())
        click(state)
        state.answer("Earlier response", true)
        assertFalse(state.dispatchQueued())
        assertEquals("first\n\nsecond",state.draft)
    }

    @Test fun recallCannotDuplicateAnAcceptedOrInterruptedBatch() {
        val state=GoogleAiSearchState()
        state.draft="Question"; assertTrue(state.send())
        state.draft="Queued"; assertTrue(state.send())
        val accepted=state.queuedMessages.toList()
        click(state)
        state.answer("Answer",true)
        assertTrue(state.dispatchQueued())
        assertFalse(state.canRecallQueue)
        assertFalse(state.recallQueue(accepted))
        state.cancelPending()
        assertFalse(state.recallQueue(accepted))
        assertEquals("",state.draft)
        assertEquals(accepted,state.interruptedContext!!.parts)
    }

    @Test fun acceptedSendRequiresChoiceBeforeAcknowledgementAndTransfersExactIntentOnce() {
        val state = GoogleAiSearchState(); state.draft = "First follow-up"; assertTrue(state.send())
        val value = state.pending!!; assertTrue(state.hasExplicitFollowupIntent); assertFalse(state.hasFollowup)
        val hold = state.holdForSwitch(); assertFalse(state.mayDispatch(value, state.revision))
        val payload = state.snapshotForSwitch(hold)
        assertEquals("First follow-up", payload.history.single().text)
        assertEquals(value.intentId, payload.history.single().queuedParts.single().id)
        assertTrue(state.finishSwitch(hold, payload)); assertFalse(state.finishSwitch(hold, payload))
        state.sent(value, state.revision); assertTrue(state.contextMessages().isEmpty())
    }
    @Test fun fillReceiptDuringChoiceCannotLaunchClickAndCancelCanResumeSameIntent() {
        val state = GoogleAiSearchState(); state.draft = "Question"; state.send()
        val value = state.pending!!; val fill = state.beginDomAttempt(value, state.revision, false)!!
        val hold = state.holdForSwitch()
        state.domResult(value, state.revision, 12345.0, result("filled"), fill)
        assertNull(state.switchBlockedReason(hold)); assertNull(state.beginDomAttempt(value, state.revision, true))
        state.releaseSwitch(hold, true); assertNotNull(state.beginDomAttempt(value, state.revision, true))
    }
    @Test fun cancelledClickIsUncertainAndCannotResetTransferOrAutomaticallyRetry() {
        val state = GoogleAiSearchState(); state.draft = "Question"; state.send()
        val value = state.pending!!; value.document = 12345.0
        val attempt = state.beginDomAttempt(value, state.revision, true)!!
        state.cancelPending(); val hold = state.holdForSwitch()
        assertEquals(GoogleAiSearchState.Delivery.UNKNOWN, value.delivery)
        assertNotNull(state.switchBlockedReason(hold)); assertFalse(state.reset())
        assertTrue(runCatching { state.snapshotForSwitch(hold) }.exceptionOrNull() is IOException)
        state.releaseSwitch(hold, true); state.resumeContext(); assertNull(state.pending)
        state.domResult(value, state.revision, 12345.0, result("sent"), attempt)
        state.domResult(value, state.revision, 12345.0, result("sent"), attempt)
        assertEquals(listOf(value.intentId), state.contextMessages().map { it.id })
    }
    @Test fun malformedLateReceiptCannotDowngradeUnknownToSafeRetry() {
        val state = GoogleAiSearchState(); state.draft = "Question"; state.send()
        val value = state.pending!!; value.document = 12345.0
        val attempt = state.beginDomAttempt(value, state.revision, true)!!
        state.cancelPending(); state.domResult(value, state.revision, 12345.0, "null", attempt)
        assertEquals(GoogleAiSearchState.Delivery.UNKNOWN, value.delivery)
        state.resumeContext(); assertNull(state.pending); assertNotNull(state.interruptedContext)
    }
    @Test fun oldFillReceiptCannotAlterNewerSubmitAttemptForSameAcceptedIntent() {
        val state = GoogleAiSearchState(); state.draft = "Question"; state.send()
        val value = state.pending!!; val old = state.beginDomAttempt(value, state.revision, false)!!
        state.cancelPending(); state.resumeContext()
        val fill = state.beginDomAttempt(value, state.revision, false)!!
        state.domResult(value, state.revision, 12345.0, result("filled"), fill)
        val submit = state.beginDomAttempt(value, state.revision, true)!!
        state.domResult(value, state.revision, 12345.0, result("filled"), old)
        assertEquals(GoogleAiSearchState.Delivery.SUBMITTING, value.delivery)
        assertNull(state.beginDomAttempt(value, state.revision, true))
        state.domResult(value, state.revision, 12345.0, result("sent"), submit)
        assertEquals(1, state.contextMessages().size)
    }
    @Test fun twoFollowupsWaitForOriginalAnswerThenUseOneExactBatchWithoutAnotherSeed() {
        val state = GoogleAiSearchState(); state.initialPrompt("Original selection")
        assertFalse(state.hasExplicitFollowupIntent)
        state.draft = "Question one"; assertTrue(state.send())
        state.draft = "Question two"; assertTrue(state.send()); val parts = state.queuedMessages.toList()
        assertTrue(state.hasExplicitFollowupIntent); assertFalse(state.dispatchQueued())
        click(state); assertTrue(state.awaitingAnswer); assertFalse(state.dispatchQueued())
        state.answer("Original answer", true); assertTrue(state.dispatchQueued())
        val batch = state.pending!!; assertEquals(parts, batch.parts)
        assertEquals("Question one\n\nQuestion two", batch.text)
        click(state, batch); state.answer("Follow-up answer", true)
        assertTrue(state.queuedMessages.isEmpty()); assertFalse(state.dispatchQueued())
        assertEquals(parts, state.contextMessages().single { it.role == "user" }.queuedParts)
        state.initialPrompt("Original selection"); assertNull(state.pending)
    }
    @Test fun holdWhileReplyFinishesPreventsDispatchUntilCancelAndKeepsAcceptedIds() {
        val state = GoogleAiSearchState(); state.initialPrompt("Seed"); click(state)
        state.draft = "Queued follow-up"; state.send(); val ids = state.queuedMessages.map { it.id }
        val hold = state.holdForSwitch(); state.answer("Seed answer", true)
        assertFalse(state.dispatchQueued()); assertEquals(ids, state.queuedMessages.map { it.id })
        val payload = state.snapshotForSwitch(hold)
        assertEquals("Queued follow-up", payload.history.last().text)
        assertEquals("Seed answer", payload.history.first().text)
        state.releaseSwitch(hold, true); assertTrue(state.dispatchQueued())
    }
    @Test fun newChatParkingKeepsQueueAndGenuineDraftWithoutDispatch() {
        val state = GoogleAiSearchState(); state.initialPrompt("Seed"); click(state)
        state.draft = "Queued"; state.send(); state.draft = "Unsent editor"
        val hold = state.holdForSwitch(); state.releaseSwitch(hold, false); state.answer("Seed answer", true)
        assertFalse(state.dispatchQueued()); assertEquals("Queued", state.queuedMessages.single().text)
        assertEquals("Unsent editor", state.draft); assertFalse(state.reset())
        state.resumeQueued(); assertEquals("Queued", state.pending!!.text); assertEquals("Unsent editor", state.draft)
    }
    @Test fun privacyDriftAndFailureHoldEveryQueuedPartForCurrentExplicitReview() {
        val state = GoogleAiSearchState(); state.updateDispatchPolicy("old", true, true)
        state.responding = true; state.draft = "Queued one"; state.send(); val part = state.queuedMessages.single()
        state.updateDispatchPolicy("new", true, false); state.responding = false
        assertTrue(state.queueHeld); assertFalse(state.dispatchQueued()); assertEquals(part, state.queuedMessages.single())
        state.resumeQueued(); val batch = state.pending!!; state.failed(batch, state.revision, "Synthetic failure")
        assertEquals(part, state.queuedMessages.single()); assertNotNull(state.interruptedContext)
        assertFalse(state.dispatchQueued()); assertFalse(state.reset())
    }
    @Test fun pendingPlusLaterQueueTransfersAllPartsOnceAndLeavesDraftSeparate() {
        val state = GoogleAiSearchState(); state.draft = "Accepted pending"; state.send(); val first = state.pending!!.intentId
        state.draft = "Accepted queued"; state.send(); val second = state.queuedMessages.single().id
        state.draft = "Unsent draft"; val hold = state.holdForSwitch(); val payload = state.snapshotForSwitch(hold)
        assertEquals(listOf(first, second), payload.history.last().queuedParts.map { it.id })
        assertEquals("Accepted pending\n\nAccepted queued", payload.history.last().text)
        assertEquals("Unsent draft", payload.draft); assertFalse(payload.history.last().text.contains(payload.draft))
        assertTrue(state.finishSwitch(hold, payload)); assertTrue(state.queuedMessages.isEmpty()); assertNull(state.pending)
    }
    @Test fun fullGoogleLimitRefusalsHappenBeforeSourceAcceptanceWithoutTruncation() {
        val state = GoogleAiSearchState(); var accepted = 0
        val requests = listOf(listOf(LumoMessage("user", "x".repeat(2001))),
            List(13) { LumoMessage(if (it % 2 == 0) "user" else "assistant", "part") },
            listOf(LumoMessage("user", "contains\u0001control")))
        requests.forEach { history ->
            assertFalse(state.continueWith(history, acceptIntent = { accepted++; true })); assertNull(state.pending)
            assertNotNull(state.error)
        }
        assertEquals(0, accepted)
        val original = listOf(LumoMessage("user", "Earlier"), LumoMessage("assistant", "Answer"), LumoMessage("user", "Latest"))
        assertEquals(original.map { it.text }, GoogleAiPage.context(original).map { it.text })
    }
    @Test fun queueOverflowKeepsUnacceptedDraftAndEveryEarlierAcceptedPart() {
        val state = GoogleAiSearchState(); state.responding = true
        state.draft = "Kept"; assertTrue(state.send()); val part = state.queuedMessages.single()
        state.draft = "x".repeat(8192); assertFalse(state.send())
        assertEquals("x".repeat(8192), state.draft); assertEquals(listOf(part), state.queuedMessages.toList())
    }
    @Test fun nativeGoogleNativeContinuationKeepsQueuedPartIdsAndOriginalSeedExactlyOnce() {
        val parts = listOf(QueuedChatMessage(text = "Question A"), QueuedChatMessage(text = "Question B"))
        val seed = LumoMessage("user", "Original selected words", selectedTextReference = true)
        val history = ScreenChatContinuation.withQueued(listOf(seed, LumoMessage("assistant", "Original answer")), parts)
        val state = GoogleAiSearchState(); assertTrue(state.continueWith(history, "Kept editor"))
        assertEquals(parts, state.pending!!.parts); click(state)
        val hold = state.holdForSwitch(); val payload = state.snapshotForSwitch(hold)
        assertFalse(payload.history.any { it.id == seed.id }); assertEquals(parts, payload.history.last().queuedParts)
        val restored = ScreenChatContinuation.prepare(listOf(seed) + payload.history)
        assertEquals(1, restored.count { it.id == seed.id }); assertEquals(2, restored.count { it.role == "user" })
        assertEquals("Kept editor", payload.draft)
    }
    @Test fun acknowledgementNeverErasesEditorTextTypedAfterAcceptedSend() {
        val state = GoogleAiSearchState(); state.draft = "Accepted question"; assertTrue(state.send())
        state.draft = "New unsent editor text"; click(state)
        assertEquals("New unsent editor text", state.draft)
        assertEquals("Accepted question", state.contextMessages().single().text)
    }
    @Test fun aFillResultCannotAcknowledgeOrRearmAnAttemptThatMayHaveClicked() {
        val state = GoogleAiSearchState(); state.draft = "Question"; state.send()
        val value = state.pending!!; value.document = 12345.0
        val attempt = state.beginDomAttempt(value, state.revision, true)!!
        assertFalse(state.domResult(value, state.revision, 12345.0, result("filled"), attempt))
        assertEquals(GoogleAiSearchState.Delivery.UNKNOWN, value.delivery)
        assertNull(state.pending); state.resumeContext(); assertNull(state.pending)
        assertTrue(state.contextMessages().isEmpty())
    }
    @Test fun lostSubmitCallbackIsBoundedHeldAndLateExactReceiptSettlesOnlyOnce() = runBlocking {
        val state = GoogleAiSearchState(); state.draft = "Accepted question"; state.send()
        val value = state.pending!!; value.document = 12345.0
        val attempt = state.beginDomAttempt(value, state.revision, true)!!
        var callback: ((String?) -> Unit)? = null
        val failure = runCatching {
            awaitGoogleScript(timeoutMillis = 20, receipt = { raw -> state.domResult(value, state.revision, 12345.0, raw, attempt) }) {
                callback = it // Fake WebView deliberately loses the acknowledgement until after its bounded wait.
            }
        }.exceptionOrNull()
        assertTrue(failure is TimeoutCancellationException)
        state.interruptDomAttempt(value, state.revision, attempt)
        assertEquals(GoogleAiSearchState.Delivery.UNKNOWN, value.delivery)
        assertSame(value, state.interruptedContext); assertFalse(state.dispatchQueued())
        state.resumeContext(); assertNull(state.pending)
        callback!!(result("sent")); callback!!(result("sent"))
        assertEquals(listOf(value.intentId), state.contextMessages().map { it.id })
        assertNull(state.interruptedContext); assertTrue(state.awaitingAnswer)
    }
    @Test fun synchronousEvaluatorFailureAndMissingFillReceiptKeepSafeIntentForExplicitReview() = runBlocking {
        val state = GoogleAiSearchState(); state.draft = "Accepted question"; state.send()
        val value = state.pending!!; val fill = state.beginDomAttempt(value, state.revision, false)!!
        val failure = runCatching { awaitGoogleScript { throw IllegalStateException("Fake WebView unavailable") } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        state.interruptDomAttempt(value, state.revision, fill)
        assertEquals(GoogleAiSearchState.Delivery.ACCEPTED, value.delivery)
        assertSame(value, state.interruptedContext); assertNull(state.pending)
        assertFalse(state.dispatchQueued()); state.resumeContext()
        assertSame(value, state.pending); assertEquals(value.intentId, state.pending!!.intentId)
    }
    @Test fun lostInitialClickReceiptHoldsAcceptedQueueUntilMatchingLateAcknowledgement() {
        val state = GoogleAiSearchState(); state.initialPrompt("Original selection")
        state.draft = "Accepted follow-up"; assertTrue(state.send()); val part = state.queuedMessages.single()
        val seed = state.pending!!; seed.document = 12345.0
        val attempt = state.beginDomAttempt(seed, state.revision, true)!!
        state.interruptDomAttempt(seed, state.revision, attempt)
        assertEquals(GoogleAiSearchState.Delivery.UNKNOWN, seed.delivery)
        val hold = state.holdForSwitch(); assertNotNull(state.switchBlockedReason(hold))
        state.releaseSwitch(hold, true); state.resumeQueued(); assertNull(state.pending)
        assertEquals(listOf(part), state.queuedMessages.toList())
        assertTrue(state.domResult(seed, state.revision, 12345.0, result("sent"), attempt))
        state.answer("Seed answer", true); assertFalse(state.dispatchQueued())
        state.resumeQueued(); assertEquals(listOf(part), state.pending!!.parts)
    }
    @Test fun identicalReadyAnswersCannotResetAcknowledgedResponseDeadlineOrDrainQueue() {
        val state = GoogleAiSearchState(); state.lastAnswer = "Same answer"
        state.draft = "Question"; state.send(); val value = state.pending!!
        state.sent(value, state.revision, now = 1_000L)
        state.draft = "Queued next"; state.send(); val queued = state.queuedMessages.single()
        repeat(10) { tick -> state.answer("Same answer", true); state.checkResponseDeadline(1_000L + tick * 4_000L) }
        assertTrue(state.awaitingAnswer); assertFalse(state.dispatchQueued())
        state.checkResponseDeadline(46_000L)
        assertFalse(state.awaitingAnswer); assertTrue(state.queueHeld); assertNotNull(state.error)
        assertEquals(listOf(queued), state.queuedMessages.toList()); assertFalse(state.dispatchQueued())
        assertEquals(listOf("Question"), state.contextMessages().map { it.text })
        state.resumeQueued(); assertEquals(listOf(queued), state.pending!!.parts)
        assertEquals("Queued next", state.pending!!.text)
    }
    @Test fun retiredRevisionDisposalAndObservationCannotParkANewlyAdoptedContinuation() {
        val state = GoogleAiSearchState(); state.initialPrompt("Old selection")
        val old = state.pending!!; val epoch = state.revision
        assertTrue(state.reset())
        assertTrue(state.continueWith(listOf(LumoMessage("user", "New accepted continuation")), "New unsent editor"))
        val adopted = state.pending!!
        state.cancelPending(epoch); state.observationInterrupted(epoch)
        assertSame(adopted, state.pending); assertNull(state.interruptedContext)
        assertNull(state.error); assertEquals("New unsent editor", state.draft)
        assertFalse(state.ownsReceipt(old, epoch)); assertTrue(state.mayDispatch(adopted, state.revision))
    }
    @Test fun explicitReviewReleasesOnlySafeDeferredTurnAfterAnUnidentifiableInitialAnswer() {
        val state = GoogleAiSearchState(); state.lastAnswer = "Same initial answer"; state.initialPrompt("Initial prompt")
        val seed = state.pending!!
        assertTrue(state.continueWith(listOf(LumoMessage("user", "Accepted continuation"))))
        state.sent(seed, state.revision, now = 1_000L)
        val deferred = state.pending!!; assertTrue(deferred.waitForAnswerChange)
        state.answer("Same initial answer", true); state.checkResponseDeadline(46_000L)
        assertNull(state.pending); assertSame(deferred, state.interruptedContext)
        assertFalse(state.dispatchQueued()); state.resumeContext()
        assertSame(deferred, state.pending); assertFalse(deferred.waitForAnswerChange)
        assertEquals(GoogleAiSearchState.Delivery.ACCEPTED, deferred.delivery)
        assertNotNull(state.beginDomAttempt(deferred, state.revision, false))
        assertEquals("Accepted continuation", deferred.display)
    }
}
