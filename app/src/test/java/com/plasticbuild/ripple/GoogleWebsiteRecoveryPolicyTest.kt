package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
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
import java.io.File
import java.io.IOException
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class GoogleWebsiteRecoveryPolicyTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ChatRoutingSettings.setLocalOnly(app, false)
        EngineSupport.setEnabled(app, "Google", true)
    }

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val parent = SupervisorJob()
        val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try {
            withTimeout(10_000) {
                while (!work.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                    delay(5)
                }
                work.await()
            }
        } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }

    private fun CoroutineScope.ask(broker: GoogleWebsiteBroker) = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { withContext(broker.requests) {
            GoogleWebsiteRequests.request(listOf(LumoMessage("user", "Synthetic public question")), {}) {}
        } }
    }

    @Test fun verificationKeepsTheLiveOwnerDraftAndQueueAndRecheckDoesNotSend() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }
        broker.attach(Any(), true)
        val result = ask(broker)
        val owner = broker.state
        val accepted = requireNotNull(owner.pending)
        val request = requireNotNull(broker.pending)
        assertTrue(owner.queueMessage("Synthetic held follow-up"))
        val queued = owner.queuedMessages.single()
        owner.draft = "Unsent editor text"
        try {
            broker.pageFailed(owner, GoogleWebsitePageFailure.VERIFICATION)
            assertSame(owner, broker.state)
            assertTrue(broker.started)
            assertFalse(result.isCompleted)
            assertSame(accepted, owner.interruptedContext)
            assertEquals("Unsent editor text", owner.draft)
            assertEquals(queued, owner.queuedMessages.single())
            assertTrue(owner.queueHeld)
            assertTrue(owner.websiteReviewPaused)
            assertFalse(broker.observationAllowed())
            broker.openWebsiteForReview(request)
            assertTrue(request.manualWebsite)
            assertFalse(broker.observationAllowed())
            broker.recheckWebsite(request)
            assertTrue(broker.observationAllowed())
            val ready = GoogleAiPage.Observation("ready", 100.0, "", true, emptyList())
            broker.reviewedObservation(owner, ready, sameDocument = false)
            assertFalse(request.reviewedPageReady)
            assertFalse(broker.observationAllowed())
            broker.recheckWebsite(request)
            broker.reviewedObservation(owner, ready, sameDocument = true)
            assertTrue(request.reviewedPageReady)
            assertFalse(broker.observationAllowed())
            assertTrue(broker.canSendReviewed(request))
            assertNull(owner.pending)
            assertEquals(0L, accepted.attemptId)
            assertTrue(owner.messages.isEmpty())
            broker.sendReviewed(request)
            assertTrue(broker.observationAllowed())
            assertSame(accepted, owner.pending)
            assertNull(request.attention)
            assertEquals(GoogleAiSearchState.Delivery.ACCEPTED, accepted.delivery)
            assertEquals(queued, owner.queuedMessages.single())
            assertTrue(owner.queueHeld)
            assertEquals(0L, accepted.attemptId)
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun anUncertainSendStaysHeldAfterManualRecheckAndCannotBeReplayed() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }
        broker.attach(Any(), true)
        val result = ask(broker)
        val owner = broker.state
        val accepted = requireNotNull(owner.pending)
        val request = requireNotNull(broker.pending)
        try {
            val fill = requireNotNull(owner.beginDomAttempt(accepted, owner.revision, submission = false))
            owner.domResult(accepted, owner.revision, 100.0, """{"state":"filled","document":100}""", fill)
            val send = requireNotNull(owner.beginDomAttempt(accepted, owner.revision, submission = true))
            owner.interruptDomAttempt(accepted, owner.revision, send)
            assertEquals(GoogleAiSearchState.Delivery.UNKNOWN, accepted.delivery)
            broker.pageFailed(owner, GoogleWebsitePageFailure.VERIFICATION)
            broker.recheckWebsite(request)
            broker.reviewedObservation(owner, GoogleAiPage.Observation("ready", 100.0, "Observed page", true, emptyList(), response = 2), true)
            assertFalse(broker.canSendReviewed(request))
            broker.sendReviewed(request)
            assertNull(owner.pending)
            assertSame(accepted, owner.interruptedContext)
            assertEquals(GoogleAiSearchState.Delivery.UNKNOWN, accepted.delivery)
            assertEquals(send, accepted.attemptId)
            assertTrue(owner.messages.isEmpty())
            assertFalse(result.isCompleted)
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun onlyAnAlreadyAcknowledgedTurnMayFinishFromAnExplicitRecheck() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }
        broker.attach(Any(), true)
        val result = ask(broker)
        val owner = broker.state
        val accepted = requireNotNull(owner.pending)
        val request = requireNotNull(broker.pending)
        try {
            owner.rememberImageBaseline(GoogleAiPage.Observation("ready", 100.0, "Old answer", true, emptyList(), response = 1))
            owner.sent(accepted, owner.revision)
            owner.error = GoogleWebsitePageFailure.VERIFICATION.message
            broker.pageFailed(owner, GoogleWebsitePageFailure.VERIFICATION)
            owner.checkResponseDeadline(Long.MAX_VALUE)
            assertTrue(owner.awaitingAnswer)
            broker.recheckWebsite(request)
            val recovered = GoogleAiPage.Observation("ready", 100.0, "Recovered public answer", true, emptyList(), response = 2)
            broker.reviewedObservation(owner, recovered, true)
            assertNull(request.attention)
            assertFalse(owner.websiteReviewPaused)
            broker.observed(owner, recovered)
            assertEquals("Recovered public answer", result.await().getOrThrow().text)
            assertEquals(1, owner.messages.count { it.role == "user" })
            assertEquals(0L, accepted.attemptId)
        } finally { broker.close(); result.cancelAndJoin() }
    }

    @Test fun aRetiredVerificationCallbackCannotResumeOrFailTheNextOwner() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }
        broker.attach(Any(), true)
        val first = ask(broker)
        val retired = broker.state
        val oldRequest = requireNotNull(broker.pending)
        broker.pageFailed(retired, GoogleWebsitePageFailure.VERIFICATION)
        broker.clearTransient()
        first.join()
        assertTrue(first.await().isFailure)
        assertNull(broker.pending)
        val next = ask(broker)
        val current = broker.state
        val currentPending = requireNotNull(current.pending)
        try {
            broker.recheckWebsite(oldRequest)
            broker.sendReviewed(oldRequest)
            broker.reviewedObservation(retired, GoogleAiPage.Observation("ready", 100.0, "Stale", true, emptyList(), response = 2), true)
            assertSame(current, broker.state)
            assertSame(currentPending, current.pending)
            assertNull(requireNotNull(broker.pending).attention)
            assertFalse(next.isCompleted)
        } finally { broker.close(); first.cancelAndJoin(); next.cancelAndJoin() }
    }

    @Test fun manualAttentionPausesRatherThanRestartsTheResponseDeadline() {
        val state = GoogleAiSearchState()
        state.websiteSubmit(listOf(LumoMessage("user", "Synthetic public question")), false)
        state.sent(requireNotNull(state.pending), state.revision, now = 1_000L)
        state.pauseWebsiteForReview(now = 2_000L)
        state.checkResponseDeadline(now = 1_000_000L)
        assertTrue(state.awaitingAnswer)
        state.resumeWebsiteObservation(now = 102_000L)
        state.checkResponseDeadline(now = 145_999L)
        assertTrue(state.awaitingAnswer)
        state.checkResponseDeadline(now = 146_000L)
        assertFalse(state.awaitingAnswer)
        assertEquals(1, state.messages.count { it.role == "user" })
    }

    @Test fun retryHeadersApplyOnlyToKnownSecureGoogleDocuments() {
        for (url in listOf("https://www.google.com/search?q=fixture", "https://lens.google.com/v3/upload", "https://accounts.google.com/signin"))
            assertTrue(GoogleWebsitePagePolicy.retryAfterApplies(url))
        for (url in listOf("https://google.com.example/search", "https://example.com/search", "http://www.google.com/search", "https://user@www.google.com/search", "https://www.google.com:8443/search"))
            assertFalse(GoogleWebsitePagePolicy.retryAfterApplies(url))
    }

    @Test fun aRetiredPageCannotImposeItsLateHttpWaitOnTheSuccessor() = onMain {
        val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }
        broker.attach(Any(), true)
        val first = ask(broker)
        val retired = broker.state
        broker.clearTransient()
        val current = broker.state
        try {
            assertFalse(retired.providerHttpFailure(retired.revision, Any(), 429, "99999"))
            assertTrue(current.providerMayRequest())
            assertEquals(0L, current.requestPolicy.remainingMillis())
        } finally { broker.close(); first.cancelAndJoin() }
    }

    @Test fun latePhotoCallbacksCannotRetireARequestPausedForManualAttention() = onMain {
        for (attention in listOf(GoogleWebsitePageFailure.VERIFICATION, GoogleWebsitePageFailure.RATE_LIMITED)) {
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val photo = LumoAttachment("Photo", listOf(LumoImage("synthetic", bitmap)))
            val file = File.createTempFile("synthetic-google-held-", ".jpg", app.cacheDir).also { it.writeBytes(byteArrayOf(1)) }
            val upload = DirectImageUpload("Google", 0, Uri.EMPTY, file, SystemClock.elapsedRealtime(), file.name)
            val capability = GoogleWebsitePhotoUpload(photo, upload) {}
            val broker = GoogleWebsiteBroker(app, false, GoogleRequestPolicy()) { true }
            broker.attach(Any(), true)
            val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { withContext(broker.requests + capability) {
                GoogleWebsiteRequests.request(listOf(LumoMessage("user", "Synthetic current photo", listOf(photo))), {}) {}
            } } }
            val owner = broker.state
            val request = requireNotNull(broker.pending)
            try {
                owner.draft = "Unsent editor text"
                broker.pageFailed(owner, attention)
                broker.photoReady(upload)
                assertFalse("Late ready callback must not terminate the held request", request.result.isCompleted)
                broker.photoFailed(upload, IOException("Synthetic late photo failure"))
                assertFalse("Late failure callback must not terminate the held request", request.result.isCompleted)
                assertSame(owner, broker.state)
                assertSame(request, broker.pending)
                assertEquals(attention, request.attention)
                assertSame(photo, requireNotNull(request.photo).attachment)
                assertSame(upload, broker.pageUpload)
                assertFalse(request.uploadAcknowledged)
                assertFalse(broker.canUpload(upload))
                assertNull(owner.pending)
                assertEquals("Unsent editor text", owner.draft)
                assertFalse(bitmap.isRecycled)
            } finally { broker.close(); result.cancelAndJoin(); capability.close(); bitmap.recycle() }
        }
    }
}
