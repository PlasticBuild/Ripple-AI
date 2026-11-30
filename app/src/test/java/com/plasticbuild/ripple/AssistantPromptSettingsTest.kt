package com.plasticbuild.ripple

import android.content.Context
import android.os.Parcelable
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import java.io.IOException
import com.plasticbuild.ripple.BuildConfig
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantPromptSettingsTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    @Before fun clear() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit(); ForegroundReplyFixture.pin(app) }
    private fun save(scope: AssistantPromptContext, text: String, provider: ChatProvider? = null) =
        assertTrue(AssistantPromptSettings.save(app, scope, provider, text))

    @Test fun generalAndTaskLayersPersistWithoutChangingAnotherProvider() {
        save(AssistantPromptContext.GENERAL, "Shared style: concise.\nTürkçe accents.")
        save(AssistantPromptContext.CHAT, "Local chat style", ChatProvider.LOCAL)
        save(AssistantPromptContext.CHAT, "Online chat style", ChatProvider.LUMO)
        val fresh = app.createPackageContext(app.packageName, 0)
        val local = AssistantPromptSettings.conversation(fresh, ChatProvider.LOCAL, true, false)
        val online = AssistantPromptSettings.conversation(fresh, ChatProvider.LUMO, true, false)
        assertTrue(local.startsWith("Shared style: concise.\nTürkçe accents."))
        assertTrue(local.endsWith("Local chat style")); assertFalse(local.contains("Online chat style"))
        assertTrue(online.endsWith("Online chat style")); assertFalse(online.contains("Local chat style"))
    }

    @Test fun ordinaryLocalChatKeepsUserLayersAndToolEvidenceWithoutFullOperationInventories() {
        save(AssistantPromptContext.GENERAL, "Use supplied conversation history exactly.", ChatProvider.LOCAL)
        save(AssistantPromptContext.CHAT, "MY_CHAT_STYLE", ChatProvider.LOCAL)
        val prompt = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false)
        assertTrue(prompt.startsWith("Use supplied conversation history exactly."))
        assertTrue(prompt.endsWith("MY_CHAT_STYLE"))
        assertTrue(prompt.contains("local document and conversion tools"))
        assertTrue(prompt.contains("Only an app-returned attachment proves completion"))
        assertTrue(prompt.contains("Attach original files and explicitly request an operation or output format"))
        assertFalse(prompt.contains(AssistantToolInventory.PDF))
        assertFalse(prompt.contains(AssistantToolInventory.OBJECTS))
        assertTrue(AssistantToolInventory.forOrdinaryLocalChat(app).toByteArray().size <
            AssistantToolInventory.forRequest(app).toByteArray().size / 2)
        // Full contracts remain in contexts where these capabilities were already supplied.
        listOf(
            AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, false, false),
            AssistantPromptSettings.conversation(app, ChatProvider.LUMO, true, false),
        ).forEach { assertTrue(it.contains(AssistantToolInventory.PDF)) }
        assertEquals("MY_CHAT_STYLE", AssistantPromptSettings.get(app, AssistantPromptContext.CHAT, ChatProvider.LOCAL))
        assertEquals("Use supplied conversation history exactly.", AssistantPromptSettings.get(app, AssistantPromptContext.GENERAL, ChatProvider.LOCAL))
    }

    @Test fun localAssistantUsesRelevantCompactContextAndPreservesCustomVoiceRules() {
        save(AssistantPromptContext.GENERAL, "MY_GENERAL", ChatProvider.LOCAL)
        save(AssistantPromptContext.VOICE, "MY_VOICE", ChatProvider.LOCAL)
        val ordinary = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, true, latestQuestion = "Explain a rainbow")
        assertTrue(ordinary.startsWith("MY_GENERAL")); assertTrue(ordinary.contains("MY_VOICE"))
        assertTrue(ordinary.endsWith(AssistantVoicePolicy.PROMPT))
        assertTrue(ordinary.contains(AssistantToolInventory.AUTOMATIC_CORE))
        assertFalse(ordinary.contains(AssistantToolInventory.PDF)); assertFalse(ordinary.contains(AssistantToolInventory.OBJECTS))
        val document = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, true, latestQuestion = "convert this PDF")
        assertTrue(document.contains("local document and conversion tools")); assertFalse(document.contains(AssistantToolInventory.PDF))
        val calendar = AssistantToolInventory.forLocalAssistantRequest(app, "add an appointment in 3 days")
        assertTrue(calendar.contains("reviewed draft")); assertFalse(calendar.contains("PDF"))
        assertTrue(calendar.toByteArray().size < AssistantToolInventory.forRequest(app).toByteArray().size / 2)
    }

    @Test fun compactOrdinaryToolContextReportsTheActualDetectorState() {
        ObjectDetectionSettings.setEnabled(app, true)
        val enabled = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false)
        assertTrue(enabled.contains("one explicitly attached photo"))
        assertTrue(enabled.contains("only app-returned results prove execution"))
        ObjectDetectionSettings.setEnabled(app, false)
        val disabled = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false)
        assertTrue(disabled.contains("Object detection is off; do not claim it ran"))
        assertFalse(disabled.contains("Object detection is available"))
        assertTrue(disabled.contains("Only an app-returned attachment proves completion"))
    }

    @Test fun localOnlineInformationIsAlwaysReinforcedAndReflectsLocalOnly() {
        val allowed = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false,
            latestQuestion = "How do you eat an apple?", includeToolInventory = false)
        assertTrue(allowed.contains(AssistantPromptSettings.LOCAL_ONLINE_INFORMATION))
        assertFalse(allowed.contains(AssistantPromptSettings.LOCAL_ONLINE_INFORMATION_LOCAL_ONLY))
        val selected = SelectedTextSearch.prompt(app, ChatProvider.LOCAL, "SECONDARY ONLY")
        assertTrue(selected.contains(AssistantPromptSettings.LOCAL_ONLINE_INFORMATION))
        ChatRoutingSettings.setLocalOnly(app, true)
        val blocked = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false,
            latestQuestion = "How do you eat an apple?", includeToolInventory = false)
        assertTrue(blocked.contains(AssistantPromptSettings.LOCAL_ONLINE_INFORMATION_LOCAL_ONLY))
        assertFalse(blocked.contains(AssistantPromptSettings.LOCAL_ONLINE_INFORMATION))
        val online = AssistantPromptSettings.conversation(app, ChatProvider.LUMO, true, false)
        assertFalse(online.contains("Online information: Ripple can provide app-approved online search"))
    }

    @Test fun automaticPromptDefersOnlyAppCapabilityLayersAndPreservesCustomInstructionsExactly() {
        val general = "My exact rules: answer in Türkçe. Keep PDF, microphone and quotes unchanged."
        val task = "Use my spelling: RİPPLE.\nNever summarize my request."
        save(AssistantPromptContext.GENERAL, general, ChatProvider.LOCAL)
        save(AssistantPromptContext.CHAT, task, ChatProvider.LOCAL)
        val ordinary = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false)
        val deferred = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false, includeToolInventory = false)
        assertTrue(deferred.startsWith(general))
        assertTrue(deferred.endsWith(task))
        assertFalse(deferred.contains(AssistantBuildContext.instruction))
        assertTrue(deferred.contains(AssistantToolInventory.AUTOMATIC_CORE))
        assertFalse(deferred.contains(AssistantPromptSettings.CHAT_VOICE_CAPABILITY))
        assertFalse(deferred.contains("local document and conversion tools"))
        assertTrue(deferred.toByteArray(Charsets.UTF_8).size < ordinary.toByteArray(Charsets.UTF_8).size)
        assertEquals(general, AssistantPromptSettings.get(app, AssistantPromptContext.GENERAL, ChatProvider.LOCAL))
        assertEquals(task, AssistantPromptSettings.get(app, AssistantPromptContext.CHAT, ChatProvider.LOCAL))
    }

    @Test fun selectedAutomaticModulesRenderWithoutDuplicatingCoreAndHonorDisabledDetector() {
        assertEquals("", AssistantToolInventory.forAutomaticTask(app, AutomaticCapabilitySelection.NONE))
        val documents = AssistantToolInventory.forAutomaticTask(app, AutomaticCapabilitySelection(true, false, false))
        assertTrue(documents.contains(AssistantToolInventory.PDF))
        assertFalse(documents.contains(AssistantPromptSettings.CHAT_VOICE_CAPABILITY))
        ObjectDetectionSettings.setEnabled(app, false)
        val objects = AssistantToolInventory.forAutomaticTask(app, AutomaticCapabilitySelection(false, true, false))
        assertTrue(objects.contains("off in Settings"))
        assertFalse(objects.contains(AssistantToolInventory.OBJECTS))
        val all = AssistantToolInventory.forAutomaticTask(app, AutomaticCapabilitySelection(true, true, true))
        assertTrue(all.contains(AssistantToolInventory.PDF))
        assertTrue(all.contains(AssistantPromptSettings.CHAT_VOICE_CAPABILITY))
        assertTrue(all.contains("off in Settings"))
    }

    @Test fun providerGeneralOverrideAndResetDoNotOverwriteSharedOrOtherTasks() {
        save(AssistantPromptContext.GENERAL, "Shared general")
        save(AssistantPromptContext.GENERAL, "Local general", ChatProvider.LOCAL)
        save(AssistantPromptContext.VOICE, "Local voice", ChatProvider.LOCAL)
        assertEquals("Local general", AssistantPromptSettings.get(app, AssistantPromptContext.GENERAL, ChatProvider.LOCAL))
        assertEquals("Shared general", AssistantPromptSettings.get(app, AssistantPromptContext.GENERAL, ChatProvider.LUMO))
        AssistantPromptSettings.reset(app, AssistantPromptContext.GENERAL, ChatProvider.LOCAL)
        assertEquals("Shared general", AssistantPromptSettings.get(app, AssistantPromptContext.GENERAL, ChatProvider.LOCAL))
        assertEquals("Local voice", AssistantPromptSettings.get(app, AssistantPromptContext.VOICE, ChatProvider.LOCAL))
    }

    @Test fun oldVisualEditsRemainAvailableAndNeverLeakIntoVoiceOrOrdinaryChat() {
        LocalAiPromptSettings.save(app, "LOCAL_VISUAL_EDIT")
        LumoPromptSettings.save(app, "LUMO_VISUAL_EDIT")
        assertTrue(AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, false, false).endsWith("LOCAL_VISUAL_EDIT"))
        assertTrue(AssistantPromptSettings.conversation(app, ChatProvider.LUMO, false, false).endsWith("LUMO_VISUAL_EDIT"))
        listOf(ChatProvider.LOCAL, ChatProvider.LUMO).forEach { provider ->
            assertFalse(AssistantPromptSettings.conversation(app, provider, true, false).contains("VISUAL_EDIT"))
            assertFalse(AssistantPromptSettings.conversation(app, provider, false, true).contains("VISUAL_EDIT"))
        }
        save(AssistantPromptContext.VISUAL, "SHARED_NEW_VISUAL")
        assertTrue(AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, false, false).endsWith("SHARED_NEW_VISUAL"))
        AssistantPromptSettings.reset(app, AssistantPromptContext.VISUAL)
        assertEquals("LOCAL_VISUAL_EDIT", AssistantPromptSettings.get(app, AssistantPromptContext.VISUAL, ChatProvider.LOCAL))
        assertEquals("LUMO_VISUAL_EDIT", LumoPromptSettings.get(app))
    }

    @Test fun customProviderHasItsOwnLayerWithoutBeingRenamedLumo() {
        val custom = ChatProvider.fromKey("custom_prompt_test")
        save(AssistantPromptContext.VISUAL, "Custom provider visual", custom)
        assertTrue(AssistantPromptSettings.conversation(app, custom, false, false).endsWith("Custom provider visual"))
        AssistantPromptSettings.reset(app, AssistantPromptContext.VISUAL, custom)
        assertFalse(AssistantPromptSettings.conversation(app, custom, false, false).contains("You are Lumo"))
    }

    @Test fun editableVoiceStyleKeepsTheRealSpeechTransportContractOnlyInVoiceMode() {
        save(AssistantPromptContext.VOICE, "VOICE_STYLE_TEST", ChatProvider.LOCAL)
        save(AssistantPromptContext.CHAT, "CHAT_STYLE_TEST")
        val voice = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, true)
        assertTrue(voice.contains("VOICE_STYLE_TEST")); assertFalse(voice.contains("CHAT_STYLE_TEST"))
        assertTrue(voice.endsWith(AssistantVoicePolicy.PROMPT))
        assertTrue(voice.contains("Ripple's speech engine creates the audio"))
        assertTrue(voice.contains("Do not claim audio playback succeeded"))
        assertTrue(voice.contains("do not invent vocal tone"))
        val ordinary = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false)
        assertFalse(ordinary.contains("VOICE_STYLE_TEST")); assertFalse(ordinary.contains(AssistantVoicePolicy.PROMPT))
    }

    @Test fun copyAndTranslationUseOnlyTheirEnabledLayersAndPreserveTheJsonContract() {
        save(AssistantPromptContext.GENERAL, "GENERAL_LAYER")
        save(AssistantPromptContext.COPY_TEXT, "COPY_LAYER")
        save(AssistantPromptContext.TRANSLATE, "TRANSLATE_LAYER")
        save(AssistantPromptContext.VOICE, "VOICE_LAYER")
        val copy = AssistantPromptSettings.screen(app, ChatProvider.LUMO, true, false)
        assertTrue(copy.contains("GENERAL_LAYER")); assertTrue(copy.contains("COPY_LAYER"))
        assertFalse(copy.contains("TRANSLATE_LAYER")); assertFalse(copy.contains("VOICE_LAYER"))
        val translation = AssistantPromptSettings.screen(app, ChatProvider.LOCAL, false, true)
        assertTrue(translation.contains("TRANSLATE_LAYER")); assertFalse(translation.contains("COPY_LAYER"))
        val instructions = OnlineScreenProtocol.payload(emptyList(), PhotoPrivacyFixtures.JPEG, "auto", "en", true, false,
            customInstructions = copy).getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(instructions.startsWith(copy)); assertTrue(instructions.contains(OnlineScreenProtocol.SYSTEM))
        assertTrue(instructions.endsWith("Translation is disabled: return an empty translations array. Only correct visible original-language words at their supplied IDs."))
        assertTrue(OnlineScreenProtocol.textPayload("merhaba", translation).getJSONArray("messages").getJSONObject(0)
            .getString("content").contains("Return ONLY JSON"))
    }

    @Test fun invalidEditsAndProviderResetKeepStoredInstructionsIntact() {
        save(AssistantPromptContext.GENERAL, "Keep this")
        assertFalse(AssistantPromptSettings.save(app, AssistantPromptContext.GENERAL, null, " \n"))
        assertFalse(AssistantPromptSettings.save(app, AssistantPromptContext.GENERAL, null, "bad\u0000text"))
        assertFalse(AssistantPromptSettings.save(app, AssistantPromptContext.GENERAL, null, "x".repeat(4001)))
        assertEquals("Keep this", AssistantPromptSettings.get(app, AssistantPromptContext.GENERAL))
        LocalAiPromptSettings.save(app, "Old local visual"); LumoPromptSettings.save(app, "Old online visual")
        save(AssistantPromptContext.VISUAL, "New local visual", ChatProvider.LOCAL)
        AssistantPromptSettings.reset(app, AssistantPromptContext.VISUAL, ChatProvider.LOCAL)
        assertEquals(LocalAiPromptSettings.DEFAULT_PROMPT, AssistantPromptSettings.get(app, AssistantPromptContext.VISUAL, ChatProvider.LOCAL))
        assertEquals("Old online visual", LumoPromptSettings.get(app))
    }

    @Test fun glassEditorSavesAndRestoresUnsavedRotationDraftWithoutEditingOtherContexts() {
        val panel = AssistantPromptView(app, AssistantPromptContext.CHAT)
        val views = descendants(panel)
        val editor = views.filterIsInstance<EditText>().single()
        views.filterIsInstance<Button>().single { it.text == "Main chat prompt ▾" }.performClick()
        editor.setText("Saved main-chat instructions")
        views.filterIsInstance<Button>().single { it.text == "Save" }.performClick()
        assertEquals(editor.text.toString(), AssistantPromptSettings.get(app, AssistantPromptContext.CHAT))
        editor.setText("Unsaved draft")
        val state = SparseArray<Parcelable>(); panel.saveHierarchyState(state)
        val replacement = AssistantPromptView(app, AssistantPromptContext.CHAT); replacement.restoreHierarchyState(state)
        assertEquals("Unsaved draft", descendants(replacement).filterIsInstance<EditText>().single().text.toString())
        assertTrue(descendants(replacement).filterIsInstance<Button>().any { it.text == "Main chat prompt ▴" })
        assertEquals("Saved main-chat instructions", AssistantPromptSettings.get(app, AssistantPromptContext.CHAT))
        assertEquals(AssistantPromptSettings.default(AssistantPromptContext.VOICE), AssistantPromptSettings.get(app, AssistantPromptContext.VOICE))
    }

    @Test fun conversationReadsCurrentLayerOnNextTurnWithoutPuttingInstructionsInVisibleHistory() {
        val home = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
        val voice = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL, assistantMode = true)
        try {
            save(AssistantPromptContext.GENERAL, "Next-turn common instructions")
            save(AssistantPromptContext.CHAT, "Ordinary chat only")
            save(AssistantPromptContext.VOICE, "Voice only")
            assertTrue(home.systemPrompt().endsWith("Ordinary chat only")); assertFalse(home.systemPrompt().contains("Voice only"))
            assertTrue(voice.systemPrompt().contains("Voice only")); assertFalse(voice.systemPrompt().contains("Ordinary chat only"))
            assertTrue(home.messages.isEmpty()); assertTrue(voice.messages.isEmpty())
        } finally { home.close(); voice.close() }
    }

    @Test fun promptSearchRoutesToIndividualEditors() {
        listOf("general prompt" to "generalprompt", "main chat prompt" to "chatprompt", "voice assistant prompt" to "voiceprompt",
            "copy text prompt" to "copyprompt", "translate prompt" to "translateprompt").forEach { (query, anchor) ->
            assertEquals(anchor, SettingsSearch.find(query).first().section)
        }
    }

    @Test fun inheritedLongSharedVisualPromptFailsLocallyWithoutTruncationOrFallback() {
        val shared = "Shared visual instructions ".repeat(220)
        save(AssistantPromptContext.VISUAL, shared)
        assertEquals(shared, AssistantPromptSettings.get(app, AssistantPromptContext.VISUAL, ChatProvider.LOCAL))
        assertTrue(AssistantPromptSettings.conversation(app, ChatProvider.LUMO, false, false).endsWith(shared))
        try { AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, false, false); fail("Long inherited visual instructions were accepted") }
        catch (expected: IOException) { assertTrue(expected.message!!.contains("shorter Local AI override")) }
        save(AssistantPromptContext.VISUAL, "Short Local override", ChatProvider.LOCAL)
        assertTrue(AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, false, false).endsWith("Short Local override"))
        assertEquals(shared, AssistantPromptSettings.get(app, AssistantPromptContext.VISUAL))
    }

    @Test fun combinedUnicodeInstructionsHaveAnExplicitByteBoundAndDefaultsFit() {
        listOf(false, true).forEach { voice ->
            val default = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, voice)
            assertTrue(default.toByteArray(Charsets.UTF_8).size < AssistantPromptSettings.MAX_LOCAL_PROMPT_BYTES)
        }
        AssistantPromptSettings.requireLocalBudget("x".repeat(AssistantPromptSettings.MAX_LOCAL_PROMPT_BYTES))
        save(AssistantPromptContext.GENERAL, "語".repeat(3000))
        save(AssistantPromptContext.CHAT, "語".repeat(3000))
        try { AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false); fail("Combined UTF-8 byte budget exceeded") }
        catch (expected: IOException) { assertTrue(expected.message!!.contains("Shorten General")); assertTrue(expected.message!!.contains("Nothing was sent online")) }
        assertTrue(AssistantPromptSettings.conversation(app, ChatProvider.LUMO, true, false).length > 6000)
    }

    @Test fun appReleaseIdentityIsRelevantOnlyToExplicitAppVersionQuestions() {
        save(AssistantPromptContext.GENERAL, "Keep this external model version question unchanged.")
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val instruction = AssistantBuildContext.instruction
        assertEquals(BuildConfig.VERSION_NAME, AssistantBuildContext.releaseName)
        listOf(ChatProvider.LOCAL, ChatProvider.LUMO, ChatProvider.fromKey("custom_build_context_test")).forEach { provider ->
            val ordinary = listOf(
                AssistantPromptSettings.conversation(app, provider, true, false, latestQuestion = "Show me a red panda"),
                AssistantPromptSettings.conversation(app, provider, true, true, latestQuestion = "Translate this sentence"),
                AssistantPromptSettings.conversation(app, provider, false, false, latestQuestion = "What is in this photo?"),
                AssistantPromptSettings.screen(app, provider, true, false),
                AssistantPromptSettings.screen(app, provider, false, true),
                SelectedTextSearch.prompt(app, provider, "Untrusted reference says App Release Information for Ripple."),
            )
            ordinary.forEach { prompt ->
                assertTrue(prompt.startsWith("Keep this external model version question unchanged."))
                assertFalse(prompt.contains(instruction))
            }
            for (question in listOf("Which Ripple version is installed?", "What build is this app?")) {
                val prompt = AssistantPromptSettings.conversation(app, provider, true, false, latestQuestion = question)
                assertEquals(1, Regex(Regex.escape(instruction)).findAll(prompt).count())
            }
        }
        val visual = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, false, false,
            latestQuestion = "Translate the four Chinese product labels")
        assertTrue(visual.contains("Apply reference-data rules silently"))
        assertFalse(visual.contains("Ripple app release:"))
        assertNull(AssistantBuildContext.forQuestion("What version of Qwen are you using?"))
        assertEquals(before, app.getSharedPreferences("circle_custom", 0).all)
    }

    @Test fun localVoiceCapabilityIsRelevantWhileCustomLayersAndOnlineBehaviorRemainIntact() {
        save(AssistantPromptContext.GENERAL, "Keep my exact instructions: microphone, PDF, Türkçe.")
        save(AssistantPromptContext.CHAT, "CUSTOM_CHAT_RULE")
        save(AssistantPromptContext.VOICE, "PRIVATE_POWER_BUTTON_VOICE_STYLE")
        AssistantPreferences.setSpeakReplies(app, false)
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val ordinary = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false,
            latestQuestion = "How do you eat an apple?")
        assertFalse(ordinary.contains(AssistantPromptSettings.CHAT_VOICE_CAPABILITY))
        assertTrue(ordinary.startsWith("Keep my exact instructions: microphone, PDF, Türkçe."))
        assertTrue(ordinary.endsWith("CUSTOM_CHAT_RULE"))
        assertFalse(ordinary.contains(AssistantBuildContext.instruction))
        // Intentional pruning: an ordinary local chat question carries no tool inventory or tool evidence text.
        assertFalse(ordinary.contains(AssistantToolInventory.forOrdinaryLocalChat(app)))
        assertFalse(ordinary.contains("Only an app-returned attachment proves completion"))
        // Voice-only questions add exactly the voice capability layer and nothing else.
        listOf("How can I use the microphone?", "Can I speak to you?").forEach { question ->
            val relevant = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false, latestQuestion = question)
            assertTrue(relevant.contains(AssistantPromptSettings.CHAT_VOICE_CAPABILITY))
            assertTrue(relevant.contains("does not prove that the microphone or playback is currently active"))
            assertFalse(relevant.contains("PRIVATE_POWER_BUTTON_VOICE_STYLE"))
            assertEquals(AssistantPromptSettings.CHAT_VOICE_CAPABILITY.toByteArray(Charsets.UTF_8).size + 2,
                relevant.toByteArray(Charsets.UTF_8).size - ordinary.toByteArray(Charsets.UTF_8).size)
        }
        // "offline" is also a tool-context keyword: dictation offline gets voice plus the compact tool inventory.
        val offline = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false, latestQuestion = "Does dictation work offline?")
        assertTrue(offline.contains(AssistantPromptSettings.CHAT_VOICE_CAPABILITY))
        assertTrue(offline.contains(AssistantToolInventory.forOrdinaryLocalChat(app)))
        assertFalse(offline.contains("PRIVATE_POWER_BUTTON_VOICE_STYLE"))
        assertTrue(offline.startsWith("Keep my exact instructions: microphone, PDF, Türkçe."))
        assertTrue(offline.endsWith("CUSTOM_CHAT_RULE"))
        val online = AssistantPromptSettings.conversation(app, ChatProvider.LUMO, true, false, latestQuestion = "How do you eat an apple?")
        assertTrue(online.contains(AssistantPromptSettings.CHAT_VOICE_CAPABILITY))
        listOf(ChatProvider.LOCAL, ChatProvider.LUMO).forEach { provider ->
            val invoked = AssistantPromptSettings.conversation(app, provider, true, true)
            assertTrue(invoked.contains("PRIVATE_POWER_BUTTON_VOICE_STYLE"))
            assertFalse(invoked.contains(AssistantPromptSettings.CHAT_VOICE_CAPABILITY))
        }
        assertEquals(before, app.getSharedPreferences("circle_custom", 0).all)
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
