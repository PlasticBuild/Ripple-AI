package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.ui.components.TextNode
import com.plasticbuild.ripple.ui.components.Word
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Real native screen-tool control, chooser, token-owned sharing popup and
 * ScreenProcessing state machine. Local OCR input and the final online answer
 * are controlled; production image encoding and online JSON serialization run.
 * No HTTP or native inference. Opt in with -e screenMediaPrivacy true.
 */
@RunWith(AndroidJUnit4::class)
class ScreenMediaPrivacyInstrumentedTest {
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val prefix = "screen-media-${UUID.randomUUID()}-"
    private val preferenceNames = linkedSetOf<String>()
    private val report = JSONObject().put("passed", false)
    private val cases = JSONArray()
    private lateinit var isolated: Context
    private lateinit var image: Bitmap
    private val nodes = listOf(TextNode("synthetic-word", "HELLO", Rect(30, 35, 125, 65),
        listOf(Word("HELLO", 0, 0, 5, RectF(30f, 35f, 125f, 65f)))))
    private val captures = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    private var processor: ScreenProcessing? = null
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var control: Button? = null
    private var prepared = false

    @Before fun isolateTheSyntheticFrozenScreen() {
        assumeTrue("Explicit synthetic-device opt-in: -e screenMediaPrivacy true",
            InstrumentationRegistry.getArguments().getString("screenMediaPrivacy") == "true")
        isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return app.getSharedPreferences(prefix + name, mode)
            }
        }
        image = Bitmap.createBitmap(160, 100, Bitmap.Config.ARGB_8888)
        Canvas(image).apply {
            drawColor(Color.RED)
            drawRect(0f, 50f, 160f, 100f, Paint().apply { color = Color.BLUE })
            drawText("HELLO", 30f, 56f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 28f })
        }
        prepared = true
        report.put("scope", "Actual native screen controls/popups and ScreenProcessing; injected local OCR and final provider answer; production frozen-image encoding and JSON; no network or native inference")
            .put("externalProviderContacts", 0).put("cases", cases)
    }

    @After fun keepEvidenceAndReleaseTheSyntheticCapture() {
        if (!prepared) return
        try {
            report.put("selector", testName.methodName).put("capturedOnlineRequests", captures.size)
            if (InstrumentationRegistry.getArguments().getString("captureTestScreen") == "true") instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                try { File(app.getExternalFilesDir(null), "ripple128-screen-media-${testName.methodName}-ui.png")
                    .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
            }
            File(app.getExternalFilesDir(null), "ripple128-screen-media-${testName.methodName}.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "SCREEN_MEDIA_PRIVACY $report\n") })
        } finally {
            closeController()
            synchronized(preferenceNames) { preferenceNames.forEach { app.deleteSharedPreferences(prefix + it) } }
            image.recycle()
        }
    }

    @Test fun copyAndTranslateCancelDismissAndDescriptionKeepExistingLocalResults() = verified {
        for (translation in listOf(false, true)) {
            launchController(translation)
            val current = requireNotNull(processor)
            awaitPrompt()
            val staleToken = onMain { requireNotNull(current.state.value.mediaConsentToken) }
            assertTrue(captures.isEmpty())
            assertLocalResults(current)
            pressNativeBack()
            await("Cancel must settle to local results") { current.state.value.mediaUseLocalResults && current.state.value.mediaConsentToken == null && !current.state.value.preparing }
            assertLocalResults(current)

            reopenOnlineChoice(translation)
            awaitPrompt()
            onMain { current.chooseOnlineMedia(OnlineMediaMode.ERASE_METADATA.key, staleToken) }
            assertNotEquals(staleToken, onMain { current.state.value.mediaConsentToken })
            assertTrue("A revoked screen popup cannot approve a newer request", captures.isEmpty())
            pressNativeBack()
            await("Back dismissal must settle to local results") { current.state.value.mediaUseLocalResults && current.state.value.mediaConsentToken == null }
            assertLocalResults(current)

            reopenOnlineChoice(translation)
            awaitPrompt()
            onView(withContentDescription("Screen Send Local AI description")).inRoot(isPlatformPopup()).perform(scrollTo(), click())
            await("Description must retain local screen results") { current.state.value.mediaUseLocalResults && current.state.value.mediaConsentToken == null }
            assertTrue(current.state.value.detail.orEmpty().contains("kept on this device"))
            assertLocalResults(current)
            assertTrue("Neither a description choice nor cancellation may invoke an online screen request", captures.isEmpty())
            assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(isolated))
            cases.put(JSONObject().put("tool", if (translation) "Translate" else "Copy Text")
                .put("cancelKeptLocalResults", true).put("backKeptLocalResults", true).put("descriptionKeptLocalResults", true)
                .put("staleApprovalRejected", true).put("onlineRequests", 0))
            closeController()
        }
    }

    @Test fun copyAndTranslateEraseSendsOneFrozenCleanImageAndNewLanguageNeedsAnotherChoice() = verified {
        for (translation in listOf(false, true)) {
            val before = captures.size
            launchController(translation)
            val current = requireNotNull(processor)
            awaitPrompt()
            val firstToken = onMain { current.state.value.mediaConsentToken }
            assertEquals(before, captures.size)
            approveErase()
            await("Approved screen request must complete") { captures.size == before + 1 && !current.state.value.preparing && current.result() != null }
            assertFrozenCleanImage(captures[before].second)
            assertEquals("en", captures[before].first)
            onMain { repeat(3) { current.refreshNetwork() } }
            instrumentation.waitForIdleSync()
            assertEquals("A completed choice cannot create an automatic upload loop", before + 1, captures.size)
            onMain { current.languages("auto", "de") }
            awaitPrompt()
            assertNotEquals("The changed language must have a new choice token", firstToken, onMain { current.state.value.mediaConsentToken })
            assertEquals("Changing language cannot reuse a consumed photo approval", before + 1, captures.size)
            approveErase()
            await("New language request must complete only after the second choice") { captures.size == before + 2 && !current.state.value.preparing }
            assertEquals("de", captures[before + 1].first)
            assertFrozenCleanImage(captures[before + 1].second)
            assertEquals("One-time Erase cannot replace the saved Description default", OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(isolated))
            assertTrue(OnlineMediaSettings.askEveryTime(isolated))
            assertEquals("The original capture remains available", Color.RED, image.getPixel(10, 10))
            assertEquals(Color.BLUE, image.getPixel(10, 90))
            cases.put(JSONObject().put("tool", if (translation) "Translate" else "Copy Text")
                .put("requests", 2).put("newLanguageRequiredFreshChoice", true)
                .put("firstImageSha256", sha256(captures[before].second)).put("secondImageSha256", sha256(captures[before + 1].second)))
            closeController()
        }
    }

    @Test fun headlessDirectScreenProviderCannotBypassAskingOrLocalDescription() = verified {
        OnlineMediaSettings.setMode(isolated, OnlineMediaMode.ERASE_METADATA)
        OnlineMediaSettings.setAskEveryTime(isolated, true)
        // A deliberately absent provider guarantees that even a broken policy
        // regression cannot contact a real provider during this assertion.
        val askFailure = runCatching { runBlocking {
            ProviderScreenProcessor.process(isolated, "custom_missing", nodes, image, "auto", "en", true, false, false, sessionOptIn = true)
        } }.exceptionOrNull()
        assertTrue(askFailure is IOException)
        assertTrue("Ask must fail closed before resolving the absent provider", askFailure?.message.orEmpty().contains("Photo sharing was cancelled"))
        val descriptionFailure = runCatching { runBlocking {
            ProviderScreenProcessor.process(isolated, "custom_missing", nodes, image, "auto", "en", false, true, false, sessionOptIn = true,
                mediaRequest = OnlineMediaRequest(isolated, OnlineMediaMode.LOCAL_DESCRIPTION))
        } }.exceptionOrNull()
        assertTrue(descriptionFailure is IOException)
        assertTrue(descriptionFailure?.message.orEmpty().contains("keeps this screen", true))
        val approvedFailure = runCatching { runBlocking {
            ProviderScreenProcessor.process(isolated, "custom_missing", nodes, image, "auto", "en", true, false, false, sessionOptIn = true,
                mediaRequest = OnlineMediaRequest(isolated, OnlineMediaMode.ERASE_METADATA))
        } }.exceptionOrNull()
        assertTrue("Explicit Erase must reach ordinary provider validation", approvedFailure?.message.orEmpty().contains("removed", true))
        assertTrue(captures.isEmpty())
        assertEquals("HELLO", nodes.single().fullText)
        report.put("headlessAskBlockedBeforeProviderLookup", true).put("descriptionKeptScreenLocal", true)
            .put("explicitEraseReachedProviderValidation", true)
    }

    private fun launchController(translation: Boolean) {
        closeController()
        OnlineMediaSettings.setMode(isolated, OnlineMediaMode.LOCAL_DESCRIPTION)
        OnlineMediaSettings.setAskEveryTime(isolated, true)
        ChatRoutingSettings.setLocalOnly(isolated, false)
        ProcessingSettings.setPreferred(isolated, if (translation) ProcessingMode.LOCAL else ProcessingMode.ONLINE)
        ProcessingSettings.setTranslationPreferred(isolated, if (translation) ProcessingMode.ONLINE else ProcessingMode.LOCAL)
        val launched = ActivityScenario.launch(ComponentActivity::class.java)
        scenario = launched
        launched.onActivity { host ->
            val current = ScreenProcessing(isolated, image, { nodes }, { true },
                request = { input, frozen, source, target ->
                    assertSame("The request must use this capture's frozen image", image, frozen)
                    val attachment = LumoAttachments.fromBitmap(frozen)
                    try {
                        val payload = OnlineScreenProtocol.payload(input, attachment.images.single().jpeg, source, target,
                            copyEnabled = !translation, translationEnabled = translation)
                        val data = payload.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(1)
                            .getJSONObject("image_url").getString("url").substringAfter(";base64,")
                        captures += target to Base64.decode(data, Base64.NO_WRAP)
                        OnlineScreenResult(input, emptyList(), emptyList(), source, target)
                    } finally { attachment.discard() }
                }, warm = { _, _ -> })
            processor = current
            val layout = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 80, 24, 24)
                addView(TextView(host).apply { text = "SYNTHETIC LOCAL SCREEN RESULT: HELLO"; contentDescription = "Synthetic local screen result" })
            }
            control = current.control(host, translation).also { layout.addView(it) }
            host.setContentView(layout)
            current.start()
        }
    }

    private fun reopenOnlineChoice(translation: Boolean) {
        onMain { requireNotNull(control).performClick() }
        onView(withContentDescription("Use Lumo for ${if (translation) "translation" else "Copy Text"} this capture"))
            .inRoot(isPlatformPopup()).perform(click())
    }
    private fun awaitPrompt() {
        await("Screen photo choice must be shown before any upload") { requireNotNull(processor).state.value.mediaConsentToken != null }
        onView(withContentDescription("Screen photo sharing choices")).inRoot(isPlatformPopup()).check(matches(isDisplayed()))
        onView(withText("Share screen")).inRoot(isPlatformPopup()).check(matches(isDisplayed()))
    }
    private fun approveErase() {
        onView(withContentDescription("Screen Erase metadata")).inRoot(isPlatformPopup()).perform(scrollTo(), click())
    }
    /** Dispatch to the focused popup instead of asking Espresso to focus the underlying host. */
    private fun pressNativeBack() {
        val downAt = SystemClock.uptimeMillis()
        assertTrue(instrumentation.uiAutomation.injectInputEvent(KeyEvent(downAt, downAt, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true))
        assertTrue(instrumentation.uiAutomation.injectInputEvent(KeyEvent(downAt, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true))
        instrumentation.waitForIdleSync()
    }
    private fun assertLocalResults(current: ScreenProcessing) {
        assertSame(nodes, onMain { current.copyNodes(nodes) })
        assertEquals("HELLO", nodes.single().fullText)
        // Espresso's focused root is the popup while consent is pending. Inspect
        // the native result view once the popup releases its window focus.
        if (onMain { current.state.value.mediaConsentToken == null })
            onView(withContentDescription("Synthetic local screen result")).check(matches(withText("SYNTHETIC LOCAL SCREEN RESULT: HELLO")))
    }
    private fun assertFrozenCleanImage(bytes: ByteArray) {
        assertArrayEquals(bytes, PhotoUploadPrivacy.scrubJpeg(bytes))
        val exif = ExifInterface(ByteArrayInputStream(bytes))
        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE)); assertNull(exif.getAttribute(ExifInterface.TAG_MAKE))
        val decoded = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(160, decoded.width); assertEquals(100, decoded.height)
            assertTrue(Color.red(decoded.getPixel(10, 10)) > 200)
            assertTrue(Color.blue(decoded.getPixel(10, 90)) > 200)
        } finally { decoded.recycle() }
    }
    private fun closeController() {
        onMain { processor?.close(); processor = null }
        scenario?.close(); scenario = null; control = null
    }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (!onMain(condition)) {
            if (SystemClock.uptimeMillis() >= deadline) fail(message)
            SystemClock.sleep(20)
        }
        instrumentation.waitForIdleSync()
    }
    private fun <T> onMain(block: () -> T): T {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }
    private inline fun verified(block: () -> Unit) { block(); report.put("passed", true) }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
}
