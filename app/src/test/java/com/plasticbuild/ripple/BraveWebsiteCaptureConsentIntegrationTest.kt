package com.plasticbuild.ripple

import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.time.Duration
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

/** Actual broker/consent lifetimes with synthetic owned JPEG files; no website or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BraveWebsiteCaptureConsentIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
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
    private fun upload(): Pair<DirectImageUpload, File> {
        val file = File.createTempFile("brave-consent-test-", ".jpg", app.cacheDir).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val uri = Uri.parse("content://${app.packageName}.fileprovider/search_upload/${file.name}")
        return DirectImageUpload(AskBraveBrowser.NAME, 0, uri, file, SystemClock.elapsedRealtime(), "synthetic") to file
    }
    private suspend fun pending(broker: BraveWebsiteBroker): BraveWebsiteBroker.Request {
        withTimeout(5_000) { while (broker.pending == null) delay(1) }
        return requireNotNull(broker.pending)
    }
    private fun CoroutineScope.request(broker: BraveWebsiteBroker, image: DirectImageUpload,
        capabilityImage: DirectImageUpload = image, resolved: OnlineMediaMode = OnlineMediaMode.ERASE_METADATA) =
        async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { withContext(broker.imageRequests) {
                BraveWebsiteCaptureConsent.afterResolved(app, capabilityImage, resolved) {
                    BraveWebsiteImageRequests.request("Describe this synthetic crop", image) { }
                }
            } }
        }
    private fun reply() = BraveWebsiteReply("Synthetic crop answer", emptyList())

    @Test fun explicitCircleCropSkipsDuplicateWebsiteApprovalButStillRequiresExactMediaConsent() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, true)
        val broker = BraveWebsiteBroker(app, false, directScreenRequests = true) { true }
        val (image, file) = upload()
        val result = request(broker, image)
        try {
            val current = pending(broker)
            assertNotNull(current.prompt); assertTrue(current.directScreenSend)
            assertNotNull(current.captureConsent); assertFalse(current.automaticHistory)
            assertTrue(current.history.isEmpty()); assertFalse(broker.backgroundEligible(current))
            broker.imageSubmitted(current); broker.accept(current, reply())
            assertEquals("Synthetic crop answer", result.await().getOrThrow().text)
            assertFalse(file.exists())
        } finally { broker.clearTransient(); result.cancelAndJoin(); image.close() }
        val (unapproved, remaining) = upload()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
            withContext(broker.imageRequests) { BraveWebsiteImageRequests.request("Synthetic crop", unapproved) { } }
        } }
        try {
            assertNull(pending(broker).prompt)
            broker.cancel(); assertTrue(waiting.await().isFailure); assertFalse(remaining.exists())
        } finally { broker.clearTransient(); waiting.cancelAndJoin(); unapproved.close() }
    }

    @Test fun exactResolvedCropNoAskAutoApprovesButStillNeedsRealSubmissionAndRetiresOwnership() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        // A one-time ERA choice is valid even when the stored default keeps photos local.
        OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
        OnlineMediaSettings.setAskEveryTime(app, true)
        val broker = BraveWebsiteBroker(app, false) { true }
        val (image, file) = upload()
        val result = request(broker, image)
        try {
            val current = pending(broker)
            assertNotNull(current.captureConsent); assertNotNull(current.automaticConsentRevision)
            assertNotNull(current.prompt); assertTrue(current.history.isEmpty()); assertTrue(current.tools.isEmpty())
            assertTrue(BrowserPrivacy.isGhostSession(current.sessionId))
            broker.accept(current, reply()); assertFalse(result.isCompleted)
            broker.imageSubmitted(current); broker.accept(current, reply())
            assertEquals("Synthetic crop answer", result.await().getOrThrow().text)
            assertFalse(file.exists()); assertNull(broker.pending); assertFalse(BrowserPrivacy.isSessionActive(current.sessionId))
            assertFalse(broker.current(current)); assertNull(broker.toolProposal)
        } finally { broker.clearTransient(); result.cancelAndJoin(); image.close() }
    }

    @Test fun askOnlineAndReviewNextKeepTheExactCropManualAndNeverAllowHistory() = onMain {
        for (ask in listOf(true, false)) {
            AssistantHelpSettings.setAskBeforeOnline(app, ask)
            val broker = BraveWebsiteBroker(app, false) { true }
            if (!ask) broker.reviewNextSend()
            val (image, file) = upload()
            val result = request(broker, image)
            try {
                val current = pending(broker)
                assertNotNull(current.captureConsent); assertNull(current.prompt); assertNull(current.automaticConsentRevision)
                broker.approve(current, true); assertNull(current.prompt); assertNotNull(current.error)
                broker.approve(current, false); assertNotNull(current.prompt)
                broker.imageSubmitted(current); broker.accept(current, reply()); result.await().getOrThrow()
                assertFalse(file.exists())
            } finally { broker.clearTransient(); result.cancelAndJoin(); image.close() }
        }
    }

    @Test fun noAskWithoutExactCapabilityStillRequiresReviewAndWrongUploadFailsBeforePending() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val (image, file) = upload()
        val ordinary = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
            withContext(broker.imageRequests) { BraveWebsiteImageRequests.request("Synthetic crop", image) { } }
        } }
        try {
            val current = pending(broker)
            assertNull(current.captureConsent); assertNull(current.prompt); assertNull(current.sessionId)
            broker.cancel(current); assertTrue(ordinary.await().isFailure); assertFalse(file.exists())
        } finally { broker.clearTransient(); ordinary.cancelAndJoin(); image.close() }
        val (approved, approvedFile) = upload(); val (wrong, wrongFile) = upload()
        val wrongResult = request(broker, wrong, capabilityImage = approved)
        try {
            assertTrue(wrongResult.await().exceptionOrNull() is IOException)
            assertNull(broker.pending); assertFalse(wrongFile.exists()); assertTrue(approvedFile.exists())
        } finally { wrongResult.cancelAndJoin(); approved.close(); wrong.close() }
    }

    @Test fun retiredAndAlreadyClaimedCapabilitiesCannotAuthorizeAnotherRequest() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val (image, file) = upload()
        lateinit var retired: BraveWebsiteCaptureConsent
        BraveWebsiteCaptureConsent.afterResolved(app, image, OnlineMediaMode.ERASE_METADATA) {
            retired = requireNotNull(currentCoroutineContext()[BraveWebsiteCaptureConsent])
            assertSame(retired, retired.claim(image))
            assertTrue(runCatching { retired.claim(image) }.exceptionOrNull() is IOException)
        }
        val late = async(start = CoroutineStart.UNDISPATCHED) { runCatching { withContext(broker.imageRequests + retired) {
            BraveWebsiteImageRequests.request("Stale synthetic crop", image) { }
        } } }
        try {
            assertTrue(late.await().exceptionOrNull() is CancellationException)
            assertNull(broker.pending); assertFalse(file.exists())
        } finally { late.cancelAndJoin(); image.close() }
    }

    @Test fun changedMediaOrTightenedThenRestoredConsentRevokesTheOwnedCropWithoutPublishing() = onMain {
        for (media in listOf(true, false)) {
            AssistantHelpSettings.setAskBeforeOnline(app, false)
            OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA)
            val broker = BraveWebsiteBroker(app, false) { true }
            val (image, file) = upload()
            val result = request(broker, image)
            try {
                val current = pending(broker)
                assertNotNull(current.prompt)
                if (media) {
                    OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
                    OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA)
                } else {
                    AssistantHelpSettings.setAskBeforeOnline(app, true)
                    AssistantHelpSettings.setAskBeforeOnline(app, false)
                }
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(broker.current(current))
                broker.imageSubmitted(current); broker.accept(current, reply())
                assertTrue(runCatching { result.await().getOrThrow() }.exceptionOrNull() is CancellationException)
                assertNull(broker.pending); assertFalse(file.exists()); assertNull(broker.toolProposal)
                assertFalse(BrowserPrivacy.isSessionActive(current.sessionId))
            } finally { broker.clearTransient(); result.cancelAndJoin(); image.close() }
        }
    }

    @Test fun ownerCancellationAndGhostOrLocalDescriptionNeverCreateAnAutomaticCropRequest() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val (image, file) = upload()
        val result = request(broker, image)
        val current = pending(broker)
        result.cancelAndJoin()
        assertFalse(broker.current(current)); assertNull(broker.pending); assertFalse(file.exists())
        val (privateImage, _) = upload()
        try {
            assertTrue(runCatching { BraveWebsiteCaptureConsent.afterResolved(app, privateImage, OnlineMediaMode.LOCAL_DESCRIPTION) { error("No admission") } }.exceptionOrNull() is IOException)
            val ghost = GhostOnlinePolicy.run(true, { error("No Ghost photo grant") }) { runCatching {
                BraveWebsiteCaptureConsent.afterResolved(app, privateImage, OnlineMediaMode.ERASE_METADATA) { error("No admission") }
            } }
            assertTrue(ghost.exceptionOrNull() is IOException)
            val ghostBroker = BraveWebsiteBroker(app, true) { true }
            assertTrue(request(ghostBroker, privateImage).await().exceptionOrNull() is IOException)
            assertNull(ghostBroker.pending)
        } finally { image.close(); privateImage.close() }
    }
}
