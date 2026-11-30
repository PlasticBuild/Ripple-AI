package com.plasticbuild.ripple

import android.content.Context
import android.app.UiAutomation
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.MainActivity
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith

/**
 * Explicit opt-in for Ripple's separate synthetic AVD. Real MainActivity/assistant UI,
 * installed native model packs, Lumo, GPS and public search services: no fake completion.
 * Never enable on a personal phone. Model packs must already be copied to private storage;
 * verifying them cannot download anything. Memory/history/snapshot recording stays off.
 */
@RunWith(AndroidJUnit4::class)
class FullUsageInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val testName = org.junit.rules.TestName()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val original = linkedMapOf<String, Map<String, *>>()
    private var main: ActivityScenario<MainActivity>? = null
    private var assistant: ActivityScenario<AssistantActivity>? = null
    private var assistantUrl: String? = null
    private var requestId: String? = null
    private var prepared = false
    private var savedAccessibilityEnabled: String? = null
    private var savedAccessibilityServices: String? = null
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val rows = JSONArray()
    private val contextOnly get() = InstrumentationRegistry.getArguments().getString("contextOnly") == "true"
    private fun <T> onMain(block: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = block() }
        @Suppress("UNCHECKED_CAST") return value as T
    }

    @Before fun prepare() {
        assumeTrue("Only explicit synthetic emulator usage tests may contact services",
            InstrumentationRegistry.getArguments().getString("fullUsage") == "synthetic")
        // UiAutomation normally suppresses accessibility services, which would
        // leave MainActivity correctly showing its required-accessibility gate.
        savedAccessibilityEnabled = shell("settings get secure accessibility_enabled").trim()
        savedAccessibilityServices = shell("settings get secure enabled_accessibility_services").trim()
        listOf(
            "settings put secure enabled_accessibility_services ${app.packageName}/com.plasticbuild.ripple.RippleAccessibilityService",
            "settings put secure accessibility_enabled 1"
        ).forEach { command ->
            shell(command)
        }
        listOf("circle_custom", "first_run_setup", "circle_offline_packs").forEach {
            original[it] = app.getSharedPreferences(it, 0).all.toMap()
        }
        prepared = true
        app.getSharedPreferences("circle_custom", 0).edit()
            .putString("home_chat_provider", "local").putString("local_ai_model_profile", if (contextOnly) LocalModelCatalog.smallestProfile.id else "quality")
            .putBoolean("local_ai_fusion", false).putBoolean(AssistantHelpSettings.LOCAL_KEY, false)
            .putBoolean(AssistantHelpSettings.ONLINE_KEY, false).putBoolean(AssistantHelpSettings.ASK_ONLINE_KEY, true)
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, contextOnly).putBoolean("user_memory_enabled", false)
            .putBoolean("chat_history_saving", false).putBoolean("snapshot_history_enabled", false)
            .putBoolean(AssistantPreferences.VOICE_KEY, false).putBoolean(AssistantPreferences.SPEAK_KEY, false)
            .putBoolean(AssistantPreferences.ACTIONS_KEY, false).putString(AssistantPreferences.SEARCH_KEY, "local")
            .putBoolean(com.plasticbuild.ripple.maps.AiLocationSettings.KEY, false)
            .putBoolean("engine_enabled_Google", true).putBoolean("engine_enabled_Lumo", true)
            .putBoolean("engine_enabled_Local AI", true).putBoolean("engine_enabled_TinEye", true)
            .putBoolean("prepare_other_search_engines", false).putBoolean(PrivacyProcessingSettings.KEY, false)
            .putString(OnlineMediaSettings.MODE_KEY, OnlineMediaMode.ERASE_METADATA.key)
            .putBoolean(OnlineMediaSettings.ASK_KEY, false).commit()
        app.getSharedPreferences("first_run_setup", 0).edit().putBoolean("complete", true).commit()
        // Avoid the unrelated automatic 58-pack setup job in this synthetic AVD.
        // This does not claim the translator is ready or test absent translation packs.
        app.getSharedPreferences("circle_offline_packs", 0).edit().putBoolean("complete", true).commit()
        runBlocking { withTimeout(120_000) {
            // This standalone native-context gate verifies exactly the selected
            // pinned pair. Three-pack Fusion readiness has separate controlled tests;
            // it must not force a multi-gigabyte download to test this backend.
            listOf(LocalModelCatalog.requireProfile(if (contextOnly) LocalModelCatalog.smallestProfile.id else "quality")).forEach { profile ->
                val directory = LocalModelManager.storageDirectory(app, profile)
                assertTrue("Copy cached ${profile.title} files before running", profile.files.all { File(directory, it.name).isFile })
                LocalModelStorage(directory, profile.files, profile.revision,
                    openConnection = { throw AssertionError("Cached-pack test must not download") }).install()
            }
        } }
    }

    @After fun finish() {
        if (!prepared) return
        writeReport()
        assistant?.close(); main?.close()
        onMain { assistantUrl?.let(LumoSupport::closeAssistant); requestId?.let(AssistantLaunchCapture::close) }
        LocalVisionRuntime.stop(app)
        original.forEach { (name, values) ->
            val edit = app.getSharedPreferences(name, 0).edit().clear()
            values.forEach { (key, value) -> when(value) {
                is Boolean -> edit.putBoolean(key, value)
                is String -> edit.putString(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
                is Set<*> -> { @Suppress("UNCHECKED_CAST") edit.putStringSet(key, value as Set<String>) }
            } }
            assertTrue(edit.commit())
        }
        // The dedicated synthetic AVD owns these settings; restore its original
        // service list instead of leaving a test's replacement installed.
        listOf("enabled_accessibility_services" to savedAccessibilityServices,
            "accessibility_enabled" to savedAccessibilityEnabled).forEach { (key, value) ->
            if (value == null || value == "null") shell("settings delete secure $key")
            else shell("settings put secure $key '${value.replace("'", "'\\''")}'")
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.bufferedReader().readText() }

    private fun launchHome(provider: ChatProvider = ChatProvider.LOCAL, fusion: Boolean = false) {
        onMain { LocalFusion.setEnabled(app, fusion); LocalAiPreferences.setProvider(app, provider); LumoSupport.resetHome(app, provider) }
        main = ActivityScenario.launch(Intent(app, MainActivity::class.java))
        compose.waitUntil(20_000) { compose.onAllNodesWithContentDescription("Send message").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
    }

    private fun chat(): LumoConversation = requireNotNull(LumoSupport.conversation(assistantUrl ?: LumoSupport.homeUrl(app)))

    private fun send(question: String, allowOnline: Boolean = true, allowLocation: Boolean = true): LumoMessage? {
        val before = onMain { chat().messages.size }
        val start = SystemClock.elapsedRealtime()
        val statuses = linkedSetOf<String>()
        var onlineApproved = false; var locationApproved = false
        compose.onNode(hasSetTextAction()).performTextInput(question)
        compose.waitUntil(10_000) {
            compose.onAllNodesWithContentDescription("Send message").fetchSemanticsNodes().any {
                !it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled)
            }
        }
        compose.onNodeWithContentDescription("Send message").assertIsEnabled().performClick()
        compose.waitUntil(10_000) { onMain { chat().messages.size > before || chat().error != null } }
        val deadline = start + 180_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val pending = onMain { val c = chat(); Triple(c.busy, c.onlineConsentPending != null, c.locationConsentPending).also { c.progressMessage?.let(statuses::add) } }
            if (pending.second) {
                if (allowOnline) compose.onNodeWithText("Allow for this conversation").performClick()
                else compose.onNodeWithContentDescription("Stay local").performClick()
                onlineApproved = allowOnline
            }
            if (pending.third) {
                compose.onNodeWithText(if (allowLocation) "Allow once" else "Don't allow").performClick()
                locationApproved = allowLocation
            }
            if (!pending.first && onMain { chat().messages.size > before }) break
            SystemClock.sleep(150)
        }
        val snapshot = onMain { val c = chat(); Triple(c.messages.lastOrNull()?.takeIf { it.role == "assistant" && c.messages.size > before }, c.error, c.busy) }
        val reply = snapshot.first
        rows.put(JSONObject().put("question", question).put("reply", reply?.text ?: JSONObject.NULL)
            .put("tools", JSONArray(reply?.tools.orEmpty())).put("error", snapshot.second ?: JSONObject.NULL)
            .put("elapsedMs", SystemClock.elapsedRealtime()-start).put("timedOut", snapshot.third)
            .put("onlineApprovedThroughUi", onlineApproved).put("locationApprovedThroughUi", locationApproved)
            .put("statuses", JSONArray(statuses.toList())).put("model", LocalModelManager.lastUsedModel.value?.profile?.modelName ?: JSONObject.NULL)
            .put("places", JSONArray(reply?.attachments?.flatMap { com.plasticbuild.ripple.maps.AssistantPlaceLookup.places(it) }.orEmpty().map { it.title })))
        writeReport()
        assertFalse("Bounded turn timed out: $question", snapshot.third)
        return reply
    }

    private fun screenshot(label: String) {
        automation.takeScreenshot()?.let { bitmap ->
            File(app.getExternalFilesDir(null), "ripple125-${testName.methodName}-$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    private fun writeReport() {
        val directory = File(app.filesDir, "validation").apply { mkdirs() }
        File(directory, "ripple125-${testName.methodName}.json").writeText(JSONObject()
            .put("realUi", true).put("syntheticOnly", true).put("fakeCompletion", false)
            .put("location", "Synthetic public Boston coordinates supplied to emulator GPS; physical phone unverified")
            .put("voiceLimit", "AVD has no acoustic microphone; assistant is exercised with typed conversation")
            .put("cases", rows).toString(2))
    }

    @Test fun actualHomeLocalAiRemembersEarlierTurnsAndCorrections() {
        launchHome()
        val first = send("Remember my test codeword: pineapple. Briefly acknowledge it by saying the codeword.")
        assertTrue("The actual local model must acknowledge the harmless codeword", first?.text?.contains("pineapple", true) == true)
        screenshot("context-first-turn")
        val recalled = send("What was my test codeword? Answer with the word only.")
        assertTrue("Actual Home Send must retain earlier user and assistant turns", recalled?.text?.contains("pineapple", true) == true)
        screenshot("context-recalled")
        val corrected = send("Correction: my test codeword is now apricot. What is my current test codeword? Answer with the word only.")
        assertTrue("The same local chat must accept the later correction", corrected?.text?.contains("apricot", true) == true)
        val latest = send("Repeat my current test codeword. Answer with the word only.")
        assertTrue("A subsequent turn must remember the corrected value", latest?.text?.contains("apricot", true) == true)
        assertEquals(if (contextOnly) LocalModelCatalog.smallestProfile.id else "quality", LocalModelManager.lastUsedModel.value?.profile?.id)
        screenshot("context-correction-retained")
        // Exercise the real local-description model as well as the model-free
        // provider-adapter tests. No online transport is constructed here.
        val photo = Bitmap.createBitmap(224,224,Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(photo).apply {
            drawColor(android.graphics.Color.WHITE)
            drawCircle(112f,112f,70f,android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color=android.graphics.Color.RED })
        }
        var descriptionAttachment: LumoAttachment? = null
        try {
            val attachment = runBlocking { LumoAttachments.fromBitmap(photo,"Synthetic red circle") }
            descriptionAttachment = attachment
            val originalJpeg = attachment.images.single().jpeg
            val input = listOf(LumoMessage("user","Describe the visible subject.",listOf(attachment)))
            val began = SystemClock.elapsedRealtime()
            val prepared = runBlocking { withTimeout(180_000) {
                OnlineMediaProcessing.prepare(app,input,"Describe reference data accurately.",OnlineMediaMode.LOCAL_DESCRIPTION)
            } }
            assertTrue("Actual native local description must remove every image attachment",prepared.history.all { it.attachments.isEmpty() })
            assertTrue("The outbound copy must contain a bounded local summary",prepared.history.single().text.contains("local_attachment_summary"))
            assertEquals("Local description must preserve the on-device original",originalJpeg,attachment.images.single().jpeg)
            rows.put(JSONObject().put("case","actual_native_local_photo_description")
                .put("outboundText",prepared.history.single().text).put("outboundAttachmentCount",0)
                .put("originalUnchanged",true).put("onlineTransportConstructed",false)
                .put("modelProfile",LocalModelManager.lastUsedModel.value?.profile?.id)
                .put("elapsedMs",SystemClock.elapsedRealtime()-began))
            writeReport()
        } finally { descriptionAttachment?.discard(); photo.recycle() }
    }

    @Test fun localQualityChatMapsAndNamedSearchFollowups() {
        launchHome()
        val first = send("Remember my test codeword: pineapple. Briefly acknowledge it by saying the codeword.")
        assertNotNull(first)
        assertTrue("The real model should acknowledge the harmless codeword", first!!.text.contains("pineapple", true))
        assertFalse("Ordinary conversation must not be refused as unrelated to the app",
            listOf("cannot fulfill", "cannot use", "cryptocurrency", "safety guidelines", "not a test codeword", "not a valid test codeword").any { first.text.contains(it, true) })
        val recalled = send("What was my test codeword? Answer with the word only.")
        assertTrue("Real native conversation should remember supplied history", recalled?.text?.contains("pineapple", true) == true)
        assertEquals("quality", LocalModelManager.lastUsedModel.value?.profile?.id)
        toolInventoryMapsAndNamedSearchFollowups()
    }

    /** Independent tool coverage never substitutes for the native acceptance above. */
    @Test fun localToolInventoryMapsAndNamedSearchFollowups() {
        launchHome()
        toolInventoryMapsAndNamedSearchFollowups()
    }

    private fun toolInventoryMapsAndNamedSearchFollowups() {
        val capabilities = send("What tools do you have?")
        assertNotNull("A public capability explanation must not trigger the private-prompt guard", capabilities)
        assertTrue("The assistant should accurately describe its current Maps capability", capabilities!!.text.contains("maps", true) || capabilities.text.contains("location", true))
        assertTrue("Describing available tools must not pretend that a tool was used", capabilities.tools.isEmpty())
        val map = send("Can you tell me where the nearest Dunkin donuts is?")
        assertTrue("Natural request should use Maps, not deny GPS", map?.tools?.contains("Maps") == true)
        val position = send("Where is my current location?")
        assertTrue("Current-location action should use one device fix", position?.tools?.contains("Maps") == true)
        assertFalse("The device action should not consult online AI", position!!.tools.contains("Lumo"))
        screenshot("maps")
        val nearbySource = send("Use Google to find the nearest Dunkin")
        assertTrue("A named nearby search should receive approved approximate location", nearbySource?.tools?.contains("Location") == true && nearbySource.tools.contains("Google"))
        val google = send("Check Google for my local weather")
        assertTrue("Requested Google source must be actually attempted", google?.tools?.contains("Google") == true)
        val brave = send("Use Brave instead")
        assertTrue(brave?.tools?.contains("Brave") == true)
        val duck = send("Try DuckDuckGo please")
        assertTrue(duck?.tools?.contains("DuckDuckGo") == true)
        screenshot("sources")
    }

    @Test fun fusionLocalDecisionDoesNotCompeteWithMultiModelAndDenialsStayLocal() {
        launchHome(fusion = true)
        onMain { AssistantHelpSettings.setOnlineEnabled(app, true) }
        val map = send("I could really use a coffee nearby")
        assertTrue("Real local classification should request Maps", map?.tools?.contains("Maps") == true)
        assertFalse("A Maps classifier must not ask an online model to decide", map?.tools?.contains("Lumo") == true)
        assertNotNull("Native map decision should record its model", LocalModelManager.lastUsedModel.value)
        val weather = send("Do I need an umbrella today?")
        assertTrue(weather?.tools?.contains("Weather") == true)
        screenshot("weather")
        onMain { ChatRoutingSettings.setLocalOnly(app, true) }
        val denied = send("Use Google to check today's weather", allowOnline = false)
        assertTrue("Local Only must offer a handoff without tool/network use", denied?.tools?.isEmpty() == true)
        onMain { ChatRoutingSettings.setLocalOnly(app, false) }
        val locationDenied = send("Where can I get coffee?", allowLocation = false)
        assertNull(locationDenied)
        assertTrue(onMain { chat().error?.contains("not approved") == true })
    }

    @Test fun directLumoMapsAndWeatherUseAppLocationTools() {
        launchHome(ChatProvider.LUMO)
        val map = send("Is there a pharmacy near me?")
        assertTrue(map?.tools?.contains("Maps") == true)
        val weather = send("Is it going to rain here?")
        assertTrue(weather?.tools?.contains("Weather") == true)
        screenshot("online-location")
    }

    @Test fun actualAssistantWindowConversesAndClosesBackToSourceApp() {
        app.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        requestId = onMain { AssistantLaunchCapture.begin().also { id ->
            val image = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888)
            image.eraseColor(android.graphics.Color.WHITE)
            assertTrue(AssistantLaunchCapture.deliver(app, id, image))
        } }
        assistant = ActivityScenario.launch(AssistantActivity.intent(app, requireNotNull(requestId)))
        compose.waitUntil(20_000) { onMain {
            val field = AssistantActivity::class.java.getDeclaredMethod("getChatUrl").apply { isAccessible = true }
            assistant?.onActivity { assistantUrl = field.invoke(it) as String? }
            assistantUrl != null
        } }
        compose.onNodeWithContentDescription("Unmute microphone; hold to talk temporarily").assertIsDisplayed()
        val answer = send("What is six times seven? Answer briefly.")
        assertTrue("The real assistant must answer six times seven correctly",
            answer?.text?.let { Regex("\\b42\\b|\\bforty[ -]two\\b", RegexOption.IGNORE_CASE).containsMatchIn(it) } == true)
        val map = send("Where can I get coffee?")
        assertTrue(map?.tools?.contains("Maps") == true)
        screenshot("assistant")
        compose.onNodeWithContentDescription("Close").performClick()
        compose.waitUntil(10_000) { assistant?.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        compose.waitUntil(10_000) { automation.rootInActiveWindow?.packageName?.toString() == "com.android.settings" }
        val windows = automation.windows
        assertFalse("Assistant closed rather than remaining visible", windows.any { it.title?.toString()?.contains("AssistantActivity") == true })
        assertEquals("Closing must return to the source Settings app rather than Home", "com.android.settings", automation.rootInActiveWindow?.packageName?.toString())
    }
}
