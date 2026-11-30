package com.plasticbuild.ripple

import android.app.UiAutomation
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Ignore
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Explicit opt-in on Ripple's separate synthetic emulator. Root must push the
 * bundled fixture to /sdcard/Download/ripple127-synthetic-input.pdf first.
 * Runs the real composer -> default browser -> DocumentsUI -> Bento text editor
 * -> browser download. No fake website, page injection, model answer, account,
 * browser-data reset, document upload, or altered output is used.
 *
 * The host verifier must additionally parse/render the actual downloaded file.
 * This JUnit proves Android interaction/download, not PDF-content correctness.
 */
@RunWith(AndroidJUnit4::class)
@Ignore("Historical public BentoPDF website/download scenario retired. Shipping document tools use local assets and assistant jobs; this is not a passing runtime check for them.")
class BentoPdfLiveInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val timeout = Timeout(240, TimeUnit.SECONDS)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val worker = Executors.newSingleThreadExecutor()
    private val prefix = "bentopdf-live-${UUID.randomUUID()}-"
    private val preferenceNames = mutableSetOf<String>()
    private val visible = mutableStateOf(true)
    private val completions = AtomicInteger()
    private lateinit var isolated: Context
    private lateinit var chat: LumoConversation
    private var browserPackage = ""
    private var prepared = false
    private var start = 0L
    private var deadline = 0L
    private var passed = false
    private var outputPath: String? = null
    private val stages = JSONArray()
    private val screenshots = JSONArray()
    private val report = JSONObject().put("synthetic_only", true)
        .put("fixture", FIXTURE).put("requested_workspace", "https://www.bentopdf.com/edit-pdf-text")
        .put("pdf_semantics_require_host_verification", true)

    @Before fun prepare() {
        assumeTrue("Only explicit synthetic emulator runs may load the public PDF site",
            InstrumentationRegistry.getArguments().getString("bentoPdfLive") == "synthetic")
        start = SystemClock.elapsedRealtime()
        deadline = start + 230_000
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        prepared = true
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean("user_memory_enabled", false).putBoolean("chat_history_saving", false)
            .putBoolean("snapshot_history_enabled", false).commit()
        assertEquals("Root must push the exact read-only synthetic fixture before running",
            INPUT_SHA, shell("sha256sum '$FIXTURE'").trim().substringBefore(' '))
        val intent = PdfWorkspaceTool.browserIntent(isolated, PdfWorkspace.EDIT_TEXT)
        browserPackage = intent.`package` ?: intent.resolveActivity(isolated.packageManager)?.packageName.orEmpty()
        assertTrue("Configure an initialized default browser before this live test",
            browserPackage.isNotBlank() && browserPackage !in setOf("android", "com.android.intentresolver"))
        report.put("default_browser_package", browserPackage)
        stage("fixture_and_default_browser_ready")
    }

    @After fun cleanup() {
        try {
            if (prepared) {
                if (!passed) {
                    report.put("failure_visible_nodes", diagnosticNodes())
                    capture("failure")
                }
                report.put("android_browser_download_passed", passed)
                    .put("full_pdf_edit_test_passed", false)
                    .put("completion_backend_calls", completions.get())
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - start)
                    .put("stages", stages).put("screenshots", screenshots)
                outputPath?.let { report.put("downloaded_output_path", it) }
                val file = File(app.filesDir, "validation/ripple127-bentopdf-live.json")
                file.parentFile!!.mkdirs()
                file.writeText(report.toString(2))
                instrumentation.runOnMainSync {
                    visible.value = false
                    if (::chat.isInitialized) chat.close()
                }
                synchronized(preferenceNames) { preferenceNames.toList() }.forEach {
                    compose.activity.deleteSharedPreferences(prefix + it)
                }
            }
        } finally { worker.shutdownNow() }
    }

    @Test fun realChatCommandOpensBentoEditsSyntheticTextAndDownloadsANewPdf() {
        val originalDownloads = syntheticDownloads()
        compose.runOnUiThread {
            chat = LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LOCAL,
                completion = ChatCompletionBackend { _, _, _, _, _ ->
                    completions.incrementAndGet()
                    throw AssertionError("PDF handoff must not send the request to a model")
                })
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { Surface(Modifier.fillMaxSize()) {
                    if (visible.value) LumoChatContent("ripple-test://$prefix", Modifier.fillMaxSize(), null,
                        conversationOverride = chat)
                } }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("edit text in this PDF")
        compose.onNodeWithContentDescription("Send message").assertIsEnabled()
        capture("ripple-composer")
        compose.onNodeWithContentDescription("Send message").performClick()
        stage("real_composer_send")

        val upload = waitNode(60_000, setOf(browserPackage)) { node ->
            val value = label(node)
            value.contains("choose file") || value.contains("click to select a file") || value.contains("choose a pdf")
        }
        capture("bento-upload")
        stage("bento_file_picker_visible")
        click(upload)
        waitFor(20_000, "Android file picker") { nativePackages().any { it in DOCUMENT_PACKAGES } }
        stage("android_document_picker_open")
        selectFixture()
        stage("synthetic_fixture_selected_by_user_ui")

        val export = waitNode(90_000, setOf(browserPackage)) { node ->
            val value = label(node)
            (value == "export" || value.startsWith("export (")) && node.isEnabled
        }
        export.recycle()
        capture("bento-editor-loaded")
        stage("bento_wasm_editor_ready")
        click(waitNode(10_000, setOf(browserPackage)) { node ->
            val value = label(node)
            value.contains("find & replace") || value.contains("find and replace")
        })
        val find = waitNode(10_000, setOf(browserPackage)) { it.isEditable && fieldLabel(it) == "find" }
        setText(find, ORIGINAL)
        val replace = waitNode(10_000, setOf(browserPackage)) { it.isEditable && fieldLabel(it) == "replace with" }
        setText(replace, REPLACEMENT)
        hideKeyboardIfShown()
        capture("bento-find-replace")
        click(waitNode(10_000, setOf(browserPackage)) { label(it) == "replace all" && it.isEnabled })
        stage("bento_replace_all_clicked")
        SystemClock.sleep(900)
        capture("bento-after-edit")
        // The mobile Find sheet has its own Close control; close only that sheet.
        val close = findNode(setOf(browserPackage)) { label(it) == "close" && it.isClickable }
        close?.let(::click)
        click(waitNode(10_000, setOf(browserPackage)) { node ->
            val value = label(node)
            (value == "export" || value.startsWith("export (")) && node.isEnabled
        })
        stage("bento_export_clicked")

        waitFor(45_000, "a new synthetic PDF download") {
            // Accept only the browser's guarded PDF download confirmation.
            val confirm = findNode(setOf(browserPackage)) { node ->
                label(node) in setOf("download", "download again", "save") && node.isClickable && node.isEnabled &&
                    node.className?.toString()?.contains("Button") == true
            }
            confirm?.let(::click)
            val newFiles = syntheticDownloads() - originalDownloads
            val result = newFiles.singleOrNull { it != FIXTURE && it.endsWith(".pdf") }
            if (result != null && shell("stat -c %s '$result'").trim().toLongOrNull()?.let { it > 256 } == true) {
                outputPath = result
                true
            } else false
        }
        capture("bento-download-complete")
        stage("new_pdf_download_obtained")
        assertEquals("App handoff did not send a model request", 0, completions.get())
        instrumentation.runOnMainSync {
            assertEquals(listOf("BentoPDF"), chat.messages.last().tools)
            assertEquals(PdfWorkspaceStatus.OPENING, PdfWorkspaceTool.card(chat.messages.last())!!.second)
            assertFalse(chat.busy)
            assertTrue(chat.stagedAttachments.isEmpty())
        }
        assertEquals("Input remains unchanged", INPUT_SHA,
            shell("sha256sum '$FIXTURE'").trim().substringBefore(' '))
        report.put("output_sha256", shell("sha256sum '${outputPath!!}'").trim().substringBefore(' '))
        passed = true
    }

    private fun selectFixture() {
        var selected = findNode(DOCUMENT_PACKAGES) { label(it) == INPUT_NAME.lowercase() }
        if (selected == null) {
            val roots = findNode(DOCUMENT_PACKAGES) { label(it) in setOf("show roots", "navigate up", "open navigation drawer") }
            roots?.let(::click)
            val downloads = waitNode(10_000, DOCUMENT_PACKAGES) { label(it) == "downloads" }
            click(downloads)
            selected = waitNode(10_000, DOCUMENT_PACKAGES) { label(it) == INPUT_NAME.lowercase() }
        }
        capture("android-synthetic-file")
        click(selected)
        val open = findNode(DOCUMENT_PACKAGES) { label(it) == "open" && it.isClickable }
        open?.let(::click)
    }

    private fun syntheticDownloads(): Set<String> = shell(
        "find /sdcard/Download -maxdepth 1 -type f -name 'ripple127-synthetic-input*.pdf'"
    ).lineSequence().map(String::trim).filter {
        it.startsWith("/sdcard/Download/ripple127-synthetic-input") && it.endsWith(".pdf") &&
            it.removePrefix("/sdcard/Download/").none { char -> char == '/' || char == '\\' || char == '\'' || char.isISOControl() }
    }.toSet()

    private fun hideKeyboardIfShown() {
        if (native { automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }) {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            SystemClock.sleep(250)
        }
    }

    @Suppress("DEPRECATION")
    private fun findNode(packages: Set<String>, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? = native {
        var count = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (++count > 800 || depth > 24) return null
            if (node.isVisibleToUser && node.isEnabled && predicate(node)) return AccessibilityNodeInfo.obtain(node)
            for (i in 0 until minOf(node.childCount, 80)) {
                val child = node.getChild(i) ?: continue
                try { visit(child, depth + 1)?.let { return it } } finally { child.recycle() }
            }
            return null
        }
        for (window in automation.windows.take(12)) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            try {
                if (root.packageName?.toString() in packages) visit(root, 0)?.let { return@native it }
            } finally { root.recycle() }
        }
        null
    }

    private fun waitNode(ms: Long, packages: Set<String>, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        waitFor(ms, "visible enabled native control") { found = findNode(packages, predicate); found != null }
        return requireNotNull(found)
    }

    private fun label(node: AccessibilityNodeInfo): String =
        sequenceOf(node.text, node.contentDescription, node.hintText).filterNotNull()
            .map { it.toString().trim().lowercase().replace(Regex("\\s+"), " ") }
            .firstOrNull { it.isNotEmpty() }.orEmpty()

    private fun fieldLabel(node: AccessibilityNodeInfo): String =
        sequenceOf(node.hintText, node.contentDescription, node.text).filterNotNull()
            .map { it.toString().trim().lowercase() }.firstOrNull { it in setOf("find", "replace with") }.orEmpty()

    private fun click(node: AccessibilityNodeInfo) {
        try {
            val done = native { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            if (!done) {
                val bounds = Rect()
                native { node.getBoundsInScreen(bounds) }
                assertFalse("Observed UI control must have real screen bounds", bounds.isEmpty)
                val down = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, bounds.exactCenterX(), bounds.exactCenterY(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(automation.injectInputEvent(event, true))
                event.recycle()
                val up = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, bounds.exactCenterX(), bounds.exactCenterY(), 0)
                up.source = InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(automation.injectInputEvent(up, true))
                up.recycle()
            }
        } finally { node.recycle() }
        SystemClock.sleep(200)
    }

    private fun setText(node: AccessibilityNodeInfo, text: String) {
        try {
            assertTrue("Real browser field accepts text", native { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }) })
        } finally { node.recycle() }
        waitFor(5_000, "browser field contains test text") {
            val value = findNode(setOf(browserPackage)) { it.isEditable && it.text?.toString() == text }
            value?.recycle()
            value != null
        }
    }

    private fun waitFor(ms: Long, description: String, condition: () -> Boolean) {
        val until = minOf(deadline, SystemClock.elapsedRealtime() + ms)
        while (SystemClock.elapsedRealtime() < until) {
            if (condition()) return
            SystemClock.sleep(250)
        }
        report.put("failed_wait", description)
        throw AssertionError("Timed out waiting for $description; retain live-site/UI evidence")
    }

    private fun <T> native(block: () -> T): T {
        val future = worker.submit(Callable(block))
        return try { future.get(3, TimeUnit.SECONDS) }
        catch (failure: Exception) { future.cancel(true); throw failure }
    }

    private fun nativePackages(): Set<String> = native {
        automation.windows.take(12).mapNotNull { window ->
            val root = window.root ?: return@mapNotNull null
            try { root.packageName?.toString() } finally { root.recycle() }
        }.toSet()
    }

    private fun diagnosticNodes(): JSONArray = try { native {
        val rows = JSONArray()
        var count = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (++count > 250 || depth > 18) return
            if (node.isVisibleToUser) rows.put(JSONObject().put("package", node.packageName).put("class", node.className)
                .put("label", label(node).take(180)).put("editable", node.isEditable).put("enabled", node.isEnabled))
            for (i in 0 until minOf(node.childCount, 40)) {
                val child = node.getChild(i) ?: continue
                try { visit(child, depth + 1) } finally { child.recycle() }
            }
        }
        for (window in automation.windows.take(8)) {
            val root = window.root ?: continue
            try { if (root.packageName?.toString() in DOCUMENT_PACKAGES + browserPackage + app.packageName) visit(root, 0) }
            finally { root.recycle() }
        }
        rows
    } } catch (failure: Exception) { JSONArray().put("Bounded native diagnostic failed: ${failure.javaClass.simpleName}") }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.bufferedReader().readText() }

    private fun stage(name: String) { stages.put(JSONObject().put("name", name).put("elapsed_ms", SystemClock.elapsedRealtime() - start)) }

    private fun capture(name: String) {
        val bitmap = automation.takeScreenshot() ?: return
        try {
            val output = File(app.getExternalFilesDir(null), "ripple127-bentopdf-$name.png")
            output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            screenshots.put(JSONObject().put("stage", name).put("path", output.absolutePath))
        } finally { bitmap.recycle() }
    }

    companion object {
        private const val INPUT_NAME = "ripple127-synthetic-input.pdf"
        private const val FIXTURE = "/sdcard/Download/$INPUT_NAME"
        private const val INPUT_SHA = "eb6202d706e8d48b23a0655103e099b75d9f516fe57c961191b71fdd8eaafc36"
        private const val ORIGINAL = "RIPPLE127ORIGINAL"
        private const val REPLACEMENT = "RIPPLE127EDITED"
        private val DOCUMENT_PACKAGES = setOf("com.android.documentsui", "com.google.android.documentsui")
    }
}
