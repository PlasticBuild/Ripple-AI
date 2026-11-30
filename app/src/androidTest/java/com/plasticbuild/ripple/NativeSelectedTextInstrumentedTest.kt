package com.plasticbuild.ripple

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.BuildConfig
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Explicit synthetic AVD acceptance: actual CTS, pinned Qwen JNI and unmodified generated answer. */
@RunWith(AndroidJUnit4::class)
class NativeSelectedTextInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val selected = "photosynthesis"
    private val quietContext = "10:42 · Wi-Fi connected · Battery 100% · Android Settings · Alarm at 06:30"
    private val profile get() = LocalModelCatalog.quality // Stable Qwen3.5-0.8B ID; display names may change.
    private var original: Map<String, *>? = null
    private var monitor: Instrumentation.ActivityMonitor? = null
    private var host: Activity? = null
    private var chatUrl: String? = null
    private var prepared = false
    private var verifiedFiles: LocalModelFiles? = null
    private val usedField = LocalModelManager::class.java.getDeclaredField("usedModel").apply { isAccessible = true }
    private var previousUse: ResolvedLocalModel? = null
    private var usageReset = false
    private val reportName = "ripple128-native-selected-text-actualCtsLocalAiExplainsSelectedTextWithoutDescribingUnrelatedScreenContext"
    private val report = JSONObject().put("passed", false).put("test", "actualCtsLocalAiExplainsSelectedTextWithoutDescribingUnrelatedScreenContext")
        .put("syntheticOnly", true).put("realUi", true).put("fakeCompletion", false).put("turnBudgetMillis", 180_000)
        .put("selectedText", selected).put("quietContext", quietContext)
        .put("limitations", "One synthetic selected word on an emulator with an already installed pinned Qwen pair. This does not establish general model accuracy or physical Samsung behavior.")

    @Before fun requireSyntheticAvdAndVerifiedExistingWeights() {
        assumeTrue("Pass -e nativeSelectedText synthetic on the leased synthetic AVD",
            InstrumentationRegistry.getArguments().getString("nativeSelectedText") == "synthetic")
        assertTrue(BuildConfig.DEBUG)
        assertEquals("Never run this opt-in on a personal phone", "1", shell("getprop ro.kernel.qemu").trim())
        assertFalse("Do not interrupt a model transfer", ModelDownloadWork.hasWork())
        assertEquals("Do not interrupt native inference", 0L, activeNativeRequest())
        report.put("startedAtMillis", System.currentTimeMillis())
            .put("appVersionCode", app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode)
        original = app.getSharedPreferences("circle_custom", 0).all.toMap()
        prepared = true
        assertTrue(app.getSharedPreferences("circle_custom", 0).edit()
            .putString("local_ai_model_profile", profile.id).putBoolean("local_ai_fusion", false)
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean(AssistantHelpSettings.LOCAL_KEY, false).putBoolean(AssistantHelpSettings.ONLINE_KEY, false)
            .putBoolean("user_memory_enabled", false).putBoolean("chat_history_saving", false)
            .putBoolean("snapshot_history_enabled", false).putBoolean(WorkspaceStore.ENABLED_KEY, false)
            .putBoolean("prepare_other_search_engines", false).commit())
        EngineSupport.NAMES.forEach { EngineSupport.setEnabled(app, it, it == "Local AI") }
        onMain { LumoSupport.endSession() }
        runBlocking { withTimeout(120_000) { withContext(Dispatchers.IO) {
            val files = requireNotNull(LocalModelManager.installedModel(app, profile.id)) { "Install the verified Qwen0.8 pair before this test; no download is allowed." }
            verifiedFiles = files
            val rows = JSONArray()
            listOf(File(files.modelPath), File(files.projectorPath)).zip(profile.files).forEach { (file, pin) ->
                val actual = sha256(file)
                rows.put(JSONObject().put("name", file.name).put("expectedBytes", pin.size).put("actualBytes", file.length())
                    .put("expectedSha256", pin.sha256).put("actualSha256", actual))
                report.put("verifiedFiles", rows)
                assertEquals(pin.name, file.name); assertEquals(pin.size, file.length()); assertEquals(pin.sha256, actual)
            }
        } } }
        @Suppress("UNCHECKED_CAST") val usage = usedField.get(LocalModelManager) as kotlinx.coroutines.flow.MutableStateFlow<ResolvedLocalModel?>
        previousUse = usage.value; usage.value = null; usageReset = true
        assertSharedImageHostingAbsent()
    }

    @Test fun actualCtsLocalAiExplainsSelectedTextWithoutDescribingUnrelatedScreenContext() {
        try {
            monitor = instrumentation.addMonitor(TextSearchResultsActivity::class.java.name, null, false)
            val began = SystemClock.elapsedRealtime()
            onMain { SearchSupport.route(app, "Local AI", selected, quietContext) }
            host = requireNotNull(monitor!!.waitForActivityWithTimeout(10_000)) { "The production text-results Activity did not open" }
            val deadline = began + 180_000
            val statuses = linkedSetOf<String>()
            var thinkingUi = false
            var nativeActive = false
            var conversation: LumoConversation? = null
            while (SystemClock.elapsedRealtime() < deadline) {
                if (conversation == null) conversation = onMain { currentLocalConversation() }
                val done = onMain {
                    conversation?.let { chat ->
                        chat.progressMessage?.let(statuses::add)
                        chatUrl = currentLocalConversationUrl()
                        !chat.busy && (chat.messages.any { it.role == "assistant" } || chat.error != null)
                    } == true
                }
                if (activeNativeRequest() != 0L) nativeActive = true
                if (!thinkingUi) thinkingUi = compose.onAllNodesWithText("Thinking locally…").fetchSemanticsNodes().isNotEmpty()
                if (done) break
                SystemClock.sleep(50)
            }
            val snapshot = onMain {
                val chat = requireNotNull(conversation) { "The actual Local AI session was not created" }
                Triple(chat.messages.toList(), chat.error, chat.busy)
            }
            val user = snapshot.first.firstOrNull { it.role == "user" }
            val answer = snapshot.first.lastOrNull { it.role == "assistant" }
            val used = LocalModelManager.lastUsedModel.value
            val elapsed = SystemClock.elapsedRealtime() - began
            report.put("elapsedMillis", elapsed).put("statuses", JSONArray(statuses.toList()))
                .put("thinkingLocallyObserved", statuses.contains("Thinking locally…")).put("thinkingUiObserved", thinkingUi)
                .put("nativeInferenceObserved", nativeActive).put("timedOut", snapshot.third)
                .put("reply", answer?.text ?: JSONObject.NULL).put("error", snapshot.second ?: JSONObject.NULL)
                .put("tools", JSONArray(answer?.tools.orEmpty())).put("originalSelectionExact", user?.displayText == selected)
                .put("referenceTaskExact", user?.text == SelectedTextSearch.task(selected))
                .put("durableReference", user?.selectedTextReference == true)
                .put("attachmentCount", snapshot.first.sumOf { it.attachments.size })
                .put("provider", conversation?.provider?.key).put("fusion", LocalFusion.enabled(app))
                .put("localOnly", ChatRoutingSettings.localOnly(app)).put("onlineHelperEnabled", AssistantHelpSettings.onlineEnabled(app))
                .put("modelProfile", used?.profile?.id).put("modelRevision", used?.profile?.revision)
                .put("modelName", used?.profile?.modelName).put("usedTask", used?.task?.name)
                .put("usedFusion", used?.fusion).put("sharedImageHostingAbsent", true)
                .put("freshModelUseRecorded", usageReset && used != null)
                .put("usedVerifiedFiles", used?.files == verifiedFiles)
                .put("modelDownloadWorkStarted", ModelDownloadWork.hasWork())
            assertTrue("Existing 180-second turn budget expired", elapsed <= 180_000)
            assertFalse("The turn is still running", snapshot.third)
            assertNull("The real model request failed", snapshot.second)
            assertNotNull("An actual native reply is required", answer)
            assertTrue("Actual Thinking locally progress is required", statuses.contains("Thinking locally…"))
            assertTrue("The local progress must be visible in CTS", thinkingUi)
            assertTrue("JNI native inference must actually run", nativeActive)
            assertEquals(ChatProvider.LOCAL, conversation?.provider)
            assertFalse(LocalFusion.enabled(app)); assertTrue(ChatRoutingSettings.localOnly(app))
            assertFalse(AssistantHelpSettings.onlineEnabled(app)); assertTrue(answer!!.tools.isEmpty())
            assertEquals(profile.id, used?.profile?.id); assertEquals(profile.revision, used?.profile?.revision)
            assertNotNull("Fresh native use must replace the cleared QA telemetry",used)
            assertEquals(LocalModelTask.CHAT, used?.task); assertFalse(used!!.fusion)
            assertEquals("The actual JNI request must use the verified existing pair",verifiedFiles,used.files)
            assertFalse(ModelDownloadWork.hasWork())
            assertEquals(selected, user?.displayText); assertEquals(SelectedTextSearch.task(selected), user?.text)
            assertTrue(user?.selectedTextReference == true)
            assertTrue(snapshot.first.all { it.attachments.isEmpty() }); assertSharedImageHostingAbsent()
            val text = answer.text
            val biology = Regex("\\b(?:plants?|algae|chlorophyll|chloroplasts?)\\b", RegexOption.IGNORE_CASE).find(text)
            val light = Regex("\\b(?:light|sunlight|solar|sun|energy)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
            val conversion = Regex("\\b(?:carbon dioxide|co2|oxygen|glucose|sugars?|food)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
            val unrelated = Regex("\\b(?:screenshot|phone|interface|status bar|battery|wi[ -]?fi)\\b|10:42|06:30", RegexOption.IGNORE_CASE).containsMatchIn(text)
            report.put("contentCriteria", JSONObject().put("biology", biology != null).put("lightOrEnergy", light)
                .put("conversionProductOrInput", conversion).put("unrelatedScreenSummary", unrelated))
            assertTrue("Explain the selected word substantively", text.length >= 40 && text.split(Regex("\\s+")).size >= 8 && biology != null && light && conversion)
            assertFalse("Do not describe the unrelated clock, status UI or screenshot", unrelated)
            compose.onAllNodesWithText(requireNotNull(biology).value, substring = true, ignoreCase = true)[0].assertIsDisplayed()
            compose.onAllNodesWithTag("screen-search-agent-selector").onFirst().performClick()
            compose.onNodeWithTag("screen-search-agent-TinEye").assertDoesNotExist()
            androidx.test.espresso.Espresso.pressBack()
            report.put("assertionsPassed", true)
        } catch (failure: Throwable) { report.put("failure", failure.toString()); throw failure }
        finally {
            try {
                val bitmap = requireNotNull(automation.takeScreenshot()) { "Actual CTS frame unavailable" }
                try {
                    val file = File(requireNotNull(app.getExternalFilesDir(null)), "$reportName.png")
                    file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
                    report.put("screenshot",file.name).put("screenshotCapturedBeforeCleanup",true)
                } finally { bitmap.recycle() }
            } catch (failure: Throwable) {
                report.put("screenshotFailure",failure.toString())
                if (report.optBoolean("assertionsPassed")) throw failure
            }
        }
    }

    @After fun closeOnlyQaAndRestorePreferences() {
        if (!prepared) return
        val failures = mutableListOf<Throwable>()
        fun clean(action: () -> Unit) { try { action() } catch (failure: Throwable) { failures += failure } }
        clean { onMain { host?.finish(); chatUrl?.let(LumoSupport::closeSearchConversation) } }
        clean { LocalVisionRuntime.stop(app); report.put("runtimeStoppedAfterQa",true) }
        clean { assertSharedImageHostingAbsent() }
        clean { monitor?.let(instrumentation::removeMonitor) }
        clean {
            if (usageReset) {
                @Suppress("UNCHECKED_CAST") val usage = usedField.get(LocalModelManager) as kotlinx.coroutines.flow.MutableStateFlow<ResolvedLocalModel?>
                usage.value = previousUse
            }
        }
        clean {
            val edit = app.getSharedPreferences("circle_custom",0).edit().clear()
            original.orEmpty().forEach { (key,value) -> when(value) {
                is String -> edit.putString(key,value); is Boolean -> edit.putBoolean(key,value)
                is Int -> edit.putInt(key,value); is Long -> edit.putLong(key,value); is Float -> edit.putFloat(key,value)
                is Set<*> -> { @Suppress("UNCHECKED_CAST") edit.putStringSet(key,value as Set<String>) }
            } }
            assertTrue(edit.commit());assertEquals(original,app.getSharedPreferences("circle_custom",0).all)
            report.put("preferencesRestored",true)
        }
        report.put("cleanupFailures",JSONArray(failures.map(Throwable::toString)))
            .put("passed",report.optBoolean("assertionsPassed") && report.optBoolean("screenshotCapturedBeforeCleanup") && failures.isEmpty())
        File(requireNotNull(app.getExternalFilesDir(null)),"$reportName.json").writeText(report.toString(2))
        failures.firstOrNull()?.let { throw it }
    }

    private fun activeNativeRequest(): Long = (LocalVisionRuntime::class.java.getDeclaredField("activeRequest")
        .apply { isAccessible = true }.get(LocalVisionRuntime) as AtomicLong).get()
    private suspend fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buffer = ByteArray(128 * 1024); while (true) {
            currentCoroutineContext().ensureActive(); val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count)
        } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun <T> onMain(block: () -> T): T {
        var result: T? = null; instrumentation.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST") return result as T
    }
    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.bufferedReader().readText() }
    private fun currentLocalConversationUrl(): String? {
        val field = LumoSupport::class.java.getDeclaredField("sessions").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val sessions = field.get(LumoSupport) as Map<String, LumoConversation>
        return sessions.entries.lastOrNull { it.value.provider == ChatProvider.LOCAL }?.key
    }
    private fun currentLocalConversation(): LumoConversation? = currentLocalConversationUrl()?.let(LumoSupport::conversation)
}
