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

/** Real broker approval and lease boundaries; synthetic prompt/reply, no WebView or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BraveTextFormBrokerIntegrationTest {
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
                while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
                work.await()
            }
        } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun CoroutineScope.send(broker: BraveWebsiteBroker) = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { withContext(broker.requests + BackgroundResponsePermit { true }) {
            BraveWebsiteTextSend.run {
                BraveWebsiteRequests.request("Synthetic public fixture " + "&".repeat(2400), emptyList(), BraveWebsitePurpose.ANSWER)
            }
        } }
    }
    private suspend fun pending(broker: BraveWebsiteBroker, approved: Boolean): BraveWebsiteBroker.Request {
        withTimeout(5_000) { while (broker.pending == null || approved && broker.pending?.prompt == null) delay(1) }
        return requireNotNull(broker.pending)
    }

    @Test fun formCannotSendInBackgroundAndOnlyProvenActivationKeepsItsExistingReadLease() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }; val result = send(broker)
        try {
            val request = pending(broker, true)
            assertEquals(BraveTextDelivery.FORM, request.textDelivery)
            assertFalse("Unactivated form submission stays on the original foreground-only path", BraveOwnedTextPage.eligible(broker, request))
            assertFalse(broker.backgroundEligible(request))
            val view = Any(); request.textForm.bind(view)
            assertTrue(request.textForm.claimFill(view))
            assertFalse("A claimed fill cannot become a background send", broker.backgroundEligible(request))
            assertTrue(request.textForm.acknowledgeFill(view, 0, 0, true))
            assertFalse("A field acknowledgement alone is not provider activation", broker.backgroundEligible(request))
            assertTrue(request.textForm.activate(view, BraveTextFormRoundProof(1, 1, 1, 1, 1, true, true, true, true)))
            assertTrue(broker.backgroundEligible(request))
            broker.hostLeftForeground(); assertTrue(broker.continueInBackground(request))
            broker.accept(request, BraveWebsiteReply("Synthetic completed reply.", emptyList()))
            assertEquals("Synthetic completed reply.", result.await().getOrThrow().text)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun selectingFormDoesNotBypassReviewAndManualOpeningRetiresAutomaticPreparation() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, true)
        val broker = BraveWebsiteBroker(app, false) { true }
        broker.reviewNextSend()
        val result = send(broker)
        try {
            val request = pending(broker, false)
            assertNull(request.prompt); assertNull(request.sessionId); assertFalse(result.isCompleted)
            assertFalse(request.textForm.fillClaimed)
            val reviewed = broker.preview(request, false)
            broker.approve(request, false)
            assertEquals(reviewed, request.prompt)
            assertEquals(BraveTextDelivery.FORM, request.textDelivery)
            val view = Any(); request.textForm.bind(view)
            broker.openWebsite(request)
            assertTrue(request.manual); assertTrue(request.textForm.manualReadingOnly)
            assertFalse(request.textForm.claimFill(view))
            assertFalse(broker.backgroundEligible(request))
            broker.returnToChat(request)
            assertFalse(request.manual)
            assertEquals(reviewed, request.prompt)
            assertFalse("An unactivated manual page cannot gain automatic native intake", request.textForm.canRead(view))
            assertFalse(request.textForm.claimFill(view))
            assertFalse("Manual page cannot manufacture an activated automatic lease", broker.backgroundEligible(request))
            assertTrue("Returning an unactivated manual form must complete immediately", request.result.isCompleted)
            val failure = result.await().exceptionOrNull()
            assertTrue(failure is java.io.IOException)
            assertTrue(requireNotNull(failure).message.orEmpty().contains("nothing was resent"))
            assertFalse(failure is BraveWebsiteTimeout)
            assertNull(broker.pending); assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }
    @Test fun approvedFormPauseIsNeverTheRestartableHostPausedCancellation() = onMain {
        for (claimed in listOf(false, true)) {
            val broker = BraveWebsiteBroker(app, false) { true }; val result = send(broker)
            try {
                val request = pending(broker, true)
                assertEquals(BraveTextDelivery.FORM, request.textDelivery)
                if (claimed) { val view = Any(); request.textForm.bind(view); assertTrue(request.textForm.claimFill(view)) }
                broker.hostPaused(request)
                val failure = result.await().exceptionOrNull()
                assertTrue(failure is java.io.IOException)
                assertFalse(failure is BraveWebsiteHostPaused)
                assertNull(broker.pending); assertFalse(BrowserPrivacy.isSessionActive(request.sessionId))
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
    }

    @Test fun returningAnActivatedManualFormKeepsItsSameOwnedReaderAndCanComplete() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }; val result = send(broker)
        try {
            val request = pending(broker, true); val view = Any()
            assertEquals(BraveTextDelivery.FORM, request.textDelivery)
            request.textForm.bind(view); assertTrue(request.textForm.claimFill(view))
            assertTrue(request.textForm.acknowledgeFill(view, 0, 0, true))
            assertTrue(request.textForm.activate(view, BraveTextFormRoundProof(1, 1, 1, 1, 1, true, true, true, true)))
            broker.openWebsite(request); assertTrue(request.manual); assertTrue(request.textForm.manualReadingOnly)
            broker.returnToChat(request)
            assertFalse(request.manual); assertFalse(request.result.isCompleted); assertTrue(broker.current(request))
            assertTrue(request.textForm.canRead(view)); assertFalse(request.textForm.claimFill(view))
            broker.accept(request, BraveWebsiteReply("Synthetic same-page completed reply.", emptyList()))
            assertEquals("Synthetic same-page completed reply.", result.await().getOrThrow().text)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

}
