package com.plasticbuild.ripple

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebView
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
import kotlin.coroutines.EmptyCoroutineContext

/** Real broker/reader ownership with controlled permit expiry and mount/poll callbacks.
 * No network, Compose lifecycle, or foreground-service qualification. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class Build60BraveBackgroundTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        AssistantHelpSettings.setAskBeforeOnline(app, false)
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
        } finally {
            parent.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun CoroutineScope.send(broker: BraveWebsiteBroker,
                                   permit: BackgroundResponsePermit? = BackgroundResponsePermit { true },
                                   purpose: BraveWebsitePurpose = BraveWebsitePurpose.ANSWER,
                                   recheck: () -> Unit = {}): Deferred<Result<BraveWebsiteReply>> =
        async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                withContext(broker.requests + (permit ?: EmptyCoroutineContext)) {
                    BraveWebsiteTextSend.run {
                        BraveWebsiteRequests.request("Synthetic background question", emptyList(), purpose, recheck)
                    }
                }
            }
        }

    private suspend fun pending(broker: BraveWebsiteBroker, approved: Boolean = true): BraveWebsiteBroker.Request {
        withTimeout(5_000) { while (broker.pending == null || approved && broker.pending?.prompt == null) delay(1) }
        return requireNotNull(broker.pending)
    }

    private fun answer(text: String = "A completed synthetic answer.") = BraveWebsiteReply(text, emptyList())

    @Test fun approvedTextContinuesOnlyItsExistingTurnAndCannotStartAnotherSendWhileBackgrounded() = onMain {
        var leaseActive = true
        val permit = BackgroundResponsePermit { leaseActive }
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = send(broker, permit)
        try {
            val request = pending(broker)
            val session = requireNotNull(request.sessionId)
            assertSame(permit, request.background)
            assertTrue(broker.backgroundEligible(request))
            assertTrue(BraveOwnedTextPage.eligible(broker, request))
            broker.hostLeftForeground()
            assertTrue(broker.continueInBackground(request))
            assertTrue(request.backgrounded)
            assertTrue(broker.current(request))
            broker.accept(request, answer())
            assertEquals("A completed synthetic answer.", result.await().getOrThrow().text)
            assertNull(broker.pending)
            assertFalse(BrowserPrivacy.isSessionActive(session))

            val forbidden = send(broker, permit)
            val failure = forbidden.await().exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(failure?.message.orEmpty().contains("Open Ripple"))
            assertNull("A completed background reply cannot grant a new website send", broker.pending)
            leaseActive = false
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun returnToVisibleHostKeepsTheSameRequestAndSessionWithoutReissuingIt() = onMain {
        var leaseActive = true
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = send(broker, BackgroundResponsePermit { leaseActive })
        try {
            val request = pending(broker)
            val prompt = request.prompt
            val session = request.sessionId
            broker.hostLeftForeground()
            assertTrue(broker.continueInBackground(request))
            // A live leased turn returns to the visible host without creating another request.
            broker.hostReturned(request)
            assertFalse(broker.hostInBackground)
            assertFalse(request.backgrounded)
            assertTrue(broker.current(request))
            assertSame(request, broker.pending)
            assertEquals(prompt, request.prompt)
            assertEquals(session, request.sessionId)
            assertFalse(result.isCompleted)
            broker.accept(request, answer("Visible completion of the same turn."))
            assertEquals("Visible completion of the same turn.", result.await().getOrThrow().text)
            assertNull(broker.pending)
            assertFalse(BrowserPrivacy.isSessionActive(session))
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun foregroundReturnCannotReviveAnExpiredBackgroundLease() = onMain {
        var leaseActive = true
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = send(broker, BackgroundResponsePermit { leaseActive })
        try {
            val request = pending(broker)
            broker.hostLeftForeground()
            assertTrue(broker.continueInBackground(request))
            leaseActive = false
            broker.hostReturned(request)
            assertFalse(request.backgrounded)
            assertFalse("Returning must not revive an expired turn", broker.current(request))
            broker.accept(request, answer())
            assertFalse(result.isCompleted)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun hostLeavingDuringPromptPreparationCannotCreateOrApproveANewBackgroundPage() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        var checks = 0
        val result = send(broker, recheck = {
            // The second policy recheck follows the real IO catalog preparation.
            // A pause while preparation was suspended must be checked again.
            if (++checks == 2) broker.hostLeftForeground()
        })
        try {
            val failure = withTimeout(2_000) { result.await() }.exceptionOrNull()
            assertEquals(2, checks)
            assertTrue(failure is IOException)
            assertTrue(failure?.message.orEmpty().contains("Open Ripple"))
            assertNull("A pause during preparation cannot manufacture a new pending page", broker.pending)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun missingOrInactivePermitCannotRetainAnApprovedPageOnPause() = onMain {
        for (permit in listOf(null, BackgroundResponsePermit { false })) {
            val broker = BraveWebsiteBroker(app, false) { true }
            val result = send(broker, permit)
            try {
                val request = pending(broker)
                assertNotNull(request.prompt)
                broker.hostLeftForeground()
                assertFalse(broker.backgroundEligible(request))
                assertFalse(BraveOwnedTextPage.eligible(broker, request))
                assertFalse(broker.continueInBackground(request))
                assertFalse(request.backgrounded)
                broker.hostPaused(request)
                assertTrue(result.await().exceptionOrNull() is BraveWebsiteHostPaused)
                assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
    }

    @Test fun ghostApprovalAndUnapprovedReviewNeverGainBackgroundContinuation() = onMain {
        for (ghost in listOf(false, true)) {
            val broker = BraveWebsiteBroker(app, ghost) { true }
            if (!ghost) broker.reviewNextSend()
            val result = send(broker)
            try {
                val request = pending(broker, approved = false)
                assertNull(request.prompt)
                assertFalse(broker.backgroundEligible(request))
                assertFalse(broker.continueInBackground(request))
                if (ghost) {
                    broker.approve(request, false)
                    assertNotNull(request.prompt)
                    assertFalse("Exact Ghost approval does not grant a persistent background read", broker.continueInBackground(request))
                }
                broker.hostPaused(request)
                assertTrue(result.await().isFailure)
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
    }

    @Test fun manualPageAndAttentionBothRequireTheVisibleHost() = onMain {
        for (manual in listOf(false, true)) {
            val broker = BraveWebsiteBroker(app, false) { true }
            val result = send(broker)
            try {
                val request = pending(broker)
                if (manual) broker.openWebsite(request) else broker.attention(request, "Synthetic page challenge")
                assertTrue(if (manual) request.manual else request.automaticPaused)
                assertFalse(broker.backgroundEligible(request))
                assertFalse(broker.continueInBackground(request))
                broker.hostPaused(request)
                assertTrue(result.await().isFailure)
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
    }

    @Test fun translationResearchAndTaskingPurposesCannotReuseAnAnswerLease() = onMain {
        for (purpose in listOf(BraveWebsitePurpose.TRANSLATION, BraveWebsitePurpose.RESEARCH,
            BraveWebsitePurpose.TASKING, BraveWebsitePurpose.SCREEN_TEXT)) {
            val broker = BraveWebsiteBroker(app, false) { true }
            val result = send(broker, purpose = purpose)
            try {
                val request = pending(broker)
                assertNotNull(request.background)
                assertFalse("Only an ordinary answer may continue: $purpose", broker.backgroundEligible(request))
                assertFalse(broker.continueInBackground(request))
                broker.hostPaused(request)
                assertTrue(result.await().isFailure)
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
    }

    @Test fun approvedImageCannotGainBackgroundUploadPermissionFromAnAnswerLease() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val file = File.createTempFile("b60-background-crop-", ".jpg", app.cacheDir).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val image = DirectImageUpload(AskBraveBrowser.NAME, 0,
            Uri.parse("content://${app.packageName}.fileprovider/search_upload/${file.name}"),
            file, SystemClock.elapsedRealtime(), "synthetic")
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                withContext(broker.imageRequests + BackgroundResponsePermit { true }) {
                    BraveWebsiteImageRequests.request("Describe this synthetic crop", image) {}
                }
            }
        }
        try {
            val request = pending(broker, approved = false)
            broker.approve(request, false)
            assertNotNull(request.prompt)
            assertNotNull(request.background)
            assertFalse(broker.backgroundEligible(request))
            assertFalse(broker.continueInBackground(request))
            broker.hostPaused(request)
            assertTrue(result.await().isFailure)
            assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
        } finally { broker.clearTransient(); result.cancelAndJoin(); image.close(); file.delete() }
    }

    @Test fun staleRequestAndRetiredConversationCannotContinueOrConsumeAnotherTurnsResult() = onMain {
        var ownerActive = true
        val broker = BraveWebsiteBroker(app, false) { ownerActive }
        val first = send(broker)
        val stale = pending(broker)
        broker.cancel(stale)
        assertTrue(first.await().isFailure)
        val result = send(broker)
        try {
            val current = pending(broker)
            assertNotSame(stale, current)
            assertFalse(broker.continueInBackground(stale))
            broker.accept(stale, answer("Stale answer"))
            assertFalse(result.isCompleted)
            assertSame(current, broker.pending)
            ownerActive = false
            assertFalse(broker.continueInBackground(current))
            broker.accept(current, answer("Retired owner answer"))
            assertFalse(result.isCompleted)
            broker.cancel(current)
            assertTrue(result.await().isFailure)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun changedConsentCannotBeRevivedBySwitchingNoAskBackOn() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = send(broker)
        try {
            val request = pending(broker)
            val grantedRevision = requireNotNull(request.automaticConsentRevision)
            AssistantHelpSettings.setAskBeforeOnline(app, true)
            assertFalse(broker.continueInBackground(request))
            AssistantHelpSettings.setAskBeforeOnline(app, false)
            assertNotEquals(grantedRevision, AssistantHelpSettings.consentRevision(app))
            assertFalse(broker.current(request))
            assertFalse(broker.continueInBackground(request))
            broker.accept(request, answer("Result after consent revocation"))
            assertFalse(result.isCompleted)
            broker.cancel(request)
            assertTrue(result.await().isFailure)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun expiredLeaseMakesTheActualReaderRetireItsPageAndBlocksNewBackgroundSends() = onMain {
        var leaseActive = true
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = send(broker, BackgroundResponsePermit { leaseActive })
        val request = pending(broker)
        val view = MountedReaderView(app)
        val reader = BraveWebsiteDomReader(view, broker, request)
        try {
            broker.hostLeftForeground()
            assertTrue(broker.continueInBackground(request))
            leaseActive = false
            view.poll()
            assertEquals("Expiry is checked before reading any page content", 0, view.evaluations)
            assertTrue(result.await().exceptionOrNull() is CancellationException)
            assertNull(broker.pending)
            assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
            assertTrue(view.callbacks.isEmpty())
            val next = send(broker, BackgroundResponsePermit { true })
            assertTrue(next.await().exceptionOrNull() is IOException)
            assertNull(broker.pending)
        } finally { reader.close(); broker.cancel(request); result.cancelAndJoin(); view.retire() }
    }

    @Test fun hostDisposalAndReaderDetachStillCancelAnEligibleBackgroundRead() = onMain {
        for (detach in listOf(false, true)) {
            val broker = BraveWebsiteBroker(app, false) { true }
            val result = send(broker)
            val request = pending(broker)
            val view = MountedReaderView(app)
            val reader = BraveWebsiteDomReader(view, broker, request)
            try {
                broker.hostLeftForeground()
                assertTrue(broker.continueInBackground(request))
                // Host composition disposal invokes hostPaused; a WebView detach
                // independently reaches the real reader's attachment listener.
                if (detach) view.detach() else broker.hostPaused(request)
                assertTrue(result.await().exceptionOrNull() is CancellationException)
                assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
                broker.accept(request, answer("Late disposed answer"))
                assertNull(broker.pending)
            } finally { reader.close(); broker.cancel(request); result.cancelAndJoin(); view.retire() }
        }
    }

    /** Deterministic mount/poll events for the production reader, with no DOM replies or real website. */
    private class MountedReaderView(context: Context) : WebView(context) {
        var attached = true
        var evaluations = 0
        private var capture = true
        val callbacks = mutableListOf<Pair<Runnable, Long>>()
        private val listeners = mutableListOf<View.OnAttachStateChangeListener>()
        override fun isAttachedToWindow(): Boolean = attached
        override fun getUrl(): String = AskBraveBrowser.LANDING_URL
        override fun post(action: Runnable): Boolean = if (capture) { callbacks += action to 0L; true } else super.post(action)
        override fun postDelayed(action: Runnable, delayMillis: Long): Boolean =
            if (capture) { callbacks += action to delayMillis; true } else super.postDelayed(action, delayMillis)
        override fun removeCallbacks(action: Runnable): Boolean =
            if (capture) callbacks.removeAll { it.first === action } else super.removeCallbacks(action)
        override fun addOnAttachStateChangeListener(listener: View.OnAttachStateChangeListener) {
            if (capture) listeners += listener else super.addOnAttachStateChangeListener(listener)
        }
        override fun removeOnAttachStateChangeListener(listener: View.OnAttachStateChangeListener) {
            if (capture) listeners.remove(listener) else super.removeOnAttachStateChangeListener(listener)
        }
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) { evaluations++ }
        fun poll() {
            val index = callbacks.indexOfFirst { it.second < 90_000 }
            assertTrue("The production reader must own a queued poll", index >= 0)
            callbacks.removeAt(index).first.run()
        }
        fun detach() { attached = false; listeners.toList().forEach { it.onViewDetachedFromWindow(this) } }
        fun retire() { capture = false; destroy() }
    }
}
