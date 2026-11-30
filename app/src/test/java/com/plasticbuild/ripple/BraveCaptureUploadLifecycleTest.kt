package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File

/** Real uploader state/owner/chooser logic with controlled WebView callbacks; no website/network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BraveCaptureUploadLifecycleTest {
    private class MountedView(context: Context) : WebView(context) {
        var capture = false
        var page = AskBraveBrowser.LANDING_URL
        val callbacks = mutableListOf<Pair<Runnable, Long>>()
        val evaluations = mutableListOf<Pair<String, ValueCallback<String>?>>()
        override fun isAttachedToWindow() = true
        override fun getUrl() = page
        override fun post(action: Runnable): Boolean = if (capture) { callbacks += action to 0L; true } else super.post(action)
        override fun postDelayed(action: Runnable, delayMillis: Long): Boolean = if (capture) { callbacks += action to delayMillis; true } else super.postDelayed(action, delayMillis)
        override fun removeCallbacks(action: Runnable): Boolean = if (capture) callbacks.removeAll { it.first === action } else super.removeCallbacks(action)
        override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) { evaluations += script to callback }
        // SDK 35 WebView.setFrame delegates to a no-op Robolectric provider.
        // Set real View edges directly so production coordinate checks see this viewport.
        fun resize(width: Int, height: Int) {
            left = 0; top = 0; right = width; bottom = height
            assertEquals("Controlled native viewport width", width, this.width)
            assertEquals("Controlled native viewport height", height, this.height)
        }
        fun poll() { val index = callbacks.indexOfFirst { it.second < 25_000 }; assertTrue(index >= 0); callbacks.removeAt(index).first.run() }
        fun respond(state: String, x: Double = 40.0) {
            assertEquals("Expected one pending upload DOM callback before $state", 1, evaluations.size)
            val callback = evaluations.removeAt(0).second
            assertNotNull("Expected an owned upload DOM callback", callback)
            callback?.onReceiveValue(JSONObject().put("state", state).put("x", x).put("y", 60.0).put("vw", 400).put("vh", 800).toString())
        }
    }
    private class Params : WebChromeClient.FileChooserParams() {
        override fun getMode() = MODE_OPEN
        override fun isCaptureEnabled() = false
        override fun getAcceptTypes() = arrayOf("image/jpeg")
        override fun getTitle(): CharSequence? = null
        override fun getFilenameHint(): String? = null
        override fun createIntent() = Intent()
    }
    private class Fixture : AutoCloseable {
        val view = MountedView(RuntimeEnvironment.getApplication()).apply { resize(400, 800); capture = true }
        val file = File.createTempFile("brave-crop-", ".jpg", RuntimeEnvironment.getApplication().cacheDir).apply { writeBytes(byteArrayOf(1)) }
        val uri = Uri.parse("content://synthetic/crop")
        val upload = DirectImageUpload(AskBraveBrowser.NAME, 1, uri, file, SystemClock.elapsedRealtime(), "synthetic")
        var active = true
        var now = 0L
        val touches = mutableListOf<Pair<Float, Float>>()
        val attention = mutableListOf<String>()
        var submitted = 0
        var acceptTouch = true
        val owner = BraveCaptureUpload(view, upload, "Synthetic crop", { active }, { x, y -> touches += x to y; acceptTouch }, { submitted++ }, { attention += it }, { now })
        override fun close() { owner.close(); upload.close(); view.capture = false; view.destroy() }
    }
    @Test fun noticeClosesOnceWithoutChooserAndThenTheOriginalAddChooserAskPipelineRuns() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice")
            assertEquals(1, f.touches.size); assertEquals(0, f.submitted)
            assertNull(f.owner.choose(f.view, Params()))
            assertTrue(f.upload.canOffer(f.view.page, AskBraveBrowser.NAME))
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            assertEquals(2, f.touches.size)
            assertEquals(f.uri, f.owner.choose(f.view, Params())); assertNull(f.owner.choose(f.view, Params()))
            f.view.poll(); f.view.respond("ask"); f.view.respond("ask")
            assertEquals(3, f.touches.size); assertEquals(1, f.submitted)
            assertTrue(f.attention.isEmpty()); assertTrue(f.view.callbacks.isEmpty())
        }
    }
    @Test fun ineffectiveNoticeTapIsReverifiedOnceAndCannotLoopOrArmTheChooser() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice")
            assertEquals(1, f.touches.size); assertNull(f.owner.choose(f.view, Params()))
            f.view.poll(); f.view.respond("metrics_notice")
            assertEquals("A second close still needs its own matching DOM verification", 1, f.touches.size)
            f.view.respond("metrics_notice")
            assertEquals(2, f.touches.size); assertEquals(0, f.submitted)
            assertNull(f.owner.choose(f.view, Params()))
            assertTrue(f.upload.canOffer(f.view.page, AskBraveBrowser.NAME))
            f.view.poll(); f.view.respond("metrics_notice") // No third gesture, even for a stale callback.
            assertEquals(2, f.touches.size); assertTrue(f.view.evaluations.isEmpty())
            f.now = 25_000; f.view.poll()
            assertEquals(2, f.touches.size); assertEquals(0, f.submitted)
            assertEquals(1, f.attention.size); assertTrue(f.view.callbacks.isEmpty())
        }
    }
    @Test fun ownershipRevokedBetweenNoticeReadsTakesNoGestureAndClearsAllCallbacks() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("metrics_notice"); f.active = false; f.view.respond("metrics_notice")
            assertTrue(f.touches.isEmpty()); assertEquals(0, f.submitted)
            assertEquals(1, f.attention.size); assertTrue(f.view.callbacks.isEmpty())
            assertTrue(f.upload.canOffer(f.view.page, AskBraveBrowser.NAME))
        }
    }
    @Test fun changedNoticePointOrNativeSizeCannotActivateTheClose() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice", 41.0)
            assertTrue(f.touches.isEmpty())
            f.view.poll(); f.view.respond("metrics_notice"); f.view.resize(401, 800); f.view.respond("metrics_notice")
            assertTrue(f.touches.isEmpty()); assertEquals(0, f.submitted)
        }
    }
    @Test fun informationalCloseDoesNotExtendTheOriginalDeadlineOrSurviveClose() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice")
            f.now = 25_000; f.view.poll()
            assertEquals(1, f.touches.size); assertEquals(0, f.submitted)
            assertEquals(1, f.attention.size); assertTrue(f.view.callbacks.isEmpty())
            f.owner.close(); assertTrue(f.view.callbacks.isEmpty())
        }
    }
    @Test fun rejectedNoticeGestureEndsWithoutChooserOrUploadAndRetainsNativeAttribution() {
        Fixture().use { f ->
            f.acceptTouch = false
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice")
            assertEquals(1, f.touches.size); assertEquals(0, f.submitted)
            assertNull(f.owner.choose(f.view, Params())); assertTrue(f.view.callbacks.isEmpty())
            assertEquals(1, f.attention.size)
            assertTrue(f.upload.canOffer(f.view.page, AskBraveBrowser.NAME))
            val trace = requireNotNull(BraveCaptureTouchTrace.snapshot(f.view))
            assertEquals(1, trace.getInt("discoveries")); assertEquals(1, trace.getInt("verifications"))
            assertEquals("metrics_notice", trace.getJSONArray("attempts").getJSONObject(0).getString("action"))
        }
    }
    @Test fun rejectedAddGestureCannotLeaveAChooserPermit() {
        Fixture().use { f ->
            f.acceptTouch = false
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            assertEquals(1, f.touches.size); assertEquals(0, f.submitted)
            assertNull(f.owner.choose(f.view, Params())); assertTrue(f.view.callbacks.isEmpty())
            assertEquals(1, f.attention.size)
        }
    }
    @Test fun rejectedAskGestureNeverClaimsImageSubmission() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            assertEquals(f.uri, f.owner.choose(f.view, Params()))
            f.acceptTouch = false
            f.view.poll(); f.view.respond("ask"); f.view.respond("ask")
            assertEquals(2, f.touches.size); assertEquals(0, f.submitted)
            assertNull(f.owner.choose(f.view, Params())); assertTrue(f.view.callbacks.isEmpty())
            assertEquals(1, f.attention.size)
        }
    }
    @Test fun lateNoticeRetiresUnusedChooserAndOnlyAFreshAddCanSupplyTheOriginalCrop() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            assertEquals(1, f.touches.size)
            f.now = 6_000 // An initial chooser ticket cannot survive until the retry.
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice")
            assertEquals(2, f.touches.size); assertEquals(0, f.submitted)
            assertNull("Close must not arm a chooser", f.owner.choose(f.view, Params()))
            assertTrue(f.upload.canOffer(f.view.page, AskBraveBrowser.NAME))
            f.view.poll(); f.view.respond("add")
            assertEquals("A retry requires its own second DOM read", 2, f.touches.size)
            f.view.respond("add")
            assertEquals(3, f.touches.size)
            assertEquals(f.uri, f.owner.choose(f.view, Params()))
            assertNull("The exact crop remains one-use", f.owner.choose(f.view, Params()))
            f.view.poll(); f.view.respond("ask"); f.view.respond("ask")
            assertEquals(4, f.touches.size); assertEquals(1, f.submitted)
            assertTrue(f.attention.isEmpty()); assertTrue(f.view.callbacks.isEmpty())
            val attempts = requireNotNull(BraveCaptureTouchTrace.snapshot(f.view)).getJSONArray("attempts")
            assertEquals(listOf("add", "metrics_notice", "add", "ask"), (0 until attempts.length()).map { attempts.getJSONObject(it).getString("action") })
        }
    }
    @Test fun chooserCompletingDuringLateNoticeVerificationPreventsCloseAndAddRetry() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            f.view.poll(); f.view.respond("metrics_notice")
            assertEquals(f.uri, f.owner.choose(f.view, Params()))
            f.view.respond("metrics_notice")
            assertEquals("A supplied crop invalidates the pending notice action", 1, f.touches.size)
            assertNull(f.owner.choose(f.view, Params()))
            f.view.poll(); f.view.respond("ask"); f.view.respond("ask")
            assertEquals(2, f.touches.size); assertEquals(1, f.submitted)
            assertTrue(f.attention.isEmpty()); assertTrue(f.view.callbacks.isEmpty())
        }
    }
    @Test fun lateNoticeVerificationRefusesAClosedCropWithoutAnotherGestureOrChooser() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            f.view.poll(); f.view.respond("metrics_notice")
            f.upload.close(); f.view.respond("metrics_notice")
            assertEquals(1, f.touches.size); assertEquals(0, f.submitted)
            assertNull(f.owner.choose(f.view, Params()))
            assertEquals(1, f.attention.size); assertTrue(f.view.callbacks.isEmpty())
        }
    }
    @Test fun repeatedLateNoticeCannotCreateAThirdAddOrExtendTheOriginalDeadline() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice")
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice")
            assertEquals(4, f.touches.size); assertNull(f.owner.choose(f.view, Params()))
            f.view.poll(); f.view.respond("add")
            assertEquals("At most one Add retry is admitted", 4, f.touches.size)
            assertTrue(f.view.evaluations.isEmpty()); assertEquals(0, f.submitted)
            assertTrue(f.upload.canOffer(f.view.page, AskBraveBrowser.NAME))
            f.now = 25_000; f.view.poll()
            assertEquals(4, f.touches.size); assertEquals(0, f.submitted)
            assertEquals(1, f.attention.size); assertTrue(f.view.callbacks.isEmpty())
        }
    }
    @Test fun twoVerifiedNoticeAttemptsRetainFiveDistinctGestureRecordsThroughSubmission() {
        Fixture().use { f ->
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice")
            f.view.poll(); f.view.respond("metrics_notice"); f.view.respond("metrics_notice")
            assertEquals(3, f.touches.size); assertNull(f.owner.choose(f.view, Params()))
            f.view.poll(); f.view.respond("add"); f.view.respond("add")
            assertEquals(f.uri, f.owner.choose(f.view, Params()))
            assertNull(f.owner.choose(f.view, Params()))
            f.view.poll(); f.view.respond("ask"); f.view.respond("ask")
            assertEquals(5, f.touches.size); assertEquals(1, f.submitted)
            assertTrue(f.attention.isEmpty()); assertTrue(f.view.callbacks.isEmpty())
            val trace = requireNotNull(BraveCaptureTouchTrace.snapshot(f.view))
            assertEquals(5, trace.getInt("verifications"))
            val attempts = trace.getJSONArray("attempts")
            assertEquals(listOf("add", "metrics_notice", "metrics_notice", "add", "ask"), (0 until attempts.length()).map { attempts.getJSONObject(it).getString("action") })
        }
    }
}
