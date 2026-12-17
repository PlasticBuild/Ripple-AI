package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GoogleAiUploadStateTest {
    @Test fun inlineVerificationRequiresLiveTrustedSearchPageAndRetainsDraft() {
        val state=GoogleAiSearchState()
        val url="https://www.google.com/search?udm=50"
        state.error=GoogleWebsitePageFailure.VERIFICATION.message
        state.draft="original question"
        assertFalse(state.pauseForVerification(url,null))
        assertFalse(state.pauseForVerification(url+"1",null,inlineUrl=url))
        val other="https://www.google.com.invalid/search"
        assertFalse(state.pauseForVerification(other,null,inlineUrl=other))
        assertTrue(state.pauseForVerification(url,null,inlineUrl=url))
        assertEquals("original question",state.draft)
        assertNull(state.pending)
    }

    private fun photoOwner(state: GoogleAiSearchState) = GoogleAiSearchState.VerificationPhotoOwner(
        "verification-image", 7, "synthetic-query-owner", Any(), state.revision)
    private fun pause(state: GoogleAiSearchState, owner: GoogleAiSearchState.VerificationPhotoOwner, supplied: Boolean = true) {
        state.observeUpload(owner.identity, GoogleDirectUploadProtocol.Snapshot(
            GoogleDirectUploadProtocol.Phase.ATTENTION, supplied, GoogleDirectUploadProtocol.Reason.VERIFICATION))
        state.error = GoogleWebsitePageFailure.VERIFICATION.message
        assertTrue(state.pauseForVerification("https://www.google.com/sorry/index", owner.identity,
            owner.epoch, owner))
    }
    private fun reply() = GoogleAiPage.Observation("ready", 43210.5, "The public fixture shows an orange spacesuit.",
        true, emptyList(), response = 1L)
    private fun observe(state: GoogleAiSearchState, owner: GoogleAiSearchState.VerificationPhotoOwner): Boolean {
        val value = reply()
        state.observeAnswer(value)
        return state.resumeVerifiedText(owner, value, sameDocument = true)
    }
    @Test fun anotherUploadCannotDisplayThePreviousSelectionProgress() {
        val owner = GoogleAiSearchState()
        val supplied = GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.UPLOADING, true)
        owner.observeUpload("old-private-capability", supplied)
        assertEquals(supplied, owner.uploadProgress("old-private-capability"))
        assertNull(owner.uploadProgress("replacement-private-capability"))
    }

    @Test fun resetRetiresUploadProgressAlongWithTheOldQuestionOwner() {
        val owner = GoogleAiSearchState()
        owner.observeUpload("private-capability", GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.PREPARING, false))
        assertTrue(owner.stopImagePreparation("private-capability"))
        assertTrue(owner.reset())
        assertNull(owner.uploadProgress("private-capability"))
        assertFalse(owner.imagePreparationStopped("private-capability"))
    }

    @Test fun holdBetweenReadyProjectionAndSendKeepsTheDraftUnaccepted() {
        val owner = GoogleAiSearchState()
        owner.draft = "Synthetic public question"
        assertTrue(GoogleSendAdmission.project(true, true, owner.composerEnabled, true, true, null).enabled)
        owner.holdForSwitch()
        val held = GoogleSendAdmission.project(true, true, owner.composerEnabled, true, true, null)
        assertFalse(held.enabled)
        assertFalse(owner.send())
        assertEquals("Synthetic public question", owner.draft)
        assertNull(owner.pending)
        assertTrue(owner.queuedMessages.isEmpty())
    }

    @Test fun stoppedImageCannotQueueTheInitialPromptWhenThePageLaterBecomesReady() {
        val owner = GoogleAiSearchState()
        owner.draft = "Separate unsent draft"
        assertTrue(owner.stopImagePreparation("stopped-image"))
        owner.initialPrompt("Configured selection prompt", imageStopped = true)
        assertNull(owner.pending)
        assertEquals("Separate unsent draft", owner.draft)
        val stopped = GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.STOPPED, false)
        assertFalse(GoogleSendAdmission.project(true, true, true, true, true, stopped, imageStopped = true).enabled)
        // A new, explicitly retried upload identity may initialize once; the old one never resumes.
        owner.initialPrompt("Configured selection prompt", imageStopped = false)
        val initial = requireNotNull(owner.pending)
        owner.initialPrompt("Configured selection prompt", imageStopped = false)
        assertSame(initial, owner.pending)
    }

    @Test fun stoppingImagePreparationHoldsAnAcceptedQuestionAndPreservesTheUnsentDraft() {
        val owner = GoogleAiSearchState()
        owner.draft = "Accepted question"
        assertTrue(owner.send())
        val accepted = requireNotNull(owner.pending)
        owner.draft = "Separate unsent draft"
        assertTrue(owner.stopImagePreparation("stopped-image"))
        assertNull(owner.pending)
        assertSame(accepted, owner.interruptedContext)
        assertEquals("Separate unsent draft", owner.draft)
        assertFalse(owner.composerEnabled)
    }

    @Test fun stoppingDuringInitialSendKeepsUnknownInsteadOfMakingItRetryable() {
        val owner = GoogleAiSearchState()
        owner.initialPrompt("Configured selection prompt")
        val initial = requireNotNull(owner.pending)
        assertNotNull(owner.beginDomAttempt(initial, owner.revision, submission = true))
        owner.draft = "Separate unsent draft"
        assertTrue(owner.stopImagePreparation("stopped-image"))
        assertEquals(GoogleAiSearchState.Delivery.UNKNOWN, initial.delivery)
        assertNull(owner.pending)
        assertFalse(owner.composerEnabled)
        assertFalse(owner.mayDispatch(initial, owner.revision))
        assertEquals("Separate unsent draft", owner.draft)
        assertTrue(requireNotNull(owner.error).contains("may already have received"))
    }

    @Test fun fileSupplyRacingAVisibleStopControlCannotFenceTheNowSuppliedImage() {
        val owner = GoogleAiSearchState()
        owner.draft = "Separate unsent draft"
        owner.observeUpload("image", GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.PREPARING, false))
        assertTrue(requireNotNull(owner.uploadProgress("image")).canStop)
        owner.observeUpload("image", GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.UPLOADING, true))
        assertFalse(owner.stopImagePreparation("image"))
        assertFalse(owner.imagePreparationStopped("image"))
        assertEquals("Separate unsent draft", owner.draft)
    }

    @Test fun retryKeepsOldIdentityStoppedUntilAnActuallyDifferentUploadIsObserved() {
        val owner = GoogleAiSearchState()
        owner.draft = "Accepted question"
        assertTrue(owner.send())
        val accepted = requireNotNull(owner.pending)
        owner.draft = "Separate unsent draft"
        owner.observeUpload("old-image", GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.ATTENTION, false))
        assertTrue(owner.retryImagePreparation("old-image"))
        assertTrue(owner.imagePreparationStopped("old-image"))
        assertFalse(GoogleSendAdmission.project(true, true, true, true, true, owner.uploadProgress("old-image"),
            imageStopped = owner.imagePreparationStopped("old-image")).enabled)
        assertSame(accepted, owner.interruptedContext)
        // A failed producer has no new identity; a terminal callback cannot clear the old fence.
        owner.observeUpload("old-image", GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.ATTENTION, false))
        assertTrue(owner.imagePreparationStopped("old-image"))
        owner.observeUpload("fresh-image", GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.PREPARING, false))
        assertFalse(owner.imagePreparationStopped("fresh-image"))
        assertTrue(owner.imagePreparationStopped("old-image"))
        assertNull(owner.pending)
        assertSame(accepted, owner.interruptedContext)
        assertEquals("Separate unsent draft", owner.draft)
    }

    @Test fun aRetiredStopCallbackCannotFenceTheReplacementStateRevision() {
        val owner = GoogleAiSearchState()
        val oldRevision = owner.revision
        assertTrue(owner.reset())
        owner.draft = "Replacement draft"
        assertFalse(owner.stopImagePreparation("old-image", oldRevision))
        assertFalse(owner.imagePreparationStopped("old-image"))
        assertEquals("Replacement draft", owner.draft)
    }
    @Test fun explicitVerificationInspectionHoldsTheRealOwnerDraftAndUncertainSupply() {
        val owner = GoogleAiSearchState()
        owner.draft = "Accepted synthetic question"
        assertTrue(owner.send())
        val accepted = requireNotNull(owner.pending)
        owner.draft = "Separate unsent synthetic draft"
        owner.observeUpload("verification-image", GoogleDirectUploadProtocol.Snapshot(
            GoogleDirectUploadProtocol.Phase.ATTENTION, true, GoogleDirectUploadProtocol.Reason.VERIFICATION))
        owner.error = GoogleWebsitePageFailure.VERIFICATION.message
        assertTrue(owner.pauseForVerification("https://www.google.com/sorry/index", "verification-image"))
        assertNull(owner.pending)
        assertSame(accepted, owner.interruptedContext)
        assertEquals("Separate unsent synthetic draft", owner.draft)
        assertTrue(owner.imagePreparationStopped("verification-image"))
        assertTrue(requireNotNull(owner.uploadProgress("verification-image")).fileSupplied)
        assertFalse(requireNotNull(owner.uploadProgress("verification-image")).canRetry)
        assertEquals(GoogleWebsitePageFailure.VERIFICATION.message, owner.error)
        owner.initialPrompt("Configured initial prompt", imageStopped = true)
        assertNull(owner.pending)
        assertFalse(GoogleSendAdmission.project(true, true, owner.composerEnabled, true, true,
            owner.uploadProgress("verification-image"), imageStopped = true).enabled)
    }

    @Test fun staleOrUnrecognizedVerificationActionCannotChangeTheCurrentOwner() {
        val owner = GoogleAiSearchState()
        val oldRevision = owner.revision
        assertTrue(owner.reset())
        owner.draft = "Current synthetic draft"
        owner.error = GoogleWebsitePageFailure.VERIFICATION.message
        assertFalse(owner.pauseForVerification("https://www.google.com/sorry/index", "old-image", oldRevision))
        for (url in listOf("https://www.google.com/imghp", "https://google.com.evil.test/sorry/",
            "https://user:password@www.google.com/sorry/", "http://www.google.com/sorry/"))
            assertFalse(owner.pauseForVerification(url, "wrong-image"))
        assertFalse(owner.imagePreparationStopped("old-image"))
        assertFalse(owner.imagePreparationStopped("wrong-image"))
        assertEquals("Current synthetic draft", owner.draft)
        assertNull(owner.pending)
        owner.error = GoogleWebsitePageFailure.READER_UNAVAILABLE.message
        assertFalse(owner.pauseForVerification("https://www.google.com/sorry/index", "wrong-reason"))
        assertFalse(owner.imagePreparationStopped("wrong-reason"))
        assertEquals("Current synthetic draft", owner.draft)
    }

    @Test fun solvedVerificationReturnsToTheSamePageAndAcceptsOnlyANewExplicitTextTurn() {
        val state = GoogleAiSearchState(); val owner = photoOwner(state)
        state.draft = "What color is the suit?"
        pause(state, owner)
        assertTrue(state.returnedFromVerification(owner))
        assertTrue(observe(state, owner))
        assertTrue(state.verificationTextReady(owner))
        // The file/initial-action stop stays set, even after the ready reply is published.
        assertTrue(state.imagePreparationStopped(owner.identity))
        assertEquals(GoogleDirectUploadProtocol.Phase.STOPPED, state.uploadProgress(owner.identity)?.phase)
        state.initialPrompt("Must not resend the configured image prompt", imageStopped = state.imagePreparationStopped(owner.identity))
        state.initialPrompt("The persistent seed fence also survives the next poll")
        assertFalse(state.dispatchQueued())
        assertNull(state.pending); assertEquals("What color is the suit?", state.draft)
        assertEquals(0, state.messages.count { it.role == "user" })
        assertTrue(GoogleSendAdmission.project(true, true, state.composerEnabled, true, true,
            state.uploadProgress(owner.identity), imageStopped = !state.verificationTextReady(owner)).enabled)
        assertTrue(state.send()) // Only this new explicit user Send accepts the draft.
        val text = requireNotNull(state.pending)
        assertTrue(text.followup)
        assertTrue(state.imageTurnMayDispatch(text, owner.identity, owner))
        assertFalse(state.imageTurnMayDispatch(text, owner.identity, null))
        assertEquals("", state.draft)
    }

    @Test fun realAnswerDoesNotInventAFileReceiptOrRestartAnUnconfirmedUpload() {
        val state = GoogleAiSearchState(); val owner = photoOwner(state)
        state.draft = "New text question"
        pause(state, owner, supplied = false)
        assertTrue(state.returnedFromVerification(owner)); assertTrue(observe(state, owner))
        assertTrue(state.verificationTextReady(owner))
        assertFalse(requireNotNull(state.uploadProgress(owner.identity)).fileSupplied)
        assertTrue(state.imagePreparationStopped(owner.identity))
        state.initialPrompt("No automatic upload or initial prompt", imageStopped = true)
        assertNull(state.pending); assertEquals("New text question", state.draft)
    }

    @Test fun completedReplyWithoutExplicitReturnCannotReleaseVerificationStop() {
        val state = GoogleAiSearchState(); val owner = photoOwner(state)
        pause(state, owner)
        assertFalse(observe(state, owner))
        assertFalse(state.verificationTextReady(owner)); assertTrue(state.imagePreparationStopped(owner.identity))
    }

    @Test fun staleIdentityCaptureSessionViewOrEpochCannotResumeTheCurrentPage() {
        for (changed in listOf("identity", "capture", "session", "view", "epoch")) {
            val state = GoogleAiSearchState(); val owner = photoOwner(state)
            state.draft = "Current draft"; pause(state, owner)
            val stale = when (changed) {
                "identity" -> owner.copy(identity = "other-image")
                "capture" -> owner.copy(captureRevision = 8)
                "session" -> owner.copy(browserSession = "other-query")
                "view" -> owner.copy(viewToken = Any())
                else -> owner.copy(epoch = owner.epoch + 1)
            }
            assertFalse(state.returnedFromVerification(stale))
            assertTrue(state.returnedFromVerification(owner)); assertFalse(observe(state, stale))
            assertFalse(state.verificationTextReady(stale)); assertEquals("Current draft", state.draft)
            assertTrue(state.imagePreparationStopped(owner.identity)); assertNull(state.pending)
        }
    }

    @Test fun intentionalStopCannotBecomeVerificationRecoveryAfterALateReceipt() {
        val state = GoogleAiSearchState(); val owner = photoOwner(state)
        state.observeUpload(owner.identity, GoogleDirectUploadProtocol.Snapshot(GoogleDirectUploadProtocol.Phase.PREPARING, false))
        assertTrue(state.stopImagePreparation(owner.identity))
        pause(state, owner) // A later supplied/verification observation cannot undo the user's Stop.
        assertFalse(state.returnedFromVerification(owner)); assertFalse(observe(state, owner))
        assertFalse(state.verificationTextReady(owner)); assertTrue(state.imagePreparationStopped(owner.identity))
    }

    @Test fun remainingChallengeEmptyReplyOrUnprovedDocumentKeepsTheDraftHeld() {
        for (failure in listOf("challenge", "incomplete", "empty", "response", "document", "unpublished", "cached")) {
            val state = GoogleAiSearchState(); val owner = photoOwner(state)
            if (failure == "cached") state.observeAnswer(reply())
            state.draft = "Current draft"; pause(state, owner); assertTrue(state.returnedFromVerification(owner))
            val value = when (failure) {
                "challenge" -> reply().copy(state = "attention", answer = "", complete = false, attentionReason = "verification")
                "incomplete" -> reply().copy(complete = false)
                "empty" -> reply().copy(answer = "")
                "response" -> reply().copy(response = 0)
                else -> reply()
            }
            if (failure != "unpublished") state.observeAnswer(value)
            assertFalse(state.resumeVerifiedText(owner, value, sameDocument = failure != "document"))
            assertFalse(state.verificationTextReady(owner)); assertEquals("Current draft", state.draft)
            assertTrue(state.imagePreparationStopped(owner.identity)); assertNull(state.pending)
        }
    }

    @Test fun acceptedAndQueuedMessagesStayHeldAcrossReadyVerificationReturn() {
        val state = GoogleAiSearchState(); val owner = photoOwner(state)
        state.draft = "Previously accepted question"; assertTrue(state.send())
        val accepted = requireNotNull(state.pending)
        assertTrue(state.queueMessage("Previously accepted queued question"))
        val queued = state.queuedMessages.toList()
        state.draft = "Separate unsent draft"; pause(state, owner)
        assertTrue(state.returnedFromVerification(owner)); assertTrue(observe(state, owner))
        assertTrue(state.queueHeld); assertSame(accepted, state.interruptedContext)
        assertEquals(queued, state.queuedMessages.toList()); assertFalse(state.composerEnabled)
        state.initialPrompt("Must not resend the original seed")
        assertFalse(state.dispatchQueued()); assertNull(state.pending)
        assertFalse(state.imageTurnMayDispatch(accepted, owner.identity, owner))
        assertEquals("Separate unsent draft", state.draft)
    }

    @Test fun uncertainInitialSendAndChangedPrivacyNeverGainDispatchFromRecovery() {
        val state = GoogleAiSearchState(); val owner = photoOwner(state)
        state.initialPrompt("Uncertain initial prompt")
        val initial = requireNotNull(state.pending)
        assertNotNull(state.beginDomAttempt(initial, state.revision, submission = true))
        state.draft = "Unsent draft"; pause(state, owner)
        assertTrue(state.returnedFromVerification(owner)); assertTrue(observe(state, owner))
        assertEquals(GoogleAiSearchState.Delivery.UNKNOWN, initial.delivery)
        assertFalse(state.composerEnabled); assertFalse(state.imageTurnMayDispatch(initial, owner.identity, owner))
        state.initialPrompt("No next-poll replay"); assertFalse(state.dispatchQueued()); assertNull(state.pending)
        state.updateDispatchPolicy("revoked current policy", permitted = false, automatic = false)
        assertFalse(state.verificationTextReady(owner)); assertTrue(state.imagePreparationStopped(owner.identity))
        assertEquals("Unsent draft", state.draft)
    }

    @Test fun freshTextQueueCanContinueAfterRecoveryWithoutReopeningOldPhotoActions() {
        val state = GoogleAiSearchState(); val owner = photoOwner(state)
        pause(state, owner); assertTrue(state.returnedFromVerification(owner)); assertTrue(observe(state, owner))
        state.draft = "First new text"; assertTrue(state.send())
        val first = requireNotNull(state.pending)
        assertTrue(state.queueMessage("Next new text while the first is busy"))
        assertFalse(state.dispatchQueued())
        val fill = requireNotNull(state.beginDomAttempt(first, state.revision, submission = false))
        state.domResult(first, state.revision, reply().document,
            "{\"state\":\"filled\",\"document\":43210.5}", fill)
        val send = requireNotNull(state.beginDomAttempt(first, state.revision, submission = true))
        assertTrue(state.domResult(first, state.revision, reply().document,
            "{\"state\":\"sent\",\"document\":43210.5}", send))
        assertTrue(state.awaitingAnswer)
        state.observeAnswer(reply().copy(answer = "A completed response to the first new text.", response = 2))
        assertFalse(state.awaitingAnswer)
        assertTrue(state.dispatchQueued())
        val queued = requireNotNull(state.pending)
        assertTrue(state.imageTurnMayDispatch(queued, owner.identity, owner))
        assertTrue(state.imagePreparationStopped(owner.identity))
        assertTrue(requireNotNull(state.uploadProgress(owner.identity)).fileSupplied)
        assertEquals(1, state.messages.count { it.role == "user" })
    }

}
