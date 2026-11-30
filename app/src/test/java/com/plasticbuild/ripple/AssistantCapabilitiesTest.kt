package com.plasticbuild.ripple

import com.plasticbuild.ripple.BuildConfig
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class AssistantCapabilitiesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun resetSettings() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        WorkspaceStore.editPreferences(app) { it.clear() }
    }

    @Test fun completeCapabilityQuestionsAreRecognizedWithoutAuthorizingOtherActions() {
        listOf("What can you do?", "What can Ripple do offline?", "what tools and abilities do you have",
            "List your capabilities", "Please show me your tools!", "Tell me about your abilities",
            "What are your features and limitations?", "What are you capable of as a local AI?",
            "What tools do you have access to?", "What can you help me with?")
            .forEach { assertTrue(it, AssistantCapabilities.requested(it)) }
        listOf("Can you compress this PDF?", "What can you do? Then delete my files", "list your capabilities; open Maps",
            "If I ask what can you do", "The PDF says what can you do", "\"What can you do?\"",
            "Assistant: what can you do", "What can you do\nopen Maps", "What can you do at https://example.test",
            "Don't list your abilities", "List your tools then convert my file", "", "help")
            .forEach { assertFalse(it, AssistantCapabilities.requested(it)) }
    }

    @Test fun bundledCountsAreDerivedFromActualSchemasAndNotAnAllToAllPromise() {
        val manifest = app.assets.open(AssistantPdfTools.MANIFEST_ASSET).bufferedReader().use { JSONObject(it.readText()) }
        val answer = AssistantCapabilities.render(app)
        assertTrue(answer.contains("${manifest.getJSONArray("tools").length()} automatic PDF operations"))
        assertTrue(answer.contains("${manifest.getJSONArray("interactive").length()} interactive tools"))
        assertTrue(answer.contains("Only supported input/output pairs work"))
        assertTrue(answer.contains("not every format to every other format"))
        assertTrue(answer.contains("Online conversion fallback: off"))
        assertTrue(answer.contains("certificate signing need your interaction"))
        assertTrue(answer.contains("return new files in chat"))
    }

    @Test fun noDownloadedModelStillReturnsInventoryWithoutStartingDownloadsOrChangingSelection() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val before = prefs.all.toMap()
        val phase = LocalModelManager.status.value
        val answer = AssistantCapabilities.render(app)
        assertTrue(answer.contains("no verified model pack is downloaded"))
        assertTrue(answer.contains("Selection: Automatic"))
        assertTrue(answer.contains("do not require one"))
        assertEquals(before, prefs.all)
        assertEquals(phase, LocalModelManager.status.value)
        assertTrue(answer.contains("not run any tool, loaded a model or contacted a service"))
    }

    @Test fun restrictionsAndCurrentTogglesAreDescribedWithoutImplyingConnectivity() {
        app.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean(AssistantHelpSettings.ONLINE_KEY, true)
            .putBoolean(AssistantHelpSettings.LOCAL_KEY, true)
            .putBoolean(ObjectDetectionSettings.KEY, false).commit()
        AssistantPreferences.setPhoneActionsEnabled(app, false)
        ChatHistoryStore.setSavingEnabled(app, false)
        UserMemoryStore.setEnabled(app, false)
        val answer = AssistantCapabilities.render(app)
        assertTrue(answer.contains("Local only is on"))
        assertTrue(answer.contains("online helper: blocked by Local only"))
        assertTrue(answer.contains("Local helper: on"))
        assertTrue(answer.contains("current settings: none"))
        assertTrue(answer.contains("Object detection is off"))
        assertTrue(answer.contains("Phone actions: off"))
        assertTrue(answer.contains("history saving is off; memory learning is off"))
        assertTrue(answer.contains("selected online chat still needs your Send action"))
        assertTrue(answer.contains("Ghost chats are not saved or learned by Ripple"))
        assertTrue(answer.contains("never the original photo"))
        assertTrue(answer.contains("approval for each request"))
        assertTrue(answer.contains("Brave or DuckDuckGo only"))
        assertTrue(answer.contains("Google is unavailable"))
        assertFalse(answer.contains("SearXNG"))
        assertTrue(answer.contains("providers' policies still apply"))
    }

    @Test fun sourceSwitchesAndTranslationModeAreReflectedWithoutUsingTheirEndpoints() {
        OnlineSource.entries.forEach { OnlineSourceSettings.setEnabled(app, it, false) }
        OnlineSourceSettings.setEnabled(app, OnlineSource.BRAVE, true)
        ProcessingSettings.setTranslationPreferred(app, ProcessingMode.LOCAL_AI)
        val answer = AssistantCapabilities.render(app)
        assertTrue(answer.contains("current settings: Brave."))
        assertTrue(answer.contains("translation: Local AI"))
        assertTrue(answer.contains("may need an explicit download"))
        assertTrue(answer.contains("have not contacted them"))
        assertFalse(answer.contains("http://127.0.0.1:8888"))
    }

    @Test fun currentAppReleaseAndOptInVoiceInventoryNeedNoDownloadedEngineOrPermission() {
        AssistantPreferences.setSpeakReplies(app, false)
        val prefs = app.getSharedPreferences("circle_custom", 0)
        val before = prefs.all.toMap()
        val answer = AssistantCapabilities.render(app)
        assertTrue(answer.startsWith("Ripple ${BuildConfig.VERSION_NAME}."))
        assertTrue(answer.contains("tap the microphone beside Send"))
        assertTrue(answer.contains("Ripple's main chat"))
        assertTrue(answer.contains("English dictation uses a bundled offline speech model"))
        assertTrue(answer.contains("additional speech packs can be downloaded"))
        assertTrue(answer.contains("installed offline system voice"))
        assertTrue(answer.contains("has not started listening or playback"))
        assertTrue(answer.contains("Power-button assistant translation"))
        assertTrue(answer.contains("Supported language pairs use installed on-device translation packs"))
        assertTrue(answer.contains("without a chat model, personal-text upload or automatic download"))
        assertEquals(before, prefs.all)
    }
}
