package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Real composer, box pixels and Activity foreground pause. Opt in with -e objectDetectionUi true.
 * Two cases isolate UI output; the third dispatches the real bundled model on a licensed public cat photo.
 */
@RunWith(AndroidJUnit4::class)
class ObjectDetectionInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var activity: ComponentActivity? = null
    private var focusManager: FocusManager? = null
    private var chat: LumoConversation? = null
    private var attachment: LumoAttachment? = null
    private val prefix = "object-tool-${UUID.randomUUID()}-"
    private val preferences = linkedSetOf<String>()

    @Before fun optIn() {
        assumeTrue("Pass -e objectDetectionUi true for composer/box/foreground tests",
            InstrumentationRegistry.getArguments().getString("objectDetectionUi") == "true")
    }
    @After fun cleanup() {
        try { scenario?.close(); instrumentation.runOnMainSync { chat?.close() } }
        finally { attachment?.discard(); preferences.forEach { context.deleteSharedPreferences(prefix + it) } }
    }
    private fun result(bitmap: Bitmap) = ObjectDetectionResult(bitmap.width, bitmap.height,
        listOf(ObjectDetectionBox("person", .91f, .1f, .1f, .4f, .9f),
            ObjectDetectionBox("dog", .82f, .5f, .2f, .9f, .8f)), 18L, 9L)
    private fun launch(photo: Bitmap? = null, detector: (suspend (Context, Bitmap) -> ObjectDetectionResult)? = null) {
        val hostScenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario = hostScenario
        hostScenario.onActivity { host ->
            activity = host
            val isolated = object : ContextWrapper(host) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    preferences += name
                    return host.getSharedPreferences(prefix + name, mode)
                }
            }
            isolated.getSharedPreferences("circle_custom", 0).edit()
                .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).putBoolean("chat_history_saving", false).commit()
            val owner = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LUMO,
                completion = ChatCompletionBackend { _, _, _, _, _ -> error("Object detector must bypass the selected AI") },
                objectDetector = detector)
            chat = owner
            host.setContent {
                val currentFocusManager = LocalFocusManager.current
                SideEffect { focusManager = currentFocusManager }
                CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { Surface(Modifier.fillMaxSize()) {
                    LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null, home = true, conversationOverride = owner)
                } }
            } }
        }
        val bitmap = photo ?: Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        attachment = try { runBlocking { LumoAttachments.fromBitmap(bitmap,
            if (photo == null) "Synthetic object photo" else "Published Chelsea cat fixture") } } finally { bitmap.recycle() }
        assertTrue(runBlocking { requireNotNull(chat).stageAttachment { requireNotNull(attachment) } })
    }
    private fun send() {
        compose.onNode(hasSetTextAction()).performTextInput("detect objects in this photo")
        compose.onNodeWithContentDescription("Send message").performClick()
    }
    private fun waitForReply() = compose.waitUntil(8_000) { onMain {
        chat?.let { !it.busy && it.messages.lastOrNull()?.role == "assistant" } == true
    } }
    /** Real focus, IME and pointer actions settle the same layout a person inspects. */
    private fun prepareInspection() {
        onMain {
            val host = requireNotNull(activity)
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(host.window.decorView)
            val imeVisible = insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            focusManager?.clearFocus(force = true); host.currentFocus?.clearFocus()
            if (imeVisible) {
                androidx.core.view.WindowCompat.getInsetsController(host.window, host.window.decorView)
                    .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
                host.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    .hideSoftInputFromWindow(host.window.decorView.windowToken, 0)
            }
        }
        compose.waitUntil(8_000) { onMain {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(requireNotNull(activity).window.decorView)
            insets != null && !insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) &&
                insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom == 0
        } }
        compose.waitForIdle()
        // A real DOWN tells the chat that the user is inspecting history. Programmatic
        // scrolling alone can be undone by its pending follow-latest layout effect.
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(durationMillis = 250) }
        compose.waitForIdle()
    }
    private fun retainFailure(stage: String, check: () -> Unit) {
        try { check() }
        catch (failure: Throwable) {
            runCatching {
                val directory = File(context.filesDir, "validation").apply { mkdirs() }
                val report = JSONObject().put("stage", stage).put("error", failure.toString())
                onMain {
                    val host = activity
                    val insets = host?.let { androidx.core.view.ViewCompat.getRootWindowInsets(it.window.decorView) }
                    report.put("imeVisible", insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()))
                        .put("imeBottom", insets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom)
                        .put("windowWidth", host?.window?.decorView?.width).put("windowHeight", host?.window?.decorView?.height)
                }
                report.put("semantics", runCatching { compose.onRoot(useUnmergedTree = true).printToString(maxDepth = 18).take(32_000) }
                    .getOrElse { "Unavailable: $it" })
                report.put("titleBounds", runCatching { compose.onNodeWithText("Object detector · On device").fetchSemanticsNode().boundsInRoot.toString() }
                    .getOrElse { "Unavailable: $it" })
                report.put("imageBounds", runCatching { compose.onNodeWithTag("object-detector-image").fetchSemanticsNode().boundsInRoot.toString() }
                    .getOrElse { "Unavailable: $it" })
                val screenshot = instrumentation.uiAutomation.takeScreenshot()
                if (screenshot != null) try {
                    val png = File(directory, "ripple126-object-ui-failure-$stage.png")
                    png.outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    report.put("failurePng", png.name)
                } finally { screenshot.recycle() }
                File(directory, "ripple126-object-ui-failure-$stage.json").writeText(report.toString(2))
                instrumentation.sendStatus(0, Bundle().apply { putString("objectDetectionUiFailure", "Preserved failed frame and semantics: $stage") })
            }
            throw failure
        }
    }
    @Test fun currentPhotoRoutesToLocalToolAndPaintsBoxesWithLabelsUnderLocalOnly() = retainFailure("synthetic") {
        val calls = AtomicInteger()
        launch { _, bitmap -> calls.incrementAndGet(); result(bitmap) }
        val original = requireNotNull(attachment).images.single(); val jpeg = original.jpeg
        send(); waitForReply(); prepareInspection()
        compose.onNodeWithTag("object-detector-card").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Object detector · On device").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("object-detector-labels").assertTextEquals("1. person · 91%\n2. dog · 82%")
        val imageNode = compose.onNodeWithTag("object-detector-image").performScrollTo().assertIsDisplayed()
        val pixels = imageNode.captureToImage().toPixelMap()
        val edge = pixels[(pixels.width * .1f).toInt(), (pixels.height * .5f).toInt()]
        assertTrue("A visible contrasting rectangle must cover the green photo at the normalized left edge",
            (edge.red > .65f && edge.green > .65f && edge.blue > .65f) ||
                (edge.red < .25f && edge.green < .25f && edge.blue < .25f))
        compose.runOnIdle {
            val owner = requireNotNull(chat)
            assertEquals(1, calls.get()); assertNull(owner.error); assertNull(owner.onlineConsentPending)
            assertEquals(listOf(ObjectDetectionRequest.TOOL), owner.messages.last().tools)
            assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
            assertTrue(owner.messages.last().attachments.single().images.isEmpty())
            assertSame(original, ObjectDetectionRequest.sourceImage(ObjectDetectionRequest.card(owner.messages.last().attachments.single())!!, owner.messages))
            assertEquals(jpeg, original.jpeg); assertFalse(original.preview!!.isRecycled)
        }
        instrumentation.sendStatus(0, Bundle().apply { putString("objectDetectionUi", "current-turn local dispatch; actual box edge pixels and numbered labels; original JPEG retained; no selected-provider call") })
    }
    @Test fun actualActivityPauseRequiresExplicitRetryAndPreservesSubmittedPhoto() = retainFailure("pause-retry") {
        val entered = CompletableDeferred<Unit>(); val calls = AtomicInteger()
        launch { _, bitmap ->
            if (calls.incrementAndGet() == 1) { entered.complete(Unit); awaitCancellation() }
            result(bitmap)
        }
        send(); compose.waitUntil(8_000) { entered.isCompleted }
        val sourceId = onMain { requireNotNull(chat).messages.first().id }
        requireNotNull(scenario).moveToState(Lifecycle.State.CREATED)
        compose.waitUntil(8_000) { onMain { chat?.let { !it.busy && !it.objectDetectionActive } == true } }
        requireNotNull(scenario).moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertEquals("Returning to the Activity must not repeat detection", 1, calls.get())
        compose.onNodeWithText("Object detection paused. Tap Retry to continue.").assertIsDisplayed()
        compose.onNodeWithText("Retry", useUnmergedTree = true).performClick(); waitForReply(); prepareInspection()
        compose.onNodeWithTag("object-detector-card").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            val owner = requireNotNull(chat)
            assertEquals(2, calls.get()); assertEquals(1, owner.submitted); assertEquals(sourceId, owner.messages.first().id)
            assertSame(attachment, owner.messages.first().attachments.single()); assertNull(owner.retryNotice)
            assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
        }
    }
    @Test fun actualBundledDetectorThroughComposerProducesCatCardAndRenderedBoxes() = retainFailure("real-native") {
        val fixture = instrumentation.context.assets.open("object_detection_benchmark/chelsea.png").use(BitmapFactory::decodeStream)
        requireNotNull(fixture)
        launch(photo = fixture) // Null engine override: the production chat invokes LocalObjectDetector.
        val original = requireNotNull(attachment).images.single(); val jpeg = original.jpeg
        val sourcePixel = original.preview!!.getPixel(20, 20)
        val started = SystemClock.elapsedRealtime()
        send(); waitForReply()
        val responseMs = SystemClock.elapsedRealtime() - started
        var sourceMessageId = ""
        val card = onMain {
            val owner = requireNotNull(chat)
            assertNull(owner.error); assertNull(owner.onlineConsentPending)
            assertEquals(listOf(ObjectDetectionRequest.TOOL), owner.messages.last().tools)
            assertEquals(RequestPhase.COMPLETED, owner.messages.first().request!!.phase)
            assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), owner.messages.first().request!!.events.map { it.phase })
            val sourceMessage = owner.messages.single { it.role == "user" }
            val savedCard = ObjectDetectionRequest.card(owner.messages.last().attachments.single())!!
            assertEquals(sourceMessage.id, savedCard.sourceMessageId)
            assertEquals(0, savedCard.attachmentIndex); assertEquals(0, savedCard.imageIndex)
            assertSame(original, sourceMessage.attachments.single().images.single())
            assertSame(original, ObjectDetectionRequest.sourceImage(savedCard, owner.messages))
            sourceMessageId = sourceMessage.id
            savedCard
        }
        assertTrue("The real detector must recognize the public cat fixture", card.result.boxes.any { it.label == "cat" })
        assertEquals(0, LocalObjectDetector.activeSessions)
        prepareInspection()
        compose.onNodeWithTag("object-detector-card").performScrollTo().assertIsDisplayed()
        // A photo card and the following summary can exceed the IME-reduced viewport.
        // Scroll each real visible target into view rather than aligning the entire card's bottom.
        compose.onNodeWithText("Object detector · On device").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("object-detector-labels").assertTextContains("cat", substring = true)
        val imageNode = compose.onNodeWithTag("object-detector-image").performScrollTo().assertIsDisplayed()
        val imageLayout = imageNode.fetchSemanticsNode()
        assertTrue("Entire measured photo width must be visible", imageLayout.boundsInRoot.width >= imageLayout.size.width - 1f)
        assertTrue("Entire measured photo height must be visible", imageLayout.boundsInRoot.height >= imageLayout.size.height - 1f)
        val rendered = imageNode.captureToImage()
        assertTrue("Capture must retain the full measured photo width", abs(rendered.width - imageLayout.size.width) <= 1)
        assertTrue("Capture must retain the full measured photo height", abs(rendered.height - imageLayout.size.height) <= 1)
        assertEquals("Capture must keep the original photo aspect", card.result.width.toDouble() / card.result.height,
            rendered.width.toDouble() / rendered.height, .01)
        val pixels = rendered.toPixelMap()
        val box = card.result.boxes.first { it.label == "cat" }
        val samples = listOf(.2f, .4f, .6f, .8f).flatMap { fraction ->
            val x = box.left + (box.right - box.left) * fraction
            val y = box.top + (box.bottom - box.top) * fraction
            listOf(box.left to y, box.right to y, x to box.top, x to box.bottom)
        }
        val contrastingSamples = samples.count { (x, y) ->
            val px = (x * pixels.width).toInt().coerceIn(0, pixels.width - 1)
            val py = (y * pixels.height).toInt().coerceIn(0, pixels.height - 1)
            val renderedPixel = pixels[px, py]
            val preview = original.preview!!
            val input = preview.getPixel((x * preview.width).toInt().coerceIn(0, preview.width - 1),
                (y * preview.height).toInt().coerceIn(0, preview.height - 1))
            val difference = abs(renderedPixel.red - Color.red(input) / 255f) +
                abs(renderedPixel.green - Color.green(input) / 255f) + abs(renderedPixel.blue - Color.blue(input) / 255f)
            val stroke = (renderedPixel.red > .8f && renderedPixel.green > .8f && renderedPixel.blue > .8f) ||
                (renderedPixel.red < .2f && renderedPixel.green < .2f && renderedPixel.blue < .2f)
            stroke && difference > .35f
        }
        assertTrue("Actual cat-box edges must contrast with the unchanged source photo", contrastingSamples >= 3)
        assertFalse(original.preview!!.isRecycled); assertEquals(sourcePixel, original.preview!!.getPixel(20, 20))
        assertEquals(jpeg, original.jpeg)
        val directory = File(context.filesDir, "validation").apply { mkdirs() }
        val png = File(directory, "ripple126-object-detection-chat.png")
        png.outputStream().use { assertTrue(rendered.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val sourceJpeg = File(directory, "ripple126-object-detection-chat-source.jpg")
        val sourceBytes = Base64.decode(jpeg, Base64.DEFAULT)
        sourceJpeg.writeBytes(sourceBytes)
        val sourceSha256 = MessageDigest.getInstance("SHA-256").digest(sourceBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val report = JSONObject().put("realNative", true).put("currentTurnOnly", true).put("localOnly", true)
            .put("fixture", "object_detection_benchmark/chelsea.png").put("llmCalled", false)
            .put("tool", ObjectDetectionRequest.TOOL).put("requestPhase", "COMPLETED")
            .put("toolPhases", JSONArray(listOf("STARTED", "SUCCEEDED")))
            .put("sourcePreviewRetained", true).put("sourceJpegUnchanged", true)
            .put("sourceMessageId", sourceMessageId).put("sourceAttachmentIndex", 0).put("sourceImageIndex", 0)
            .put("sourceImageReferenceMatchesCard", true).put("sourceJpegFile", sourceJpeg.name).put("sourceJpegSha256", sourceSha256)
            .put("activeSessionsAfter", LocalObjectDetector.activeSessions).put("responseMs", responseMs)
            .put("elapsedMs", card.result.elapsedMs).put("inferenceMs", card.result.inferenceMs)
            .put("boundsPixelsVerified", true).put("contrastingEdgeSamples", contrastingSamples)
            .put("completeImageVisible", true).put("capturedImageWidth", rendered.width).put("capturedImageHeight", rendered.height)
            .put("measuredImageWidth", imageLayout.size.width).put("measuredImageHeight", imageLayout.size.height)
            .put("png", png.name).put("result", JSONObject(ObjectDetectionRequest.attachment(card).text!!))
        File(directory, "ripple126-object-detection-chat.json").writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("objectDetectionUi", "real bundled detector through composer: cat card, source retained, contrasting painted boxes; report=${directory.name}/${png.name}") })
    }
    private fun <T> onMain(action: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = action() }
        @Suppress("UNCHECKED_CAST") return value as T
    }
}
