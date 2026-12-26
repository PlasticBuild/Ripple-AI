package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import android.util.AtomicFile
import com.plasticbuild.ripple.data.SearchEngine
import com.plasticbuild.ripple.data.isNativeChat
import com.plasticbuild.ripple.data.isNativeTextChat
import com.plasticbuild.ripple.ui.CapturePickerPresentation
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.IOException
import java.time.Duration

/** Real registry, Java entry, capture owner and transfer boundaries. Synthetic completion only; no HTTP/JNI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class CustomCaptureProviderIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val oldSecrets = ProviderRegistry.secrets
    private val secrets = mutableMapOf<String, String>()
    private val saved = mutableListOf<StoredLumoChat>()
    private val sessions = mutableListOf<SelectedTextSearchSession>()
    private val assistants = mutableListOf<String>()
    private var credentialReads = 0

    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val result = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try {
            withTimeout(20_000) {
                while (!result.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            }
            result.await()
        } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Before fun setup(): Unit = onMain {
        LumoSupport.endSession(); LumoSupport.clearHome()
        listOf("circle_custom", "ui_prefs").forEach { app.getSharedPreferences(it, 0).edit().clear().commit() }
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        ProviderRegistry.secrets = object : ProviderSecretStore {
            override fun write(context: Context, id: String, secret: String) { secrets[id] = secret }
            override fun read(context: Context, id: String): String? { credentialReads++; return secrets[id] }
            override fun delete(context: Context, id: String) { secrets.remove(id) }
        }
        ProviderRegistry.refresh(app)
        LumoSupport.saveChat = { _, record -> saved += record }
        ForegroundReplyFixture.pin(app)
    }

    @After fun cleanup(): Unit = onMain {
        LumoSupport.saveChat = { _, record -> saved += record }
        sessions.forEach(SelectedTextSearchSession::close)
        assistants.forEach(LumoSupport::closeAssistant)
        LumoSupport.endSession(); LumoSupport.clearHome()
        try { LumoSupport.awaitRetiredSearchArchives() } catch (_: IOException) { }
        LumoSupport.retryPendingArchives(); LumoSupport.awaitRetiredSearchArchives()
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        ProviderRegistry.secrets = oldSecrets; ProviderRegistry.refresh(app)
        LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
    }

    private suspend fun add(kind: ProviderKind = ProviderKind.OPENAI, title: String = "Same title", model: String = "model-a", vision: Boolean = true) =
        ProviderRegistry.addOnline(app, title, kind, model, "synthetic-key-unused",
            endpoint = if (kind in setOf(ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO)) "https://example.invalid/v1" else "", vision = vision)
    private fun chat(url: String) = requireNotNull(LumoSupport.conversation(url))
    private fun session(text: String = "Original selected words") = SelectedTextSearchSession(text, "Secondary screen context").also(sessions::add)
    private fun completeWith(owner: LumoConversation, backend: ChatCompletionBackend) {
        LumoConversation::class.java.getDeclaredField("completion").apply { isAccessible = true }.set(owner, backend)
    }
    private suspend fun await(condition: () -> Boolean) = withTimeout(8_000) { while (!condition()) delay(10) }

    @Test fun duplicateAndBuiltinLookingTitlesKeepExactConnectionAndModelIdentity(): Unit = onMain {
        val a = add(title = "Lumo", model = "model-a"); val b = add(title = "Lumo", model = "model-b")
        val routeA = CaptureProviderRoutes.engine(a.provider); val routeB = CaptureProviderRoutes.engine(b.provider)
        assertNotEquals(routeA, routeB); assertNotEquals(SearchEngine.Lumo, routeA)
        assertEquals(routeA, SearchEngine.fromName(a.id)); assertEquals(a.provider, CaptureProviderRoutes.nativeProvider(routeA.name))
        assertEquals("Lumo", routeA.getDisplayName(app)); assertTrue(routeA.isNativeTextChat); assertFalse(routeA.isNativeChat)
        val owner = session(); val urlA = requireNotNull(owner.prepare(app, a.id)); val urlB = requireNotNull(owner.prepare(app, b.id))
        assertNotEquals(urlA, urlB); assertEquals(a.provider, chat(urlA).provider); assertEquals(b.provider, chat(urlB).provider)
        ProviderRegistry.togglePreferredModel(app, a.id, "preferred-a")
        assertEquals(urlA, owner.prepare(app, a.id)); assertEquals(routeA, SearchEngine.fromName(a.id))
        assertEquals("preferred-a", ProviderRegistry.resolve(app, a.id)?.effectiveModel)
        assertEquals("model-b", ProviderRegistry.resolve(app, b.id)?.effectiveModel)
        assertEquals(CapturePickerPresentation.ModelMenu.CUSTOM, CapturePickerPresentation.modelMenu(routeA))
        assertNull(SearchEngine.fromName("Not a connection")); assertNull(SearchEngine.fromName("custom_bad,id"))
        assertEquals(0, credentialReads)
    }

    @Test fun allApiKindsUseExactTextAndImageOwnersAndLocalOnlyStagesWithoutSending(): Unit = onMain {
        ChatRoutingSettings.setLocalOnly(app, true)
        for (kind in listOf(ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.CLAUDE, ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO)) {
            val record = add(kind, vision = kind != ProviderKind.LM_STUDIO)
            val words = session("Reference for ${kind.name}")
            val textUrl = requireNotNull(words.prepare(app, record.id)); val textOwner = chat(textUrl)
            assertEquals(record.provider, textOwner.provider); assertTrue(textOwner.manualOnline)
            textOwner.start(); assertEquals(words.text, textOwner.draft); assertEquals(0, textOwner.submitted); assertFalse(textOwner.busy)
            assertFalse(textOwner.systemPrompt().contains("Secondary screen context"))
            val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
            try {
                val imageUrl = requireNotNull(LumoSupport.prepareCaptureNative(app, record.provider, bitmap = bitmap, protectingUrl = textUrl))
                val imageOwner = chat(imageUrl); assertEquals(record.provider, imageOwner.provider); assertTrue(imageOwner.manualOnline)
                imageOwner.start(); await { imageOwner.stagedAttachments.isNotEmpty() }
                assertEquals(1, imageOwner.stagedAttachments.sumOf { it.images.size }); assertEquals(0, imageOwner.submitted)
                assertTrue(imageOwner.messages.isEmpty()); assertFalse(imageOwner.busy)
                LumoSupport.closeSearchConversation(imageUrl)
            } finally { bitmap.recycle() }
            words.close(); LumoSupport.awaitRetiredSearchArchives()
        }
        assertEquals(0, credentialReads)
    }

    @Test fun javaTextEntryAndNoTargetNativeBridgeRetainCustomIdentity(): Unit = onMain {
        val record = add(title = "Google")
        assertTrue(record.id in SearchSupport.destinations(app)); assertNull(SearchSupport.textUrl(record.id, "Words"))
        SearchSupport.route(app, record.id, "Exact reference", "Quiet context")
        val textIntent = shadowOf(app).nextStartedActivity
        assertEquals(TextSearchResultsActivity::class.java.name, textIntent.component?.className)
        assertEquals(record.id, textIntent.getStringExtra("text_search_engine")); assertEquals("Exact reference", textIntent.getStringExtra("selected_text"))
        val url = requireNotNull(SearchSupport.prepareTextRoute(app, record.id, "Words", null))
        SearchBridge.openEngine(app, url, record.id)
        val nativeIntent = shadowOf(app).nextStartedActivity
        assertEquals(NativeSearchActivity::class.java.name, nativeIntent.component?.className); assertEquals(url, nativeIntent.getStringExtra("chat_url"))
        val other = add()
        SearchBridge.openEngine(app, url, other.id)
        assertNull(shadowOf(app).nextStartedActivity)
        var opened = false
        val rejecting = object : SearchBridge.Target { override fun open(url: String, engine: String) { opened = true } }
        SearchBridge.register(rejecting)
        try { SearchBridge.openText(app, "Words", record.id); assertFalse(opened) } finally { SearchBridge.unregister(rejecting) }
        assertEquals(0, credentialReads)
    }

    @Test fun textOnlyPhotoFallbackUsesLocalRecognizedTextWithoutClaimingVisualUnderstanding(): Unit = onMain {
        val record = add(ProviderKind.OPENAI_COMPATIBLE, vision = false)
        ChatRoutingSettings.setLocalOnly(app, true)
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            val url = requireNotNull(LumoSupport.prepareCaptureNative(app, record.provider, bitmap = bitmap))
            val owner = chat(url); owner.start(); await { owner.stagedAttachments.isNotEmpty() }
            val original = LumoMessage("user", "Explain the selected image", attachments = owner.stagedAttachments.toList())
            val fallback = AttachmentTextFallback.prepare(app, listOf(original)) { "Synthetic readable label" }
            assertTrue(fallback.single().attachments.all { it.images.isEmpty() })
            assertTrue(fallback.single().attachments.single().text!!.contains("Visual details are unavailable"))
            assertTrue(fallback.single().attachments.single().text!!.contains("Synthetic readable label"))
            assertEquals(1, original.attachments.sumOf { it.images.size }); assertEquals(record.provider, owner.provider)
            assertEquals(0, owner.submitted); assertEquals(0, credentialReads)
        } finally { bitmap.recycle() }
    }

    @Test fun passivePreparationCannotCreateCustomOwnersOrEvictTheProtectedChat(): Unit = onMain {
        val record = add(); SearchPreloadSettings.setEnabled(app, true)
        val owner = session(); val visible = requireNotNull(owner.prepare(app, record.id)); val original = chat(visible)
        assertNull(owner.prepare(app, record.id, passive = true))
        assertNull(LumoSupport.prepareCaptureNative(app, record.provider, text = "Unchosen", passive = true))
        LumoBackgroundMode.entries.forEach { assertFalse(LumoBackgroundSettings.supports(record, it)) }
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try { assertTrue(runCatching { LumoSupport.prepareBackground(app, bitmap, "Unchosen", LumoBackgroundMode.SMART_SCAN, record.provider) }.isFailure) }
        finally { bitmap.recycle() }
        owner.prepareEnabled(app)
        assertSame(original, chat(visible)); assertEquals(setOf(record.id, "Local AI", AskBraveBrowser.NAME), owner.preparedEngines())
        assertEquals(0, original.submitted); assertEquals(0, credentialReads)
    }

    @Test fun retiredCacheRecreatesOnlyTheSameProviderAndRemovedConnectionNeverFallsBack(): Unit = onMain {
        val record = add(); val owner = session(); val before = requireNotNull(owner.prepare(app, record.id))
        LumoSupport.closeSearchConversation(before); LumoSupport.awaitRetiredSearchArchives()
        val after = requireNotNull(owner.prepare(app, record.id)); assertNotEquals(before, after); assertEquals(record.provider, chat(after).provider)
        chat(after).draft = "Keep this draft"
        assertTrue(EngineSupport.setEnabled(app, record.id, false)); assertNull(owner.prepare(app, record.id))
        assertSame(chat(after), LumoSupport.conversation(after)); assertEquals("Keep this draft", chat(after).draft)
        ProviderRegistry.remove(app, record.id)
        assertNull(owner.prepare(app, record.id)); assertFalse(EngineSupport.enabled(app, record.id))
        assertEquals(SearchEngine.Custom(record.id), SearchEngine.fromName(record.id))
        assertTrue(runCatching { LumoSupport.prepareCaptureNative(app, record.provider, text = "New words") }.exceptionOrNull() is IOException)
        assertEquals("Keep this draft", chat(after).draft); assertEquals(0, credentialReads)
    }

    @Test fun customFreshCaptureKeepsOriginalSelectionAndDraftWithoutOldReplies(): Unit = onMain {
        val record = add(); val owner = session(); val before = requireNotNull(owner.prepare(app, record.id)); val previous = chat(before)
        previous.restore(listOf(LumoMessage("user", "Old followup"), LumoMessage("assistant", "Old answer")), "Unsent draft")
        val next = LumoSupport.startFreshCaptureSearch(app, before, record.provider, text = owner.text, quietContext = owner.surroundingContext())
        assertTrue(owner.replacePreparedChat(record.id, before, next, "Unsent draft"))
        assertEquals(next, owner.prepare(app, record.id)); assertNull(LumoSupport.conversation(before))
        assertEquals(record.provider, chat(next).provider); assertEquals("Unsent draft", chat(next).draft)
        assertTrue(chat(next).messages.isEmpty()); assertEquals(0, chat(next).submitted); assertFalse(chat(next).systemPrompt().contains("Secondary screen context"))
        assertTrue(saved.any { it.provider == record.id && it.messages.any { message -> message.text == "Old followup" } })
        val wrong = add(); val wrongUrl = requireNotNull(LumoSupport.prepareCaptureNative(app, wrong.provider, text = owner.text))
        assertFalse(owner.replacePreparedChat(record.id, next, wrongUrl, "")); assertEquals(next, owner.prepare(app, record.id))
    }

    @Test fun continueUsesRealSourceHoldAndMovesAcceptedQueueOnlyAfterDurableAdoption(): Unit = onMain {
        val a = add(model = "model-a"); val b = add(model = "model-b")
        val sourceUrl = requireNotNull(LumoSupport.prepareCaptureNative(app, a.provider, text = "Original selection")); val source = chat(sourceUrl)
        var calls = 0
        completeWith(source, ChatCompletionBackend { _, _, _, _, update -> calls++; update("Partial answer"); awaitCancellation() })
        source.start(); await { calls == 1 }
        assertTrue(source.queueMessage("Accepted A")); assertTrue(source.queueMessage("Accepted B")); source.draft = "Unsent editor"
        val parts = source.queuedMessages.toList(); val hold = source.holdAgentSwitch()
        val targetUrl = LumoSupport.continueSearchWith(app, sourceUrl, b.provider, hold) { true }; val target = chat(targetUrl)
        assertEquals(b.provider, target.provider); assertEquals(parts, source.queuedMessages.toList())
        assertEquals(parts, target.messages.last().queuedParts); assertEquals("Unsent editor", target.draft)
        assertEquals(source.screenSeedMessageId, target.screenSeedMessageId); assertEquals(0, target.submitted)
        assertTrue(LumoSupport.commitSearchAgentTransfer(app, targetUrl) { true })
        assertTrue(source.queuedMessages.isEmpty()); assertFalse(LumoSupport.commitSearchAgentTransfer(app, targetUrl) { true })
        assertEquals(1, calls); assertFalse(source.busy); assertEquals(0, credentialReads)
    }

    @Test fun modelChangeDuringContinueSaveKeepsSourceHistoryAndAcceptedIntent(): Unit = onMain {
        val a = add(); val b = add(model = "original-model")
        val sourceUrl = requireNotNull(LumoSupport.prepareCaptureNative(app, a.provider, text = "Original selection")); val source = chat(sourceUrl)
        source.restore(listOf(LumoMessage("user", "Original selection"), LumoMessage("assistant", "Answer"), LumoMessage("user", "Question")), "Unsent draft")
        val hold = source.holdAgentSwitch(); var changed = false
        LumoSupport.saveChat = { _, record -> saved += record; if (!changed) { changed = true; ProviderRegistry.updateModel(app, b.id, "changed-model") } }
        val failed = runCatching { LumoSupport.continueSearchWith(app, sourceUrl, b.provider, hold) { true } }.exceptionOrNull()
        assertTrue(failed is IOException); assertSame(source, chat(sourceUrl)); assertEquals("Unsent draft", source.draft)
        assertEquals("Question", source.messages.last().text); source.releaseAgentSwitch(hold, resume = false)
        assertEquals(0, source.submitted); assertEquals(0, credentialReads)
    }

    @Test fun assistantAndHomeCaptureReturnKeepTheExactCustomOwner(): Unit = onMain {
        val a = add(title = "Local AI"); val b = add(title = "Local AI")
        val assistant = LumoSupport.createAssistantSession(app).also(assistants::add)
        chat(assistant).draft = "Assistant draft"
        val transferred = LumoSupport.transferAssistant(app, assistant, a.provider, true).also(assistants::add)
        assertEquals(a.provider, chat(transferred).provider); assertEquals(SearchEngine.Custom(a.id), CaptureProviderRoutes.engine(chat(transferred).provider))
        assertEquals("Assistant draft", chat(transferred).draft); assertEquals(0, chat(transferred).submitted)
        val home = LumoSupport.resetHome(app, b.provider)
        assertEquals(b.provider, chat(home).provider); assertEquals(SearchEngine.Custom(b.id), CaptureProviderRoutes.engine(chat(home).provider))
        assertTrue(CaptureProviderRoutes.ownsNative(b.id, home)); assertFalse(CaptureProviderRoutes.ownsNative(a.id, home))
        assertEquals(0, credentialReads)
    }

    @Test fun ghostDoesNotBroadenToCustomAndImportedLocalIdentityDoesNotBecomeBuiltin(): Unit = onMain {
        val record = add(); val route = CaptureProviderRoutes.engine(record.provider)
        assertFalse(route in CaptureGhostPolicy.allowedEngines(SearchEngine.ordered(app), true))
        assertNull(SelectedTextSearchSession("Private words", ghost = true).also(sessions::add).prepare(app, record.id))
        assertTrue(runCatching { LumoSupport.prepareCaptureNative(app, record.provider, text = "Private words", ghost = true) }.isFailure)
        assertTrue(runCatching { LumoSupport.continueSearchFromHistory(app, listOf(LumoMessage("user", "Private words")), record.provider, true, { true }) }.isFailure)
        val importedId = "custom_imported_local"
        // A stored imported-model connection with no runtime loaded: preparation must retain
        // that model's identity instead of borrowing the global built-in Local AI selection.
        val file = File(app.noBackupFilesDir, "ai-providers.json")
        val registry = org.json.JSONObject(file.readText())
        registry.getJSONArray("providers").put(org.json.JSONObject().put("id", importedId).put("title", "Local AI")
            .put("kind", "LOCAL").put("model", "").put("endpoint", "").put("localModelId", java.util.UUID.randomUUID().toString()))
        val atomic = AtomicFile(file); val output = atomic.startWrite()
        output.write(registry.toString().toByteArray()); atomic.finishWrite(output); ProviderRegistry.refresh(app)
        val localUrl = requireNotNull(session().prepare(app, importedId))
        assertEquals(importedId, chat(localUrl).provider.key); assertTrue(chat(localUrl).provider.isLocal)
        assertFalse(chat(localUrl).manualOnline); assertEquals(0, chat(localUrl).submitted)
        assertEquals(SearchEngine.Custom(importedId), CaptureProviderRoutes.engine(ChatProvider.fromKey(importedId)))
        assertNotEquals(SearchEngine.LocalAI, CaptureProviderRoutes.engine(ChatProvider.fromKey(importedId)))
        assertEquals(0, credentialReads)
    }

    @Test fun publicReusableOrderExcludesCustomConnectionDataWithoutChangingLocalOrder(): Unit = onMain {
        val record = add(title = "Private name", model = "private-model")
        val order = "${record.id},Google,Lumo,Local AI,Duck.ai,${AskBraveBrowser.NAME},TinEye"
        app.getSharedPreferences("ui_prefs", 0).edit().putString("search_engine_order", order).commit()
        assertEquals(record.id, EngineSupport.orderedNames(app).first())
        val spec = ReusableSettingsRegistry.specs.single { it.address.key == "search_engine_order" }
        val profile = ReusableSettingsProfile.capture(app, listOf(spec))
        val exported = profile.getJSONArray("rows").getJSONObject(0).getString("value")
        assertTrue(exported.startsWith("Google,Lumo")); assertFalse(profile.toString().contains(record.id))
        assertFalse(profile.toString().contains(record.title)); assertFalse(profile.toString().contains(record.model))
        assertEquals(order, app.getSharedPreferences("ui_prefs", 0).getString("search_engine_order", null))
        assertEquals(0, credentialReads)
    }
    @Test fun anEnabledCustomProviderCanBeTheOnlyInitialDestinationWithoutRevivingLocalAi(): Unit = onMain {
        val record = add(title = "Synthetic initial provider")
        EngineSupport.NAMES.forEach { assertTrue(EngineSupport.setEnabled(app, it, false)) }
        assertFalse(EngineSupport.enabled(app, "Local AI"))
        assertTrue(EngineSupport.startWith(app, record.id))
        assertEquals(listOf(record.id), SearchEngine.ordered(app).map { it.name })
        assertFalse(EngineSupport.setEnabled(app, record.id, false))
        assertEquals(0, credentialReads)
        ProviderRegistry.remove(app, record.id)
        assertEquals(listOf("Local AI"), SearchEngine.ordered(app).map { it.name })
        assertEquals(0, credentialReads)
    }

}
