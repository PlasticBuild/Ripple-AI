package com.plasticbuild.ripple

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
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
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Real in-app edits of generated, non-sensitive PDFs. Only external viewer/share
 * and Android's document destination selection are intercepted; parsing, editing,
 * returning an attachment, rendering and export writes use production code.
 * Opt in with -e pdfEditing true. No website, microphone, model or private file.
 */
@RunWith(AndroidJUnit4::class)
class PdfEditingInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val prefix = "pdf-edit-${UUID.randomUUID()}-"
    private val originalPreferences = linkedMapOf<String, Any?>()
    private val isolatedPreferences = linkedSetOf<String>()
    private val providerCalls = AtomicInteger()
    private val websites = CopyOnWriteArrayList<Intent>()
    private val opened = CopyOnWriteArrayList<Intent>()
    private val shared = CopyOnWriteArrayList<Intent>()
    private val saveRequests = CopyOnWriteArrayList<Intent>()
    private val report = JSONObject().put("passed", false)
    private val generated = JSONArray()
    private var monitor: Instrumentation.ActivityMonitor? = null
    private var scenario: ActivityScenario<out Activity>? = null
    private var hostActivity: ComponentActivity? = null
    private var focusManager: FocusManager? = null
    private var chat: LumoConversation? = null
    private var assistant: AssistantActivity? = null
    private var assistantUrl: String? = null
    private var invocation: String? = null
    private var prepared = false
    private lateinit var temporary: File
    private lateinit var exportDestination: File
    private lateinit var exportUri: Uri
    private lateinit var fixture: File
    private lateinit var fixtureBytes: ByteArray

    @Before fun prepareSyntheticPdfEnvironment() {
        assumeTrue("Pass -e pdfEditing true on the synthetic AVD",
            InstrumentationRegistry.getArguments().getString("pdfEditing") == "true")
        val settings = mapOf(AssistantPreferences.VOICE_KEY to false, AssistantPreferences.SPEAK_KEY to false,
            AssistantPreferences.ACTIONS_KEY to false, ChatRoutingSettings.LOCAL_ONLY_KEY to true,
            "chat_history_saving" to false, "snapshot_history_enabled" to false,
            "user_memory_enabled" to false, "local_ai_fusion" to false)
        val preferences = context.getSharedPreferences("circle_custom", 0)
        settings.keys.forEach { originalPreferences[it] = preferences.all[it] }
        val edit = preferences.edit()
        settings.forEach { (key, value) -> edit.putBoolean(key, value) }
        assertTrue(edit.commit())
        prepared = true
        PDFBoxResourceLoader.init(context)
        temporary = File(context.cacheDir, prefix).apply { assertTrue(mkdirs()) }
        fixtureBytes = instrumentation.context.assets.open("pdf-workspace/ripple127-synthetic-input.pdf").use { it.readBytes() }
        assertEquals("Independent ReportLab fixture must retain its original bytes",
            "eb6202d706e8d48b23a0655103e099b75d9f516fe57c961191b71fdd8eaafc36", sha256(fixtureBytes))
        fixture = File(temporary, "synthetic-input.pdf").apply { writeBytes(fixtureBytes) }
        exportDestination = File(temporary, "selected-export-destination.pdf").apply { assertTrue(createNewFile()) }
        exportUri = uri(exportDestination)
        monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                @Suppress("DEPRECATION")
                val target = if (intent.action == Intent.ACTION_CHOOSER)
                    intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: intent else intent
                when {
                    target.action == Intent.ACTION_VIEW && target.data?.scheme in setOf("http", "https") -> websites += Intent(target)
                    target.action == Intent.ACTION_VIEW && target.type == "application/pdf" -> opened += Intent(target)
                    target.action == Intent.ACTION_SEND && target.type == "application/pdf" -> shared += Intent(target)
                    target.action == Intent.ACTION_CREATE_DOCUMENT && target.type == "application/pdf" -> {
                        saveRequests += Intent(target)
                        return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(exportUri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                    }
                    else -> return null
                }
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }.also(instrumentation::addMonitor)
        report.put("inputSha256", sha256(fixtureBytes)).put("fixtureProducer", "ReportLab; independent of the editing library")
            .put("phoneActionsEnabled", false).put("localOnly", true)
    }

    @After fun restoreSyntheticPdfEnvironment() {
        if (!prepared) return
        try {
            if (::fixture.isInitialized) assertArrayEquals("The source PDF must never be overwritten", fixtureBytes, fixture.readBytes())
            report.put("selector", testName.methodName).put("providerCalls", providerCalls.get())
                .put("websiteIntentCount", websites.size).put("openIntentCount", opened.size)
                .put("shareIntentCount", shared.size).put("saveDestinationSelections", saveRequests.size)
                .put("generatedPdfs", generated)
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                try {
                    File(context.getExternalFilesDir(null), "ripple128-pdf-${testName.methodName}-ui.png")
                        .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
            }
            File(context.getExternalFilesDir(null), "ripple128-pdf-${testName.methodName}.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "LOCAL_PDF_EDITING $report\n") })
        } finally {
            scenario?.close()
            onMain {
                chat?.close()
                assistantUrl?.let(LumoSupport::closeAssistant)
                invocation?.let(AssistantLaunchCapture::close)
            }
            monitor?.let(instrumentation::removeMonitor)
            val edit = context.getSharedPreferences("circle_custom", 0).edit()
            originalPreferences.forEach { (key, value) -> when (value) {
                null -> edit.remove(key)
                is Boolean -> edit.putBoolean(key, value)
                is String -> edit.putString(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
            } }
            assertTrue(edit.commit())
            isolatedPreferences.forEach { context.deleteSharedPreferences(prefix + it) }
            // Delete only the known synthetic files in this invocation's cache directory.
            if (::temporary.isInitialized) temporary.listFiles()?.forEach { assertTrue(it.isFile && it.delete()) }
            if (::temporary.isInitialized) assertTrue(temporary.delete())
        }
    }

    @Test fun editPdfChipExplainsActualCapabilitiesWithoutModelOrBrowser() = verified {
        launchComposer()
        compose.onNodeWithText("PDF tools").performClick()
        compose.waitUntil(8_000) { onMain { requireNotNull(chat).messages.lastOrNull()?.role == "assistant" } }
        val answer = onMain { requireNotNull(chat).messages.last().text }
        assertTrue("Help must ask for the source PDF", answer.contains("attach", true))
        assertTrue("Help must describe supported local operations", answer.contains("rotate", true) && answer.contains("merge", true))
        assertTrue("Help must describe a returned PDF", answer.contains("PDF"))
        assertFalse("Help cannot promise arbitrary source-text editing", answer.contains("replace any text", true))
        assertTrue(onMain { requireNotNull(chat).messages.all { it.attachments.isEmpty() } })
        prepareInspection()
        compose.onNodeWithText(answer).performScrollTo().assertIsDisplayed()
        assertNoModelOrWebsite()
        report.put("capabilitiesReply", answer)
    }

    @Test fun composerReturnsEditedPdfAndOpenSaveShareUseTheActualResultBytes() = verified {
        launchComposer()
        stage(fixture)
        sendFromComposer("Extract PDF pages 2,1")
        val first = resultAttachment()
        inspectPdf("extract-reordered", first, listOf("RIPPLE127PAGETWO", "RIPPLE127PAGEONE"))
        prepareInspection()
        resultAction("local-pdf-open").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("local-pdf-preview-page").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Page 1 of 2").assertIsDisplayed()
        assertTrue("Open PDF must stay inline rather than launch a provider", opened.isEmpty())
        compose.onNodeWithTag("local-pdf-preview-close").performScrollTo().performClick()
        compose.onNodeWithTag("local-pdf-preview").assertDoesNotExist()
        resultAction("local-pdf-share").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(8_000) { shared.size == 1 }
        @Suppress("DEPRECATION")
        val shareUri = shared.single().getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        assertNotNull("Share must attach the actual result URI", shareUri)
        assertGrantedPdf(shared.single(), requireNotNull(first.pdf).bytes, shareUri)
        resultAction("local-pdf-save").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(8_000) { saveRequests.size == 1 && exportDestination.readBytes().contentEquals(requireNotNull(first.pdf).bytes) }
        val saveIntent = saveRequests.single()
        report.put("saveIntent", JSONObject().put("action", saveIntent.action).put("mimeType", saveIntent.type)
            .put("requestedFilename", saveIntent.getStringExtra(Intent.EXTRA_TITLE)))
            .put("savedResultSha256", sha256(exportDestination.readBytes())).put("saveWritesVerified", true)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, saveIntent.action)
        assertEquals("application/pdf", saveIntent.type)
        assertEquals("Save must request the edited attachment's filename", first.name, saveIntent.getStringExtra(Intent.EXTRA_TITLE))
        assertArrayEquals(requireNotNull(first.pdf).bytes, exportDestination.readBytes())
        // A follow-up must use the most recent returned PDF, without restaging the input.
        sendFromComposer("Delete PDF page 2")
        val followUp = resultAttachment()
        inspectPdf("delete-follow-up", followUp, listOf("RIPPLE127PAGETWO"))
        assertFalse(requireNotNull(first.pdf).bytes.contentEquals(requireNotNull(followUp.pdf).bytes))
        assertTrue(onMain { requireNotNull(chat).stagedAttachments.isEmpty() })
        assertNoModelOrWebsite()
    }

    @Test fun composerAddsRequestedTextWhilePreservingBothOriginalPages() = verified {
        launchComposer()
        stage(fixture)
        sendFromComposer("Add text \"APPROVED128\" to PDF page 1")
        val result = resultAttachment()
        val pages = inspectPdf("add-text", result, listOf("RIPPLE127PAGEONE", "RIPPLE127PAGETWO"))
        assertEquals(1, Regex("APPROVED128").findAll(pages[0]).count())
        assertFalse(pages[1].contains("APPROVED128"))
        pages.forEach { assertTrue("Adding text must retain original source content", it.contains("RIPPLE127ORIGINAL")) }
        assertNoModelOrWebsite()
    }

    @Test fun composerMergesTwoPickedPdfSourcesInTheirOriginalOrder() = verified {
        launchComposer()
        val second = File(temporary, "second-synthetic-document.pdf")
        val document = PdfDocument()
        try {
            val page = document.startPage(PdfDocument.PageInfo.Builder(612, 792, 1).create())
            page.canvas.drawColor(Color.WHITE)
            page.canvas.drawText("SECOND_DOCUMENT_MARKER", 54f, 100f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 24f })
            document.finishPage(page)
            second.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        val secondBefore = second.readBytes()
        stage(fixture); stage(second)
        sendFromComposer("Merge these PDFs")
        inspectPdf("merged", resultAttachment(), listOf("RIPPLE127PAGEONE", "RIPPLE127PAGETWO", "SECOND_DOCUMENT_MARKER"))
        assertArrayEquals(secondBefore, second.readBytes())
        assertNoModelOrWebsite()
    }

    @Test fun actualAssistantEditsTheAttachedPdfWithPhoneActionsOff() = verified {
        launchAssistant()
        val conversation = onMain { requireNotNull(assistantUrl?.let(LumoSupport::conversation)) }
        onMain {
            // A fail-fast provider seam observes accidental model routing; PDF
            // parsing, editing and returned file creation remain fully real.
            LumoConversation::class.java.getDeclaredField("completion").apply { isAccessible = true }
                .set(conversation, failIfProviderCalled())
        }
        assertTrue(runBlocking { conversation.stageFile(context, uri(fixture)) })
        compose.runOnUiThread {
            val method = AssistantActivity::class.java.getDeclaredMethod("submitRequest", String::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            assertEquals(true, method.invoke(requireNotNull(assistant), "Rotate PDF page 1 clockwise", true))
        }
        compose.waitUntil(30_000) { onMain { !conversation.busy && conversation.messages.lastOrNull()?.attachments?.any { it.pdf != null } == true } }
        val result = onMain { conversation.messages.last().attachments.single { it.pdf != null } }
        assertTrue(onMain { conversation.messages.last().tools.contains("PDF editor") })
        inspectPdf("assistant-rotated", result, listOf("RIPPLE127PAGEONE", "RIPPLE127PAGETWO"), listOf(90, 0))
        assertFalse(AssistantPreferences.phoneActionsEnabled(context))
        assertTrue(onMain { conversation.stagedAttachments.isEmpty() })
        resultAction("local-pdf-open").performScrollTo().assertIsDisplayed()
        assertNoModelOrWebsite()
        report.put("actualAssistantActivity", true).put("finalSpeechBoundaryExercised", true)
    }

    @Test fun editingWithoutAnAttachedPdfDoesNotInventACompletedFile() = verified {
        launchComposer()
        compose.onNode(hasSetTextAction()).performTextInput("Rotate PDF page 1 clockwise")
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.waitUntil(8_000) { onMain {
            val conversation = requireNotNull(chat)
            !conversation.busy && (conversation.error != null || conversation.messages.lastOrNull()?.role == "assistant")
        } }
        val answer = onMain { requireNotNull(chat).error ?: requireNotNull(chat).messages.last().text }
        assertTrue("A missing-input request must ask for the PDF", answer.contains("attach", true))
        assertTrue(onMain { requireNotNull(chat).messages.all { it.attachments.isEmpty() } })
        compose.onAllNodesWithTag("local-pdf-open").assertCountEquals(0)
        assertNoModelOrWebsite()
        report.put("missingInputReply", answer)
    }

    private fun launchComposer() {
        val launched = ActivityScenario.launch(ComponentActivity::class.java)
        scenario = launched
        launched.onActivity { host ->
            hostActivity = host
            val isolated = object : ContextWrapper(host) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    isolatedPreferences += name
                    return host.getSharedPreferences(prefix + name, mode)
                }
            }
            isolated.getSharedPreferences("circle_custom", 0).edit().putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
                .putBoolean("chat_history_saving", false).putBoolean("user_memory_enabled", false).commit()
            val conversation = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                completion = failIfProviderCalled())
            chat = conversation
            host.setContent {
                val currentFocus = LocalFocusManager.current
                SideEffect { focusManager = currentFocus }
                CompositionLocalProvider(LocalContext provides isolated) {
                    MaterialTheme { Surface(Modifier.fillMaxSize()) {
                        LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null, home = true, conversationOverride = conversation)
                    } }
                }
            }
        }
    }

    private fun launchAssistant() {
        onMain { invocation = AssistantLaunchCapture.begin().also(AssistantLaunchCapture::completeWithoutScreenshot) }
        val launched = ActivityScenario.launch<AssistantActivity>(AssistantActivity.intent(context, requireNotNull(invocation)))
        scenario = launched
        launched.onActivity { assistant = it; hostActivity = it }
        compose.waitUntil(15_000) { onMain {
            val host = assistant ?: return@onMain false
            val field = AssistantActivity::class.java.getDeclaredField("chatUrl\$delegate").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val url = (field.get(host) as androidx.compose.runtime.MutableState<String?>).value
            val conversation = url?.let(LumoSupport::conversation)
            if (host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && conversation != null && !conversation.busy) {
                assistantUrl = url; true
            } else false
        } }
    }

    private fun stage(file: File) {
        assertTrue(runBlocking { requireNotNull(chat).stageFile(context, uri(file)) })
        assertTrue(onMain { requireNotNull(chat).stagedAttachments.last().pdf != null })
    }

    private fun sendFromComposer(instruction: String) {
        val before = onMain { requireNotNull(chat).messages.size }
        compose.onNode(hasSetTextAction()).performTextInput(instruction)
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.waitUntil(30_000) { onMain {
            val conversation = requireNotNull(chat)
            !conversation.busy && conversation.messages.size > before &&
                conversation.messages.lastOrNull()?.attachments?.any { it.pdf != null } == true
        } }
        assertTrue(onMain { requireNotNull(chat).messages.last().tools.contains("PDF editor") })
    }

    private fun resultAttachment(): LumoAttachment = onMain { requireNotNull(chat).messages.last().attachments.single { it.pdf != null } }

    private fun resultAction(tag: String): SemanticsNodeInteraction {
        val id = onMain {
            val conversation = chat ?: requireNotNull(assistantUrl?.let(LumoSupport::conversation))
            conversation.messages.last { it.role == "assistant" && it.attachments.any { file -> file.pdf != null } }.id
        }
        // The sent source PDF also has file actions. Bind to the exact assistant
        // result bubble so an input file can never stand in for the edited output.
        return compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag("chat-message-$id")), useUnmergedTree = true)
    }

    private fun inspectPdf(label: String, attachment: LumoAttachment, expectedMarkers: List<String>, rotations: List<Int>? = null): List<String> {
        val bytes = requireNotNull(attachment.pdf).bytes
        // Persist the unmodified returned bytes before content assertions, so a
        // failed text/layout check cannot discard the file needed to inspect it.
        val output = File(context.getExternalFilesDir(null), "ripple128-pdf-${testName.methodName}-$label.pdf").apply { writeBytes(bytes) }
        val pages = JSONArray()
        val evidence = JSONObject().put("operation", label).put("file", output.name).put("sha256", sha256(bytes))
            .put("bytes", bytes.size).put("pages", pages).put("actualAndroidRenderVerified", false)
            .put("textComparison", "Whitespace-only normalization; character order, case and punctuation retained")
        generated.put(evidence)
        assertTrue("Returned attachment must be named as a PDF", attachment.name.endsWith(".pdf", true))
        assertTrue("Output must be a real PDF, not a fabricated text receipt", bytes.size > 100 && bytes.copyOfRange(0, 5).toString(Charsets.US_ASCII) == "%PDF-")
        val texts = mutableListOf<String>()
        val decodedPageContents = mutableListOf<ByteArray>()
        PDDocument.load(bytes).use { document ->
            evidence.put("parsedPageCount", document.numberOfPages)
            repeat(document.numberOfPages) { index ->
                val text = PDFTextStripper().apply { startPage = index + 1; endPage = index + 1 }.getText(document)
                texts += text
                val page = document.getPage(index)
                // getContents decodes every stream in the page's Contents array.
                val content = page.contents.use { it.readBytes() }
                decodedPageContents += content
                pages.put(JSONObject().put("index", index).put("text", text).put("normalizedText", normalizePdfText(text))
                    .put("rotation", page.rotation).put("decodedPageContentsSha256", sha256(content))
                    .put("mediaWidth", page.mediaBox.width.toDouble()).put("mediaHeight", page.mediaBox.height.toDouble()))
            }
        }
        val darkSamplesPerPage = mutableListOf<Int>()
        var renderedPageCount = 0
        ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                renderedPageCount = renderer.pageCount
                evidence.put("nativeRendererPageCount", renderedPageCount)
                repeat(renderer.pageCount) { index -> renderer.openPage(index).use { page ->
                    val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        var darkSamples = 0
                        for (y in 0 until bitmap.height step 2) for (x in 0 until bitmap.width step 2) {
                            val pixel = bitmap.getPixel(x, y)
                            if (Color.red(pixel) < 100 && Color.green(pixel) < 100 && Color.blue(pixel) < 100) darkSamples++
                        }
                        val png = File(context.getExternalFilesDir(null), "ripple128-pdf-${testName.methodName}-$label-page-${index + 1}.png")
                        png.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        darkSamplesPerPage += darkSamples
                        pages.getJSONObject(index).put("renderWidth", page.width).put("renderHeight", page.height)
                            .put("darkPixelSamples", darkSamples).put("renderPng", png.name)
                    } finally { bitmap.recycle() }
                } }
            }
        }
        // Validate after saving all native renders, including on a content or
        // rotation failure. Rendering never changes the bytes under inspection.
        assertEquals(expectedMarkers.size, renderedPageCount)
        darkSamplesPerPage.forEach { assertTrue("Actual Android PDF renderer must show nonblank output page", it >= 100) }
        evidence.put("actualAndroidRenderVerified", true)
        assertEquals(expectedMarkers.size, texts.size)
        expectedMarkers.forEachIndexed { index, marker ->
            val normalized = normalizePdfText(texts[index])
            assertTrue("Page ${index + 1} must retain ordered marker $marker; actual=${texts[index]}", normalized.contains(normalizePdfText(marker)))
            for (other in expectedMarkers.distinct().filter { it != marker }) {
                assertFalse("Page order/source content must not be swapped", normalized.contains(normalizePdfText(other)))
            }
            if (rotations != null) assertEquals(rotations[index], pages.getJSONObject(index).getInt("rotation"))
        }
        if (rotations != null) PDDocument.load(fixtureBytes).use { original ->
            assertEquals("Rotation must retain every original page", original.numberOfPages, texts.size)
            repeat(original.numberOfPages) { index ->
                val originalText = PDFTextStripper().apply { startPage = index + 1; endPage = index + 1 }.getText(original)
                val originalContent = original.getPage(index).contents.use { it.readBytes() }
                assertArrayEquals("Rotation must leave all decoded content streams unchanged on page ${index + 1}", originalContent, decodedPageContents[index])
                assertEquals("Rotation must retain the entire ordered page text", normalizePdfText(originalText), normalizePdfText(texts[index]))
                pages.getJSONObject(index).put("originalDecodedPageContentsSha256", sha256(originalContent))
                    .put("rotationDecodedContentsUnchanged", true).put("rotationFullOrderedTextUnchanged", true)
            }
            evidence.put("rotationContentsAndFullTextVerified", true)
        }
        assertArrayEquals(fixtureBytes, fixture.readBytes())
        return texts
    }

    private fun normalizePdfText(text: String): String = text.filterNot(Char::isWhitespace)

    private fun assertGrantedPdf(intent: Intent, expected: ByteArray, documentUri: Uri? = intent.data) {
        val document = requireNotNull(documentUri)
        assertEquals("content", document.scheme)
        assertTrue("A receiving app must be granted read access", intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertArrayEquals("Open/share must resolve to the exact edited file bytes", expected,
            context.contentResolver.openInputStream(document)?.use { it.readBytes() })
    }

    private fun prepareInspection() {
        onMain {
            val host = requireNotNull(hostActivity)
            focusManager?.clearFocus(force = true); host.currentFocus?.clearFocus()
            androidx.core.view.WindowCompat.getInsetsController(host.window, host.window.decorView)
                .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
            host.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(host.window.decorView.windowToken, 0)
        }
        compose.waitUntil(8_000) { onMain {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(requireNotNull(hostActivity).window.decorView)
            insets != null && !insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) &&
                insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom == 0
        } }
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(durationMillis = 250) }
    }

    private fun assertNoModelOrWebsite() {
        assertEquals("Native PDF edits cannot call the selected provider", 0, providerCalls.get())
        assertTrue("PDF editing must remain inside Ripple", websites.isEmpty())
    }

    private fun failIfProviderCalled() = ChatCompletionBackend { _, _, _, _, _ ->
        providerCalls.incrementAndGet()
        error("PDF commands must complete in the native PDF tool without a provider request")
    }

    private fun verified(block: () -> Unit) {
        try { block(); report.put("passed", true) }
        catch (failure: Throwable) { report.put("error", failure.toString()); throw failure }
    }

    private fun uri(file: File): Uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }
}
