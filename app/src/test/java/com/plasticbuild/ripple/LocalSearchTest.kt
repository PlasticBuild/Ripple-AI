package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import com.plasticbuild.ripple.MainActivity
import com.plasticbuild.ripple.data.SearchEngine
import com.plasticbuild.ripple.data.isNativeChat
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LocalSearchTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        LumoSupport.endSession()
        app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        app.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }
    @After fun close() { LumoSupport.endSession() }

    @Test fun localEngineStartsEnabledAndCanBeReorderedAndDisabled() {
        assertTrue(EngineSupport.enabled(app, "Local AI"))
        assertTrue(SearchEngine.LocalAI.isNativeChat)
        assertFalse(SearchEngine.Google.isNativeChat)
        app.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE).edit().putString("search_engine_order", "Local AI,Google,Lumo,TinEye").commit()
        assertEquals(SearchEngine.LocalAI, SearchEngine.ordered(app).first())
        assertTrue(EngineSupport.setEnabled(app, "Local AI", false))
        assertFalse(SearchEngine.ordered(app).contains(SearchEngine.LocalAI))
        assertFalse(SearchSupport.destinations(app).contains("Local AI"))
        assertTrue(SearchEngine.ordered(app, false).contains(SearchEngine.LocalAI))
    }

    @Test fun localImagePreparationDoesNotCreateLumoOrStartInference() {
        val crop = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        val lumo = LumoSupport.currentUrl()
        val local = LumoSupport.prepareLocalImage(app, crop)
        try {
            assertTrue(local.startsWith("ripple-local://"))
            assertEquals(lumo, LumoSupport.currentUrl())
            val conversation = LumoSupport.conversation(local)!!
            assertEquals(ChatProvider.LOCAL, conversation.provider)
            assertFalse(conversation.busy)
            assertEquals(0, conversation.submitted)
            assertTrue(conversation.messages.isEmpty())
            assertEquals(local, LumoSupport.prepareLocalImage(app, crop))
            LumoSupport.prepareImage(app, crop)
            assertNotEquals(local, LumoSupport.imageUrl())
            assertEquals(ChatProvider.LUMO, LumoSupport.conversation(LumoSupport.imageUrl())!!.provider)
            assertEquals(local, LumoSupport.prepareLocalImage(app, crop))
        } finally { crop.recycle() }
    }

    @Test fun visualPromptsAreIndependentAndDoNotReplaceOrdinaryChatInstructions() {
        assertTrue(LocalAiPromptSettings.save(app, "Explain the visible object in Turkish."))
        assertTrue(LumoPromptSettings.save(app, "Find sources for the subject."))
        val local = LumoConversation(app, "test", null, provider = ChatProvider.LOCAL)
        val lumo = LumoConversation(app, "test", null)
        val home = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
        try {
            assertTrue(local.systemPrompt().endsWith("Explain the visible object in Turkish."))
            assertTrue(lumo.systemPrompt().endsWith("Find sources for the subject."))
            assertEquals(AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false), home.systemPrompt())
            LocalAiPromptSettings.reset(app)
            assertTrue(local.systemPrompt().endsWith(LocalAiPromptSettings.DEFAULT_PROMPT))
            assertTrue(lumo.systemPrompt().endsWith("Find sources for the subject."))
        } finally { local.close(); lumo.close(); home.close() }
    }

    @Test fun voiceContextIsPrivateAndScopedToAssistantConversations() {
        val ordinary = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL)
        val voice = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL, assistantMode = true)
        try {
            assertEquals(AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false), ordinary.systemPrompt())
            assertTrue(voice.systemPrompt().contains(AssistantVoicePolicy.PROMPT))
            assertTrue(voice.messages.isEmpty()); assertTrue(ordinary.messages.isEmpty())
        } finally { ordinary.close(); voice.close() }
    }

    @Test fun invalidLocalPromptDoesNotOverwriteSavedUnicode() {
        val value = "Türkçe · 中文\nBe concise."
        assertTrue(LocalAiPromptSettings.save(app, value))
        assertFalse(LocalAiPromptSettings.save(app, " \n"))
        assertFalse(LocalAiPromptSettings.save(app, "x".repeat(LocalAiPromptSettings.MAX_LENGTH + 1)))
        assertEquals(value, LocalAiPromptSettings.get(app))
    }

    @Test fun localPromptEditorSavesWithoutChangingLumoPrompt() {
        val local = LumoPromptView(app, localAi = true)
        val lumo = LumoPromptView(app)
        assertNotEquals(local.id, lumo.id)
        val children = descendants(local)
        children.filterIsInstance<EditText>().single().setText("Explain only visible content.")
        children.filterIsInstance<Button>().first { it.text == "Save" }.performClick()
        assertEquals("Explain only visible content.", LocalAiPromptSettings.get(app))
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT, LumoPromptSettings.get(app))
    }

    @Test fun localTextWithoutActiveOverlayOpensNativeActivityNotBrowser() {
        val selection = "  sakalı test etmek & 中文\nsecond line  "
        SearchSupport.route(app, "Local AI", selection)
        val intent = shadowOf(app).nextStartedActivity
        assertNotNull(intent)
        assertEquals(TextSearchResultsActivity::class.java.name, intent.component!!.className)
        assertNull(intent.data)
        val engine = requireNotNull(intent.getStringExtra("text_search_engine"))
        val selected = requireNotNull(intent.getStringExtra("selected_text"))
        assertEquals("Local AI", engine)
        assertEquals(selection, selected)
        assertNull(intent.clipData)
        assertFalse(intent.hasExtra(android.content.Intent.EXTRA_STREAM))
        assertNull(shadowOf(app).nextStartedActivity)
        // The results owner prepares this exact route after it is created.
        val url = requireNotNull(SearchSupport.prepareTextRoute(app, engine, selected, null))
        val chat = requireNotNull(LumoSupport.conversation(url))
        try {
            assertEquals(ChatProvider.LOCAL, chat.provider)
            assertFalse(chat.busy)
            assertEquals(0, chat.submitted)
            assertTrue(chat.messages.isEmpty())
            assertTrue(chat.stagedAttachments.isEmpty())
        } finally { LumoSupport.closeSearchConversation(url) }
    }

    @Test fun emptyLocalDraftDoesNotRelaxSelectedTextValidationOrSubmitOnStart() {
        val current = LumoSupport.currentUrl()
        for (blank in listOf("", " \n\t")) {
            assertTrue(runCatching { LumoSupport.prepareLocalText(app, blank) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { LumoSupport.prepareText(app, blank) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(current, LumoSupport.currentUrl())
            assertNull(LumoSupport.conversation(current))
        }
        val url = LumoSupport.prepareLocalDraft(app)
        val chat = requireNotNull(LumoSupport.conversation(url))
        val draft = "Harbor · geo:40,-70"
        try {
            chat.draft = draft
            chat.start()
            assertEquals(ChatProvider.LOCAL, chat.provider)
            assertEquals(draft, chat.draft)
            assertEquals(0, chat.submitted)
            assertTrue(chat.messages.isEmpty())
            assertTrue(chat.stagedAttachments.isEmpty())
            assertFalse(chat.busy)
            assertNull(chat.error)
            assertFalse(chat.systemPrompt().contains(SelectedTextSearch.FOCUS))
        } finally {
            chat.draft = ""
            LumoSupport.closeSearchConversation(url)
        }
    }

    @Test fun localTextRoutesToVisibleResultsOwnerWithoutExternalActivity() {
        var selected = ""
        val target = SearchBridge.Target { url, engine -> selected = engine; assertTrue(url.startsWith("ripple-local://")) }
        SearchBridge.register(target)
        try { SearchSupport.route(app, "Local AI", "a visible word"); assertEquals("Local AI", selected) }
        finally { SearchBridge.unregister(target) }
    }

    @Test fun searchPreloadingNeedsExplicitOptIn() {
        assertFalse(SearchPreloadSettings.enabled(app))
        SearchPreloadSettings.setEnabled(app, true)
        assertTrue(SearchPreloadSettings.enabled(app))
        SearchPreloadSettings.setEnabled(app, false)
        assertFalse(SearchPreloadSettings.enabled(app))
    }

    @Test fun optedInWebPreparationWorksFromEveryEnabledTabAcrossOrderChanges() {
        val uiPrefs = app.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)
        for (engine in listOf("Lumo", "Local AI", "Google", "Brave AI")) {
            EngineSupport.NAMES.forEach { EngineSupport.setEnabled(app, it, true) }
            uiPrefs.edit().putString("search_engine_order", "$engine,Google,Lumo,Local AI,TinEye,Bing").commit()
            assertEquals(engine, SearchPreloadSettings.firstEnabledEngine(app))
            assertFalse(SearchPreloadSettings.permitsWebPreparation(app, engine))
            SearchPreloadSettings.setEnabled(app, true)
            SearchPreloadSettings.setMode(app, SearchPreloadMode.LOCAL)
            assertFalse(SearchPreloadSettings.permitsWebPreparation(app, engine))
            SearchPreloadSettings.setMode(app, SearchPreloadMode.DIRECT)
            assertTrue(SearchPreloadSettings.permitsWebPreparation(app, engine))
            SearchEngine.ordered(app).filter { it.name != engine }.forEach {
                assertTrue(SearchPreloadSettings.permitsWebPreparation(app, it.name))
            }
            assertTrue(EngineSupport.setEnabled(app, engine, false))
            assertFalse(SearchPreloadSettings.permitsWebPreparation(app, engine))
            assertEquals(SearchEngine.ordered(app).first().name, SearchPreloadSettings.firstEnabledEngine(app))
            SearchPreloadSettings.setEnabled(app, false)
        }
    }

    @Test fun localOnlyBlocksOptionalWebPreparationEvenForAnExplicitlyApprovedEngine() {
        SearchPreloadSettings.setEnabled(app, true)
        SearchPreloadSettings.setMode(app, SearchPreloadMode.DIRECT)
        val first = SearchPreloadSettings.firstEnabledEngine(app)!!
        val consent = ScreenSearchConsent().apply { approve(first, 4) }
        ChatRoutingSettings.setLocalOnly(app, true)
        assertTrue(consent.permits(true, first, 4))
        assertFalse(SearchPreloadSettings.permitsWebPreparation(app, first))
        ChatRoutingSettings.setLocalOnly(app, false)
        assertTrue(SearchPreloadSettings.permitsWebPreparation(app, first))
        SearchPreloadSettings.setEnabled(app, false)
        assertFalse(SearchPreloadSettings.permitsWebPreparation(app, first))
    }

    @Test fun missingModelActionTargetsModelSettingsWithoutChangingProvider() {
        val intent = MainActivity.modelSettingsIntent(app)
        assertEquals(MainActivity::class.java.name, intent.component!!.className)
        assertTrue(intent.getBooleanExtra("OPEN_LOCAL_AI", false))
        assertEquals(ChatProvider.LUMO, LocalAiPreferences.provider(app))
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
