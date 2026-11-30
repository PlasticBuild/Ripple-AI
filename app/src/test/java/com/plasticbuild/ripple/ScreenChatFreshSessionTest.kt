package com.plasticbuild.ripple

import android.os.Looper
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
import java.io.IOException

/** Actual screen-session ownership/history/privacy paths. No start/send, HTTP, JNI or audio. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class ScreenChatFreshSessionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val saved = mutableListOf<StoredLumoChat>()
    private val textSessions = mutableListOf<SelectedTextSearchSession>()
    private fun <T> onMain(block: suspend () -> T): T = runBlocking {
        val result = CoroutineScope(Dispatchers.Main.immediate).async { block() }
        withTimeout(10_000) { while (!result.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        result.await()
    }
    private fun chat(url: String) = requireNotNull(LumoSupport.conversation(url))
    private fun create(provider: ChatProvider = ChatProvider.LOCAL, ghost: Boolean = false): String = onMain {
        when (provider) {
            ChatProvider.LOCAL -> LumoSupport.prepareLocalDraft(app, ghost)
            ChatProvider.BRAVE -> LumoSupport.prepareBraveText(app, "Synthetic selected words", ghost = ghost)
            else -> { LumoSupport.prepareText(app, "Synthetic selected words", ghost = ghost); LumoSupport.currentUrl() }
        }
    }
    private fun fresh(url: String, provider: ChatProvider = chat(url).provider, current: () -> Boolean = { true }) =
        onMain { LumoSupport.startFreshSearch(app, url, provider, current) }
    @Before fun setup() {
        LumoSupport.endSession()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        EngineSupport.NAMES.forEach { EngineSupport.setEnabled(app, it, true) }
        LumoSupport.saveChat = { _, record -> saved += record }
    }
    @After fun cleanup() {
        // Failure injection belongs to this test only. Restore a successful
        // synthetic writer before close can enqueue this owner's final archive.
        LumoSupport.saveChat = { _, record -> saved += record }
        try {
            textSessions.forEach(SelectedTextSearchSession::close)
            LumoSupport.endSession()
            onMain {
                // Join an already admitted write before retrying: Retry ignores
                // an active writer, including one admitted by the failed test.
                try { LumoSupport.awaitRetiredSearchArchives() } catch (_: IOException) { }
                LumoSupport.retryPendingArchives()
                LumoSupport.awaitRetiredSearchArchives()
            }
            assertFalse("Failure injection must not leak a pending archive", LumoSupport.hasPendingArchives())
        } finally {
            LumoSupport.saveChat = { context, record -> ChatHistoryStore.save(context, record) }
        }
    }

    @Test fun ordinaryFreshChatSavesSourceAndKeepsOnlyItsProviderWithoutAnAutomaticRequest() {
        listOf(ChatProvider.LOCAL, ChatProvider.LUMO, ChatProvider.BRAVE).forEach { provider ->
            val before = create(provider)
            val source = chat(before)
            source.restore(listOf(LumoMessage("user", "Synthetic previous question"),
                LumoMessage("assistant", "Synthetic previous answer", attachments = listOf(LumoAttachment("Old file", text = "Old context")))), "Unsent old draft")
            val after = fresh(before, provider)
            assertNotEquals(before, after); assertNull(LumoSupport.conversation(before)); assertFalse(source.canExportFiles())
            val next = chat(after)
            assertEquals(provider, next.provider); assertFalse(next.ghost)
            assertTrue(next.messages.isEmpty()); assertTrue(next.stagedAttachments.isEmpty()); assertEquals("", next.draft)
            assertEquals(0, next.submitted); assertFalse(next.busy); assertFalse(next.mediaConsentPending)
            assertTrue(saved.any { it.provider == provider.key && it.draft == "Unsent old draft" && it.messages.size == 2 })
            LumoSupport.closeSearchConversation(after)
        }
    }

    @Test fun freshChatResetsGhostUnlessThePermanentPreferenceIsEnabled() {
        val private = create(ghost = true)
        chat(private).restore(listOf(LumoMessage("user", "Never store this private question")), "Private draft")
        val normal = fresh(private)
        assertFalse(chat(normal).ghost); assertTrue(saved.isEmpty())
        GhostPreferences.setKeepOn(app, true)
        val permanent = fresh(normal)
        assertTrue(chat(permanent).ghost); assertTrue(chat(permanent).noLearning)
        assertTrue(chat(permanent).messages.isEmpty()); assertEquals(0, chat(permanent).submitted)
        val again = fresh(permanent)
        assertTrue(chat(again).ghost); assertTrue(saved.isEmpty())
    }

    @Test fun failedSaveKeepsTheOriginalChatAndItsUnsentDraft() {
        val before = create(); val source = chat(before)
        source.restore(listOf(LumoMessage("user", "Keep the original")), "Keep the draft")
        LumoSupport.saveChat = { _, _ -> throw IOException("Disk full") }
        assertTrue(runCatching { fresh(before) }.exceptionOrNull() is IOException)
        assertSame(source, chat(before)); assertTrue(source.canExportFiles())
        assertEquals("Keep the draft", source.draft); assertEquals("Keep the original", source.messages.single().text)
        LumoSupport.saveChat = { _, record -> saved += record }
    }

    @Test fun staleParentWrongProviderAndPendingAttachmentsCannotReplaceTheOwner() {
        val before = create(); val source = chat(before)
        assertTrue(runCatching { fresh(before, ChatProvider.LUMO) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { fresh(before, current = { false }) }.exceptionOrNull() is IOException)
        val pending = LumoAttachment("Unsent attachment", text = "Private input")
        onMain { assertTrue(source.stageAttachment { pending }) }
        assertTrue(runCatching { fresh(before) }.exceptionOrNull() is IOException)
        assertSame(source, chat(before)); assertSame(pending, source.stagedAttachments.single()); assertEquals(0, source.submitted)
    }

    @Test fun editsOrStaleCallbacksDuringSavingKeepTheCurrentOwner() {
        val before = create(); val source = chat(before)
        source.restore(listOf(LumoMessage("user", "Synthetic question")), "Before save")
        LumoSupport.saveChat = { _, record -> saved += record; source.draft = "Typed during saving" }
        assertTrue(runCatching { fresh(before) }.exceptionOrNull() is IOException)
        assertSame(source, chat(before)); assertEquals("Typed during saving", source.draft)
        var parentCurrent = true
        LumoSupport.saveChat = { _, record -> saved += record; parentCurrent = false }
        assertTrue(runCatching { fresh(before, current = { parentCurrent }) }.exceptionOrNull() is IOException)
        assertSame(source, chat(before)); assertEquals(0, source.submitted)
    }

    @Test fun replacingAtTheSessionLimitDoesNotEvictUnrelatedChatsOrAcceptOldCallbacks() {
        val first = create(); val second = create(); val third = create()
        val keptSecond = chat(second); val keptThird = chat(third)
        val replacement = fresh(first)
        assertSame(keptSecond, chat(second)); assertSame(keptThird, chat(third)); assertNotNull(chat(replacement))
        assertTrue(runCatching { fresh(first, ChatProvider.LOCAL) }.exceptionOrNull() is IOException)
        assertNotNull(chat(replacement)); assertEquals(0, chat(replacement).submitted)
    }

    @Test fun selectedTextCacheCannotRestoreTheRetiredChatAndOwnsTheFreshReplacementOnClose() {
        val selected = SelectedTextSearchSession("Synthetic selected text").also(textSessions::add)
        val previous = requireNotNull(selected.prepare(app, "Local AI"))
        val next = fresh(previous)
        assertFalse(selected.replacePreparedChat("Lumo", previous, next))
        val otherProvider = create(ChatProvider.LUMO)
        assertFalse(selected.replacePreparedChat("Local AI", previous, otherProvider))
        assertTrue(selected.replacePreparedChat("Local AI", previous, next))
        assertFalse(selected.replacePreparedChat("Local AI", previous, next))
        assertEquals(next, selected.prepare(app, "Local AI")); assertEquals(0, chat(next).submitted)
        selected.close(); assertNull(LumoSupport.conversation(next))
        assertFalse(selected.replacePreparedChat("Local AI", next, previous))
    }

    @Test fun explicitScreenGhostRoundTripRetainsUnsentTextButNeverReplaysHistoryOrCapture() {
        val sourceUrl = create(ChatProvider.LUMO)
        val unrelated = create(ChatProvider.LOCAL)
        val keptUnrelated = chat(unrelated)
        chat(sourceUrl).restore(listOf(LumoMessage("user", "Synthetic prior selected words")), "Ordinary unsent draft")
        var url = sourceUrl
        for (enabled in listOf(true, false)) {
            val previous = chat(url)
            val browser = previous.browserSessionId()
            val before = url
            url = onMain { LumoSupport.setSearchGhost(app, before, enabled) { true } }
            assertNotEquals(before, url); assertNull(LumoSupport.conversation(before))
            assertFalse(BrowserPrivacy.isSessionActive(requireNotNull(browser)))
            assertTrue(runCatching { previous.browserSessionId() }.isFailure)
            val next = chat(url)
            assertEquals(ChatProvider.LUMO, next.provider); assertEquals(enabled, next.ghost)
            assertEquals("Ordinary unsent draft", next.draft); assertTrue(next.messages.isEmpty()); assertTrue(next.stagedAttachments.isEmpty())
            assertEquals(0, next.submitted); assertFalse(next.busy); assertFalse(next.mediaConsentPending)
            assertSame(keptUnrelated, chat(unrelated))
        }
        assertTrue(saved.any { it.draft == "Ordinary unsent draft" && !it.ghost })
        assertTrue(saved.none { it.ghost })
    }

    @Test fun exactDraftCursorAndSelectionSurviveBothScreenGhostReplacements() {
        val draft="Ripple160Test_Draft keep this unsent."
        val selections=listOf(ChatComposerSelection(0),ChatComposerSelection(7),ChatComposerSelection(draft.length),
            ChatComposerSelection(3,12),ChatComposerSelection(12,3))
        for (selection in selections) {
            var url=create(ChatProvider.LOCAL)
            chat(url).draft=draft
            assertTrue(chat(url).setDraftSelection(draft,selection.start,selection.end))
            for (enabled in listOf(true,false)) {
                val old=url
                url=onMain { LumoSupport.setSearchGhost(app,old,enabled) { true } }
                val next=chat(url)
                assertEquals(draft,next.draft);assertEquals(selection,next.draftSelection)
                assertEquals(enabled,next.ghost);assertTrue(next.messages.isEmpty());assertEquals(0,next.submitted)
                assertNull(LumoSupport.conversation(old))
            }
            LumoSupport.closeSearchConversation(url)
        }
    }

    @Test fun freshChatNeverInheritsTheRetiredDraftCursorAndExternalDraftChangesClamp() {
        val before=create();val previous=chat(before)
        previous.draft="1234567890"
        assertTrue(previous.setDraftSelection(previous.draft,9,3))
        previous.draft="tiny"
        assertEquals(ChatComposerSelection(4,3),previous.draftSelection)
        assertFalse(previous.setDraftSelection("stale draft",0,0))
        assertEquals(ChatComposerSelection(4,3),previous.draftSelection)
        val after=fresh(before)
        assertEquals("",chat(after).draft);assertEquals(ChatComposerSelection(),chat(after).draftSelection)
        assertFalse(previous.setDraftSelection("",0,0))
        chat(after).draft="New text"
        assertTrue(chat(after).setDraftSelection("New text",8,8))
        chat(after).draft=""
        assertEquals(ChatComposerSelection(),chat(after).draftSelection)
        chat(after).draft="Another draft"
        assertEquals(ChatComposerSelection(),chat(after).draftSelection)
    }

    @Test fun draftSelectionTransferRefusesChangedSourceOrDestinationAndQueuedEditKeepsTheDraft() {
        val sourceUrl=create();val targetUrl=create();val source=chat(sourceUrl);val target=chat(targetUrl)
        source.draft="same draft";target.draft="same draft"
        assertTrue(source.setDraftSelection(source.draft,2,7))
        assertTrue(target.copyDraftSelectionFrom(source,"same draft"))
        assertEquals(ChatComposerSelection(2,7),target.draftSelection)
        source.draft="different"
        assertFalse(target.copyDraftSelectionFrom(source,"same draft"))
        assertEquals(ChatComposerSelection(2,7),target.draftSelection)
        source.draft="same draft";target.draft="other target"
        assertFalse(target.copyDraftSelectionFrom(source,"same draft"))
        val queued=QueuedChatMessage(text="Synthetic queued part")
        source.queuedMessages.add(queued)
        val prior=source.draftSelection
        source.beginQueuedMessageEdit(queued.id)
        assertEquals("same draft",source.draft);assertEquals(prior,source.draftSelection)
        source.cancelQueuedMessageEdit()
        assertEquals("same draft",source.draft);assertEquals(prior,source.draftSelection)
    }

    @Test fun manualOnlinePrivacyOwnerDoesNotEraseRetainedDraftWhenThePanelStarts() {
        ChatRoutingSettings.setLocalOnly(app, true)
        try {
            val before = create(ChatProvider.LUMO)
            chat(before).draft = "Keep this unsent online text"
            val next = onMain { LumoSupport.setSearchGhost(app, before, true) { true } }
            onMain { chat(next).start() }
            assertEquals("Keep this unsent online text", chat(next).draft)
            assertTrue(chat(next).messages.isEmpty()); assertEquals(0, chat(next).submitted)
        } finally { ChatRoutingSettings.setLocalOnly(app, false) }
    }

    @Test fun explicitContinuePreparesLatestTurnAndDraftButDoesNotSendBeforeAdoption() {
        val before = create(ChatProvider.LOCAL)
        val source = chat(before)
        val seed = LumoMessage("user", "Original selected reference")
        val followup = LumoMessage("user", "Actual followup")
        source.restore(listOf(seed, LumoMessage("assistant", "Initial answer"), followup,
            LumoMessage("assistant", "Previous answer")), "Unsent next question")
        source.retainScreenSeed(seed.id)
        source.applyNoLearning(true)
        assertTrue(source.hasScreenFollowup())
        val next = onMain { LumoSupport.continueSearchWith(app, before, ChatProvider.LUMO) { true } }
        assertSame(source, chat(before)); assertNotEquals(before, next)
        val target = chat(next)
        assertEquals(ChatProvider.LUMO, target.provider); assertEquals(3, target.messages.size)
        assertEquals(followup.id, target.messages.last().id)
        assertEquals(RequestPhase.INTERRUPTED, target.messages.last().request?.phase)
        assertEquals("Unsent next question", target.draft)
        assertEquals(0, target.submitted); assertFalse(target.busy)
        assertTrue(target.noLearning)
        assertTrue(target.hasScreenFollowup()); assertEquals(4, source.messages.size)
    }

    @Test fun selectedTextContinueKeepsItsModeAndQuietContextAfterATypedFollowup() {
        val context = "SECONDARY CONTEXT: synthetic weather definition"
        val before = onMain { LumoSupport.prepareLocalText(app, "Synthetic selected words", context) }
        val source = chat(before)
        // A manual-online first send may be typed rather than a flagged automatic reference.
        val seed = LumoMessage("user", "Synthetic selected words")
        val followup = LumoMessage("user", "Explain this more simply")
        source.restore(listOf(seed, LumoMessage("assistant", "Synthetic initial answer"), followup), "Unsent next question")
        source.retainScreenSeed(seed.id)
        val next = onMain { LumoSupport.continueSearchWith(app, before, ChatProvider.LUMO) { true } }
        val target = chat(next)
        assertEquals(ChatProvider.LUMO, target.provider)
        assertTrue(target.hasSelectedTextRequest())
        assertTrue(target.systemPrompt().contains(SelectedTextSearch.FOCUS))
        assertTrue(target.systemPrompt().contains(context))
        assertEquals(followup.id, target.messages.last().id)
        assertEquals("Unsent next question", target.draft)
        assertEquals(0, target.submitted); assertFalse(target.busy)
    }

    @Test fun googleHistoryContinueUsesTheOriginalSeedKindAndDestinationPromptWithoutSending() {
        for (textSearch in listOf(true, false)) {
            val seed = LumoMessage("user", "Synthetic original reference", selectedTextReference = textSearch)
            val followup = LumoMessage("user", "Synthetic Google followup")
            val context = "SECONDARY CONTEXT: synthetic disambiguation"
            val next = onMain { LumoSupport.continueSearchFromHistory(app,
                listOf(seed, LumoMessage("assistant", "Synthetic initial answer"), followup),
                ChatProvider.BRAVE, false, { true }, draft = "Unsent Google draft", quietContext = context) }
            val target = chat(next)
            assertEquals(ChatProvider.BRAVE, target.provider)
            assertEquals(textSearch, target.hasSelectedTextRequest())
            assertEquals(textSearch, target.systemPrompt().contains(SelectedTextSearch.FOCUS))
            assertEquals(textSearch, target.systemPrompt().contains(context))
            assertEquals(followup.id, target.messages.last().id)
            assertEquals("Unsent Google draft", target.draft)
            assertEquals(0, target.submitted); assertFalse(target.busy)
            LumoSupport.closeSearchConversation(next)
        }
    }

    @Test fun failedContinueSaveDoesNotCreateTargetOrSendTheOriginalAgain() {
        val before = create(ChatProvider.LOCAL)
        val source = chat(before)
        source.restore(listOf(LumoMessage("user", "Keep original followup")), "Keep original draft")
        LumoSupport.saveChat = { _, _ -> throw IOException("Synthetic save refusal") }
        assertTrue(runCatching { onMain { LumoSupport.continueSearchWith(app, before, ChatProvider.LUMO) { true } } }
            .exceptionOrNull() is IOException)
        assertSame(source, chat(before)); assertEquals("Keep original draft", source.draft)
        assertEquals(0, source.submitted)
    }

    @Test fun screenGhostFailedSaveOrStaleContinuationKeepsTheOriginalPrivateBoundary() {
        val before = create(ChatProvider.LUMO); val previous = chat(before)
        previous.restore(listOf(LumoMessage("user", "Synthetic old record")), "Keep this draft")
        LumoSupport.saveChat = { _, _ -> throw IOException("Synthetic storage refusal") }
        assertTrue(runCatching { onMain { LumoSupport.setSearchGhost(app, before, true) { true } } }.exceptionOrNull() is IOException)
        assertSame(previous, chat(before)); assertFalse(previous.ghost); assertEquals("Keep this draft", previous.draft)
        var current = true
        LumoSupport.saveChat = { _, record -> saved += record; current = false }
        assertTrue(runCatching { onMain { LumoSupport.setSearchGhost(app, before, true) { current } } }.exceptionOrNull() is IOException)
        assertSame(previous, chat(before)); assertFalse(previous.ghost); assertEquals(0, previous.submitted)
        assertEquals("Keep this draft", previous.draft)
    }

    @Test fun screenGhostRefusesQueuedMessagesBeforeStoppingOrRetiringThatOwner() {
        val before = create(); val previous = chat(before)
        val queued = QueuedChatMessage(text = "Synthetic queued text must not be discarded")
        onMain { previous.queuedMessages += queued }
        assertTrue(runCatching { onMain { LumoSupport.setSearchGhost(app, before, true) { true } } }.exceptionOrNull() is IOException)
        assertSame(previous, chat(before)); assertSame(queued, previous.queuedMessages.single())
        assertFalse(previous.ghost); assertTrue(saved.isEmpty())
    }
}
