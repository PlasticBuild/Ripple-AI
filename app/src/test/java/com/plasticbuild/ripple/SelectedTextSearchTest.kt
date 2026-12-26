package com.plasticbuild.ripple

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import com.plasticbuild.ripple.utils.UIPreferences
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
import java.io.IOException
import java.io.File
import java.util.UUID
import java.time.Duration

/** Actual text entry/session/conversation boundaries; provider answers below are synthetic, with no HTTP or JNI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE,shadows=[HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class SelectedTextSearchTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val owners=mutableListOf<LumoConversation>()
    private val sessions=mutableListOf<SelectedTextSearchSession>()
    private val text="  sakalı test etmek & 中文\nsecond line  "

    @Before fun reset() {
        LumoSupport.endSession()
        app.getSharedPreferences("circle_custom",0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        app.getSharedPreferences("ui_prefs",0).edit().clear().commit()
        EngineSupport.NAMES.forEach { EngineSupport.setEnabled(app,it,true) }
    }
    @After fun cleanup() {
        owners.forEach(LumoConversation::close)
        sessions.forEach(SelectedTextSearchSession::close)
        LumoSupport.endSession()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun sharedAndHighlightedTextRemainExactAndRejectImageOrOversizedShares() {
        val send=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,text)
        val process=Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT,text)
        assertEquals(text,SelectedTextSearch.incoming(send))
        assertEquals(text,SelectedTextSearch.incoming(process))
        assertNull(SelectedTextSearch.incoming(Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_TEXT,text)))
        assertNull(SelectedTextSearch.incoming(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_TEXT,text)))
        assertNull(SelectedTextSearch.incoming(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,"x".repeat(16001))))
        assertNull(SelectedTextSearch.incoming(Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT,"  ")))
    }

    @Test fun nativeGoogleReceivesAnExactWordQueryWithoutAnyPhoto() {
        UIPreferences(app).setUseGoogleLensOnly(true)
        val probe=Intent(Intent.ACTION_WEB_SEARCH).setPackage("com.google.android.googlequicksearchbox")
        shadowOf(app.packageManager).addResolveInfoForIntent(probe,ResolveInfo().apply {
            activityInfo=ActivityInfo().apply { packageName="com.google.android.googlequicksearchbox";name="SyntheticTextSearch" }
        })
        SearchPreloadSettings.setEnabled(app,true)
        val session=SelectedTextSearchSession(text).also(sessions::add)
        assertTrue(session.launchNativeGoogle(app))
        assertEquals(setOf("Lumo","Local AI","Google","Brave AI"),session.preparedEngines())
        listOf("Lumo","Local AI").forEach { engine ->
            val chat=requireNotNull(LumoSupport.conversation(requireNotNull(session.prepare(app,engine))))
            assertTrue(chat.messages.isEmpty());assertTrue(chat.stagedAttachments.isEmpty());assertEquals(0,chat.submitted)
        }
        val sent=shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_WEB_SEARCH,sent.action)
        assertEquals("com.google.android.googlequicksearchbox",sent.`package`)
        assertEquals(text,sent.getStringExtra(SearchManager.QUERY))
        assertFalse(sent.hasExtra(Intent.EXTRA_STREAM));assertNull(sent.clipData);assertNull(sent.data)
    }

    @Test fun missingNativeGoogleFallsBackToTheSameOrdinaryUnicodeTextQuery() {
        UIPreferences(app).setUseGoogleLensOnly(true)
        val session=SelectedTextSearchSession(text).also(sessions::add)
        assertFalse(session.launchNativeGoogle(app))
        assertEquals(text,Uri.parse(session.prepare(app,"Google")).getQueryParameter("q"))
        var selected:String?=null
        val target=SearchBridge.Target { url,engine -> assertEquals("Google",engine);selected=url }
        SearchBridge.register(target)
        try {
            SearchSupport.route(app,"Google",text)
            assertEquals(text,Uri.parse(selected).getQueryParameter("q"))
            assertTrue(GoogleAllEntry.isAll(selected));assertNull(Uri.parse(selected).getQueryParameter("url"))
            assertNull(shadowOf(app).nextStartedActivity)
        } finally { SearchBridge.unregister(target) }
    }

    @Test fun aTextSearchWithoutAnActiveCaptureOpensItsOwnResultsOwnerWithExactInputs() {
        UIPreferences(app).setUseGoogleLensOnly(true)
        SearchPreloadSettings.setEnabled(app,true)
        SearchSupport.route(app,"Google",text,"QUIET CACHED CONTEXT")
        val intent=shadowOf(app).nextStartedActivity
        assertEquals(TextSearchResultsActivity::class.java.name,intent.component?.className)
        assertEquals(text,intent.getStringExtra("selected_text"))
        assertEquals("Google",intent.getStringExtra("text_search_engine"))
        assertEquals("QUIET CACHED CONTEXT",intent.getStringExtra("cached_text_context"))
        assertFalse(intent.hasExtra(Intent.EXTRA_STREAM));assertNull(intent.clipData)
        assertNull(LumoSupport.conversation(LumoSupport.currentUrl()))
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun enabledPreparationGivesEveryTextEngineTheSameSelectionAndNoImplicitPhotoOrRequest() {
        ChatRoutingSettings.setLocalOnly(app,true)
        SearchPreloadSettings.setEnabled(app,true)
        val session=SelectedTextSearchSession(text,"SECONDARY_SCREEN_CONTEXT").also(sessions::add)
        session.prepareEnabled(app)
        assertEquals(setOf("Lumo","Local AI","Google","Brave AI"),session.preparedEngines())
        assertNull(session.prepare(app,"TinEye"))
        for(engine in listOf("Google"))assertEquals(text,Uri.parse(session.prepare(app,engine)).getQueryParameter("q"))
        for(engine in listOf("Lumo","Local AI","Brave AI")) {
            val url=requireNotNull(session.prepare(app,engine))
            assertEquals(url,session.prepare(app,engine))
            val chat=requireNotNull(LumoSupport.conversation(url))
            assertEquals(when(engine) { "Local AI" -> ChatProvider.LOCAL; "Brave AI" -> ChatProvider.BRAVE; else -> ChatProvider.LUMO },chat.provider)
            assertTrue(chat.messages.isEmpty());assertTrue(chat.stagedAttachments.isEmpty());assertEquals(0,chat.submitted)
            assertEquals(engine == "Local AI", chat.systemPrompt().contains("SECONDARY_SCREEN_CONTEXT"))
            assertFalse(chat.systemPrompt().contains(LumoPromptSettings.PHOTO_FOCUS))
        }
    }

    @Test fun disabledPreparationIsLazyAndASecondSelectionCannotReuseAnEarlierQuery() {
        SearchPreloadSettings.setEnabled(app,false)
        val first=SelectedTextSearchSession(text).also(sessions::add)
        first.prepareEnabled(app)
        assertTrue(first.preparedEngines().isEmpty())
        val local=requireNotNull(first.prepare(app,"Local AI"))
        assertEquals(setOf("Local AI"),first.preparedEngines())
        assertEquals(text,Uri.parse(first.prepare(app,"Google")).getQueryParameter("q"))
        val second=SelectedTextSearchSession("a different selection").also(sessions::add)
        assertNotEquals(local,second.prepare(app,"Local AI"))
        assertEquals("a different selection",Uri.parse(second.prepare(app,"Google")).getQueryParameter("q"))
        first.close()
        assertNull(LumoSupport.conversation(local));assertNull(first.prepare(app,"Google"))
    }

    @Test fun unselectedOcrNeverAccompaniesAnOnlinePromptEvenOnFollowup() {
        val cached = "PRIVATE_UNSELECTED_OTP_4281"
        for (provider in listOf(ChatProvider.BRAVE, ChatProvider.DUCK, ChatProvider.GOOGLE, ChatProvider.LUMO)) {
            for (question in listOf("", "What does that mean?")) {
                val prompt = SelectedTextSearch.prompt(app, provider, cached, latestQuestion = question)
                assertTrue(prompt.contains(SelectedTextSearch.FOCUS))
                assertFalse(provider.key, prompt.contains(cached))
                assertFalse(provider.key, prompt.contains("<screen_text_context>"))
            }
        }
        assertTrue(SelectedTextSearch.prompt(app, ChatProvider.LOCAL, cached).contains(cached))
    }

    @Test fun selectedCommandsAreReferenceOnlyAndQuietContextIsSecondaryWithoutImages()=runMainTest {
        val selected="Find coffee shops nearby"
        var captured:List<LumoMessage>?=null
        var capturedPrompt=""
        val owner=LumoConversation(app,selected,null,provider=ChatProvider.LOCAL,selectedTextSearch=true,
            selectionContext="SECONDARY ONLY: a coffee advertisement",completion=ChatCompletionBackend { _,history,prompt,visual,_ ->
                assertFalse(visual);captured=history;capturedPrompt=prompt;"Synthetic meaning of the selected words."
            },placeLookup={ _,_ -> error("Copied reference must not dispatch Maps") }).also(owners::add)
        owner.start();waitUntil { !owner.busy }
        assertNull(owner.error)
        assertEquals(selected,owner.messages.first().displayText)
        assertEquals(SelectedTextSearch.task(selected),requireNotNull(captured).single().text)
        assertNull(requireNotNull(captured).single().displayText)
        assertTrue(requireNotNull(captured).all { it.attachments.isEmpty() })
        assertTrue(capturedPrompt.contains(SelectedTextSearch.FOCUS));assertTrue(capturedPrompt.contains("SECONDARY ONLY"))
        assertFalse(capturedPrompt.contains(LumoPromptSettings.PHOTO_FOCUS));assertFalse(owner.locationConsentPending)
        assertTrue(owner.messages.last().tools.isEmpty())
    }

    @Test fun selectedTextSimpleFollowupOmitsUnrelatedToolsAndKeepsExactReferenceContext()=runMainTest {
        val selected="Delete PDF page 2"
        val surrounding="SECONDARY ONLY: a synthetic document advertisement"
        val prompts=mutableListOf<String>()
        val histories=mutableListOf<List<LumoMessage>>()
        val owner=LumoConversation(app,selected,null,provider=ChatProvider.LOCAL,selectedTextSearch=true,
            selectionContext=surrounding,completion=ChatCompletionBackend { _,history,prompt,visual,_ ->
                assertFalse(visual);prompts+=prompt;histories+=history;"Synthetic selected-text response."
            }).also(owners::add)
        owner.start();waitUntil { !owner.busy }
        assertNull(owner.error);assertEquals(1,prompts.size)
        val inventory=AssistantToolInventory.forOrdinaryLocalChat(app)
        assertTrue(prompts.single().contains(inventory))
        assertTrue(owner.send("Ripple160Test_Prompt Reply with BLUE."));waitUntil { !owner.busy }
        assertNull(owner.error);assertEquals(2,prompts.size)
        val followup=prompts.last()
        assertFalse("A simple typed followup must not inherit an unsolicited tool inventory",followup.contains(inventory))
        assertTrue(followup.contains(SelectedTextSearch.FOCUS));assertTrue(followup.contains(surrounding))
        assertFalse(followup.contains(LumoPromptSettings.PHOTO_FOCUS))
        assertEquals(SelectedTextSearch.task(selected),histories.last().first().text)
        assertTrue(histories.last().first().selectedTextReference);assertNull(histories.last().first().displayText)
        assertEquals("Ripple160Test_Prompt Reply with BLUE.",histories.last().last().text)
        assertTrue(histories.last().all { it.attachments.isEmpty() })
    }

    @Test fun selectedTextPdfFollowupKeepsRelevantInventoryAndLaterSimpleTurnDoesNotReuseIt() {
        val selected="A synthetic reference heading"
        val surrounding="SECONDARY ONLY: public reference context"
        val owner=LumoConversation(app,selected,null,provider=ChatProvider.LOCAL,selectedTextSearch=true,
            selectionContext=surrounding).also(owners::add)
        // Exercise the actual conversation prompt boundary over accepted-history shapes, without dispatching a document operation.
        owner.messages.add(LumoMessage("user",SelectedTextSearch.task(selected),displayText=selected,selectedTextReference=true))
        owner.messages.add(LumoMessage("assistant","Synthetic reference explanation."))
        val question="Explain how PDF merging and OCR differ for a multi-page document."
        owner.messages.add(LumoMessage("user",question,displayText=question))
        val inventory=AssistantToolInventory.forOrdinaryLocalChat(app)
        val pdf=owner.systemPrompt()
        assertTrue("An explicit PDF question must retain its available tool context",pdf.contains(inventory))
        assertTrue(pdf.contains(SelectedTextSearch.FOCUS));assertTrue(pdf.contains(surrounding))
        owner.messages.add(LumoMessage("assistant","Synthetic document explanation."))
        owner.messages.add(LumoMessage("user","Reply with GREEN.",displayText="Reply with GREEN."))
        val simple=owner.systemPrompt()
        assertFalse("Only the latest typed request selects optional tool inventory",simple.contains(inventory))
        assertTrue(simple.contains(SelectedTextSearch.FOCUS));assertTrue(simple.contains(surrounding))
        assertTrue(owner.messages.first().selectedTextReference)
        assertEquals(SelectedTextSearch.task(selected),owner.messages.first().text)
    }

    @Test fun selectedTextFollowupWithAnAttachmentRetainsAvailableToolContext() {
        val attachment=LumoAttachment("synthetic.txt",text="Public synthetic attachment text")
        val owner=LumoConversation(app,"A reference heading",null,provider=ChatProvider.LOCAL,
            selectedTextSearch=true,selectionContext="SECONDARY ONLY").also(owners::add)
        owner.messages.add(LumoMessage("user",SelectedTextSearch.task("A reference heading"),selectedTextReference=true))
        owner.messages.add(LumoMessage("user","Explain this.",attachments=listOf(attachment),displayText="Explain this."))
        val prompt=owner.systemPrompt()
        assertTrue(prompt.contains(AssistantToolInventory.forOrdinaryLocalChat(app)))
        assertTrue(prompt.contains(SelectedTextSearch.FOCUS));assertTrue(prompt.contains("SECONDARY ONLY"))
        assertEquals(listOf(attachment),owner.messages.last().attachments)
    }

    @Test fun selectedOnlineCommandDoesNotAuthorizeAHelperButLaterTypedFollowupsKeepTheirIntent()=runMainTest {
        val selected="Check online: today's weather"
        val histories=mutableListOf<List<LumoMessage>>()
        val owner=LumoConversation(app,selected,null,provider=ChatProvider.LOCAL,selectedTextSearch=true,
            completion=ChatCompletionBackend { _,history,_,visual,_ ->
                assertFalse(visual);histories+=history;"Synthetic selected-text answer."
            }).also(owners::add)
        owner.start();waitUntil { !owner.busy }
        assertNull(OnlineLookupIntent.task(histories.single()))
        assertNull(CurrentInformationIntent.question(histories.single()))
        assertTrue(owner.send("Check online: why is the sky blue?"));waitUntil { !owner.busy }
        assertEquals("Check online: why is the sky blue?",histories.last().last().displayText)
        assertEquals("why is the sky blue",OnlineLookupIntent.task(histories.last()))
        assertEquals(selected,owner.messages.first().displayText)
    }

    @Test fun manuallySentUnchangedSelectionKeepsExactReferenceIdentityAndCannotDispatchCopiedCommands()=runMainTest {
        val selected="  Find coffee shops nearby  "
        var captured:List<LumoMessage>?=null
        val owner=LumoConversation(app,selected,null,provider=ChatProvider.LUMO,manualOnline=true,selectedTextSearch=true,
            completion=ChatCompletionBackend { _,history,_,visual,_ ->
                assertFalse(visual);captured=history;"Synthetic selected-text explanation."
            },placeLookup={ _,_ -> error("Sending selected reference must not dispatch Maps") }).also(owners::add)
        owner.start()
        assertEquals(selected,owner.draft);assertTrue(owner.messages.isEmpty());assertEquals(0,owner.submitted)
        assertTrue(owner.send(owner.draft,explicitOnline=true));waitUntil { !owner.busy }
        assertNull(owner.error);assertEquals(1,owner.submitted)
        assertEquals(selected,owner.messages.first().displayText)
        assertEquals(SelectedTextSearch.task(selected),requireNotNull(captured).single().text)
        assertNull(requireNotNull(captured).single().displayText)
        assertTrue(requireNotNull(captured).single().attachments.isEmpty())
        assertFalse(owner.locationConsentPending);assertTrue(owner.messages.last().tools.isEmpty())
    }

    @Test fun localTextFailureWithFusionOffKeepsItsProviderAndTruthfulRetryError()=runMainTest {
        LocalFusion.setEnabled(app,false)
        var calls=0
        val owner=LumoConversation(app,text,null,provider=ChatProvider.LOCAL,selectedTextSearch=true,
            completion=ChatCompletionBackend { _,history,_,visual,_ ->
                calls++;assertFalse(visual);assertTrue(history.single().attachments.isEmpty())
                throw IOException("Synthetic selected model is not installed. Nothing was sent online.")
            }).also(owners::add)
        owner.start();waitUntil { !owner.busy }
        assertEquals(1,calls);assertEquals(ChatProvider.LOCAL,owner.provider)
        assertEquals(1,owner.messages.size);assertEquals(text,owner.messages.single().displayText)
        assertTrue(owner.error.orEmpty().contains("selected model is not installed"))
        assertFalse(LocalFusion.enabled(app));assertEquals(1,owner.submitted)
    }

    @Test fun anExplicitPhotoSearchRetainsItsImageAndVisualPrompt()=runMainTest {
        val image=Bitmap.createBitmap(24,24,Bitmap.Config.ARGB_8888)
        var calls=0
        val owner=LumoConversation(app,null,image,provider=ChatProvider.LOCAL,
            completion=ChatCompletionBackend { _,history,_,visual,_ ->
                calls++;assertTrue(visual);assertEquals(1,history.single().attachments.flatMap { it.images }.size)
                "Synthetic explicit photo answer."
            }).also(owners::add)
        try { owner.start();waitUntil { !owner.busy };assertNull(owner.error);assertEquals(1,calls) }
        finally { image.recycle() }
    }


    @Test fun copiedPdfCommandReachesTheTextModelInsteadOfExecutingAnEdit()=runMainTest {
        var calls=0
        val owner=LumoConversation(app,"Delete PDF page 2",null,provider=ChatProvider.LOCAL,selectedTextSearch=true,
            completion=ChatCompletionBackend { _,history,prompt,visual,_ ->
                calls++;assertFalse(visual);assertTrue(prompt.contains(SelectedTextSearch.FOCUS))
                assertTrue(history.single().selectedTextReference);assertNull(history.single().displayText)
                "Synthetic explanation of the selected PDF instruction."
            }).also(owners::add)
        owner.start();waitUntil { !owner.busy }
        assertEquals(1,calls);assertNull(owner.error)
        assertEquals("Delete PDF page 2",owner.messages.first().displayText)
        assertTrue(owner.messages.first().selectedTextReference)
        assertTrue(owner.messages.all { it.tools.isEmpty() && it.attachments.isEmpty() && it.request?.events.orEmpty().isEmpty() })
    }

    @Test fun savedCopiedMapsRequestRetriesAsReferenceAfterReopeningWithoutMaps()=runMainTest {
        saveReloadAndRetryReference("Find coffee shops nearby")
    }
    @Test fun savedCopiedSettingsRequestRetriesAsReferenceAndLaterTypedSettingStillWorks()=runMainTest {
        val (owner,histories)=saveReloadAndRetryReference("turn off chat history saving")
        val before=histories.size
        assertTrue(ChatHistoryStore.savingEnabled(app))
        assertTrue(owner.send("turn off chat history saving"));waitUntil { !owner.busy }
        assertFalse("A new typed request still owns its ordinary settings action",ChatHistoryStore.savingEnabled(app))
        assertEquals(before,histories.size)
        assertFalse(owner.messages.last { it.role=="user" }.selectedTextReference)
        ChatHistoryStore.setSavingEnabled(app,true)
    }
    @Test fun savedCopiedPdfRequestRetriesAsReferenceAfterProviderTransferWithoutPdfTools()=runMainTest {
        saveReloadAndRetryReference("Delete PDF page 2",ChatProvider.LUMO)
    }

    private suspend fun saveReloadAndRetryReference(selected:String,destination:ChatProvider=ChatProvider.LOCAL):Pair<LumoConversation,MutableList<List<LumoMessage>>> {
        ChatHistoryStore.setSavingEnabled(app,true)
        val original=LumoConversation(app,selected,null,provider=ChatProvider.LOCAL,selectedTextSearch=true,
            completion=ChatCompletionBackend { _,_,_,_,_ -> throw IOException("Synthetic interruption before selected-text answer") }).also(owners::add)
        original.start();waitUntil { !original.busy }
        assertEquals(RequestPhase.FAILED,original.messages.single().request?.phase)
        val now=System.currentTimeMillis()
        val record=StoredLumoChat(UUID.randomUUID().toString(),"Reference",now-1,now,original.messages.toList(),provider="local",origin=ChatOrigin.SCREEN)
        try {
            ChatHistoryStore.save(app,record)
            val loaded=requireNotNull(ChatHistoryStore.load(app,record.id))
            assertEquals(record.messages,loaded.messages)
            assertTrue(loaded.messages.single().selectedTextReference)
            val histories=mutableListOf<List<LumoMessage>>()
            val reopened=LumoConversation(app,null,null,provider=destination,homeChat=true,
                completion=ChatCompletionBackend { _,history,prompt,visual,_ ->
                    assertFalse(visual)
                    if (history.last().selectedTextReference) assertTrue(prompt.contains(SelectedTextSearch.FOCUS))
                    assertFalse(prompt.contains(LumoPromptSettings.PHOTO_FOCUS));histories+=history
                    "Synthetic reference explanation after saved retry."
                },placeLookup={ _,_ -> error("Reopened selected reference must not call Maps") }).also(owners::add)
            reopened.restore(loaded.messages,loaded.draft)
            assertTrue(histories.isEmpty());assertFalse(reopened.busy)
            reopened.retry();waitUntil { !reopened.busy }
            assertEquals(1,histories.size);assertNull(reopened.error)
            assertEquals(selected,reopened.messages.first().displayText)
            assertEquals(SelectedTextSearch.task(selected),reopened.messages.first().text)
            assertNull(histories.single().single().displayText)
            assertTrue(histories.single().single().selectedTextReference)
            assertFalse(reopened.locationConsentPending)
            assertTrue(ChatHistoryStore.savingEnabled(app))
            assertTrue(reopened.messages.all { it.tools.isEmpty() && it.attachments.isEmpty() && it.request?.events.orEmpty().isEmpty() })
            assertTrue(reopened.send("Explain that another way."));waitUntil { !reopened.busy }
            assertEquals(2,histories.size)
            assertNull(histories.last().first().displayText)
            assertTrue(histories.last().first().selectedTextReference)
            assertEquals("Explain that another way.",histories.last().last().displayText)
            assertFalse(histories.last().last().selectedTextReference)
            assertNull(OnlineLookupIntent.task(histories.last()))
            assertNull(NearbySearchAssist.localQuery(histories.last()))
            return reopened to histories
        } finally { ChatHistoryStore.deleteAll(app) }
    }

    @Test fun savedReferenceIsExcludedFromPersonalMemoryWhileTypedFactsRemainLearnable()=runMainTest {
        ChatHistoryStore.setSavingEnabled(app,true)
        UserMemoryStore.setEnabled(app,true);UserMemoryStore.setAutoLearn(app,true)
        UserMemoryStore.save(app,"")
        val quoted="My name is Reference Impostor and I prefer very long answers."
        val typed="I prefer concise replies and metric units."
        val reference=LumoMessage("user",SelectedTextSearch.task(quoted),displayText=quoted,selectedTextReference=true)
        val ordinary=LumoMessage("user",typed)
        val now=System.currentTimeMillis()
        val record=StoredLumoChat(UUID.randomUUID().toString(),"Reference",now-1,now,listOf(reference,ordinary),provider="local")
        try {
            ChatHistoryStore.save(app,record)
            val loaded=requireNotNull(ChatHistoryStore.load(app,record.id))
            var calls=0
            assertEquals(1,UserMemoryStore.learn(app,loaded) { _,input ->
                calls++;assertFalse(input.contains("Reference Impostor"));assertTrue(input.contains(typed))
                """{"memories":[{"id":"${ordinary.id}","quote":"$typed"},{"id":"${reference.id}","quote":"$quoted"}]}"""
            })
            assertEquals(1,calls);assertTrue(UserMemoryStore.document.value.contains(typed))
            assertFalse(UserMemoryStore.document.value.contains("Reference Impostor"))
        } finally { UserMemoryStore.save(app,"");ChatHistoryStore.deleteAll(app) }
    }

    @Test fun referenceIdentityInvalidatesSummariesAndRevisionsWhileLegacyOrdinaryRecordsDefaultFalse()=runMainTest {
        ChatHistoryStore.setSavingEnabled(app,true)
        val now=System.currentTimeMillis()
        val message=LumoMessage("user","Ordinary typed words",id="ordinary-message")
        val chat=StoredLumoChat(UUID.randomUUID().toString(),"Ordinary",now-1,now,listOf(message))
        try {
            ChatHistoryStore.save(app,chat)
            val manifest=File(app.noBackupFilesDir,"lumo-chats/${chat.id}/chat.json")
            assertTrue(manifest.isFile)
            assertFalse("Legacy false-only format stays optional",manifest.readText().contains("selectedTextReference"))
            assertFalse(requireNotNull(ChatHistoryStore.load(app,chat.id)).messages.single().selectedTextReference)
            val marked=message.copy(selectedTextReference=true)
            assertNotEquals(ChatContextSummary.fingerprint(listOf(message)),ChatContextSummary.fingerprint(listOf(marked)))
            val revision=ChatContentRevision(now).apply { restore(chat,durable=true) }
            assertTrue(revision.version(listOf(marked),"",chat.provider,chat.origin,now+1)>now)
        } finally { ChatHistoryStore.deleteAll(app) }
    }

    @Test fun localOnlyNativeGoogleNeedsAnExplicitSendAndStillHasAnExactFallbackWhenAbsent() {
        UIPreferences(app).setUseGoogleLensOnly(true)
        ChatRoutingSettings.setLocalOnly(app,true)
        val probe=Intent(Intent.ACTION_WEB_SEARCH).setPackage("com.google.android.googlequicksearchbox")
        val resolved=ResolveInfo().apply { activityInfo=ActivityInfo().apply { packageName="com.google.android.googlequicksearchbox";name="SyntheticTextSearch" } }
        shadowOf(app.packageManager).addResolveInfoForIntent(probe,resolved)
        val session=SelectedTextSearchSession(text).also(sessions::add)
        session.prepareEnabled(app);session.prepare(app,"Google")
        assertFalse(session.launchNativeGoogle(app));assertNull(shadowOf(app).nextStartedActivity)
        assertTrue(session.launchNativeGoogle(app,explicitSend=true))
        assertEquals(text,shadowOf(app).nextStartedActivity.getStringExtra(SearchManager.QUERY))
        shadowOf(app.packageManager).removeResolveInfosForIntent(probe,"com.google.android.googlequicksearchbox")
        assertFalse(session.launchNativeGoogle(app,explicitSend=true))
        assertEquals(text,Uri.parse(session.prepare(app,"Google")).getQueryParameter("q"))
        assertNull(shadowOf(app).nextStartedActivity)
    }

    private fun runMainTest(block:suspend CoroutineScope.()->Unit)=runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val pending=scope.async(start=CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(15_000) {
                while(!pending.isCompleted){shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10));delay(5)}
            }
            pending.await()
        } finally { scope.cancel() }
    }
    private suspend fun waitUntil(condition:()->Boolean) {
        withTimeout(10_000) { while(!condition())delay(5) }
    }
}
