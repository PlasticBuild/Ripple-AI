package com.plasticbuild.ripple

import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class QueuedConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().putBoolean("assistant_help_enabled", false).commit()
        ForegroundReplyFixture.pin(app)
        val owner = SupervisorJob(); val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            operation.await()
        } } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun await(test: () -> Boolean) { withTimeout(10_000) { while (!test()) delay(10) } }
    private fun chat(backend: ChatCompletionBackend) = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL, completion = backend)

    @Test fun rejectingAnOversizedPasteDoesNotCutOffTheDraftOrSendAPrefix() = onMain {
        var calls=0
        val chat=chat(ChatCompletionBackend { _, _, _, _, _ -> calls++; "unexpected" })
        try {
            chat.draft="Existing text"
            assertTrue(chat.setDraftSelection(chat.draft, 2, 5))
            val paste = "q".repeat(15_999) + "\uD83D\uDE80"
            chat.draft=paste
            assertEquals("Existing text",chat.draft)
            assertEquals(2,chat.draftSelection.start)
            assertEquals(5,chat.draftSelection.end)
            assertTrue(chat.draftNotice.orEmpty().contains("16,000"))
            assertFalse(chat.send(paste))
            assertTrue(chat.messages.isEmpty())
            assertEquals(0,calls)
            chat.draft="ok"
            assertNull(chat.draftNotice)
        } finally { chat.close() }
    }

    @Test fun directScenarioInputKeepsItsOwnReferenceBudgetWithoutTruncation() = onMain {
        val chat = chat(ChatCompletionBackend { _, _, _, _, _ -> error("unexpected model call") })
        try {
            val header = "Explore scenario: What changes?\nSources:\n"
            assertFalse(chat.send(header + "x".repeat(34_001)))
            assertTrue(chat.messages.isEmpty())
            val request = header + "z".repeat(16_020) + " end"
            assertTrue(chat.send(request))
            // Send accepts the turn before its coroutine commits the user row.
            await { chat.messages.isNotEmpty() || !chat.busy }
            val submitted = chat.messages.single { it.role == "user" }
            assertEquals(request, submitted.text)
            assertEquals(request, submitted.displayText)
        } finally { chat.close() }
    }

    @Test fun sendQueueOnlyDoesNotSendOrClearIdenticalUnsubmittedText() = onMain {
        val history=mutableListOf<List<LumoMessage>>()
        val chat=chat(ChatCompletionBackend { _, msgs, _, _, _ ->
            history += msgs
            if(history.size == 1) awaitCancellation()
            "reply"
        })
        try {
            assertTrue(chat.send("Explain rainbows")); await { history.size==1 }
            assertTrue(chat.queueMessage("Give an example"))
            val id=chat.queuedMessages.single().id
            chat.beginQueuedMessageEdit(id)
            chat.updateQueuedMessageEdit("x".repeat(16_002))
            assertEquals("Give an example",chat.queuedMessageEditText)
            assertNotNull(chat.queueEditNotice)
            chat.cancelQueuedMessageEdit()
            chat.stop()
            await { !chat.busy }
            chat.draft="Give an example"
            assertTrue(chat.sendQueued(includeDraft=false))
            await { history.size==2 && !chat.busy }
            assertEquals("Give an example",chat.draft)
            assertEquals("Give an example",history.last().last { it.role=="user" }.text)
            assertTrue(chat.queuedMessages.isEmpty())
        } finally { chat.close() }
    }

    @Test fun successSendsEditedQueuedPartsTogetherAndKeepsTheirSeparatePresentation() = onMain {
        val release = CompletableDeferred<Unit>(); val observed = mutableListOf<List<LumoMessage>>()
        val conversation = chat(ChatCompletionBackend { _, history, _, _, _ ->
            observed += history; if (observed.size == 1) release.await(); "answer ${observed.size}"
        })
        try {
            assertEquals(0, conversation.sentMessageRevision)
            assertTrue(conversation.send("Explain rainbows")); await { observed.size == 1 }
            assertEquals(1, conversation.sentMessageRevision)
            assertTrue(conversation.queueMessage("First follow-up")); assertTrue(conversation.queueMessage("Second follow-up"))
            assertEquals(1, conversation.sentMessageRevision)
            val first = conversation.queuedMessages.first().id
            conversation.beginQueuedMessageEdit(first); conversation.updateQueuedMessageEdit("Edited follow-up")
            assertTrue(conversation.saveQueuedMessageEdit()); release.complete(Unit)
            await { observed.size == 2 && !conversation.busy }
            assertEquals(2, conversation.sentMessageRevision)
            assertEquals("Edited follow-up\n\nSecond follow-up", observed.last().last().text)
            val batch = conversation.messages.first { it.queuedParts.isNotEmpty() }
            assertEquals(listOf("Edited follow-up", "Second follow-up"), batch.queuedParts.map { it.text })
            assertTrue(conversation.queuedMessages.isEmpty()); assertEquals(5, conversation.visibleRows.size)
        } finally { conversation.close() }
    }
    @Test fun stoppedAndFailedRepliesHoldTheQueueUntilAnExplicitSend() = onMain {
        var calls = 0
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> calls++; awaitCancellation() })
        try {
            conversation.send("Explain clouds"); await { calls == 1 }
            conversation.queueMessage("Keep this question"); conversation.stop(); delay(30)
            assertEquals(1, calls); assertTrue(conversation.queueHeld)
            assertEquals("Keep this question", conversation.queuedMessages.single().text)
        } finally { conversation.close() }
        val release = CompletableDeferred<Unit>(); calls = 0
        val failed = chat(ChatCompletionBackend { _, _, _, _, _ -> calls++; release.await(); throw IOException("Synthetic failure") })
        try {
            failed.send("Explain clouds"); await { calls == 1 }; failed.queueMessage("Kept after failure")
            release.complete(Unit); await { !failed.busy }
            assertTrue(failed.queueHeld); assertEquals(1, calls); assertEquals(1, failed.queuedMessages.size)
        } finally { failed.close() }
    }
    @Test fun invalidEditAndDraftBudgetLeaveThePreviousQueuedTextUntouched() = onMain {
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> awaitCancellation() })
        try {
            conversation.send("Explain snow"); assertTrue(conversation.queueMessage("a".repeat(15997)))
            conversation.draft = "b"; conversation.draft = "bb"; assertEquals("b", conversation.draft)
            val id = conversation.queuedMessages.single().id
            conversation.beginQueuedMessageEdit(id); conversation.updateQueuedMessageEdit(" ")
            assertFalse(conversation.saveQueuedMessageEdit()); assertEquals(15997, conversation.queuedMessages.single().text.length)
            conversation.cancelQueuedMessageEdit(); assertNull(conversation.queuedMessageEditId)
        } finally { conversation.close() }
    }
    @Test fun acceptedBatchPartsSurviveHistoryRoundTripWithoutStartingAProvider() = onMain {
        val parts = listOf(QueuedChatMessage(text = "first"), QueuedChatMessage(text = "second"))
        val message = LumoMessage("user", ChatQueue.joined(parts)!!, id = parts.last().id, queuedParts = parts)
        val id = UUID.randomUUID().toString(); val now = System.currentTimeMillis()
        ChatHistoryStore.save(app, StoredLumoChat(id, "Queued", now, now, listOf(message), provider = "local"))
        val restored = ChatHistoryStore.loadForMaintenance(app, id)!!.messages.single()
        assertEquals(parts, restored.queuedParts); assertEquals(message.text, restored.text); assertTrue(ChatQueue.valid(restored))
    }
    @Test fun eightQueuedPartsUseOneContextSlotAndReserveTheReplySlot() = onMain {
        val release = CompletableDeferred<Unit>(); var calls = 0
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> if (++calls == 1) release.await(); "answer" })
        try {
            conversation.restore(List(76) { LumoMessage(if (it % 2 == 0) "user" else "assistant", "Earlier $it") }, "")
            assertEquals(0, conversation.sentMessageRevision)
            conversation.send("Current question"); await { calls == 1 }
            assertEquals(1, conversation.sentMessageRevision)
            repeat(8) { assertTrue(conversation.queueMessage("Queued $it")) }
            assertFalse(conversation.queueMessage("Ninth must stay a draft"))
            release.complete(Unit); await { calls == 2 && !conversation.busy }
            assertEquals(2, conversation.sentMessageRevision)
            assertEquals(80, conversation.messages.size)
            assertEquals(8, conversation.messages.single { it.queuedParts.isNotEmpty() }.queuedParts.size)
        } finally { conversation.close() }
    }
    @Test fun refusingQueuedPhotoSharingKeepsEveryPartAndDoesNotDispatchTheProvider() = onMain {
        OnlineMediaSettings.setAskEveryTime(app, true)
        val release = CompletableDeferred<Unit>(); var calls = 0
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LUMO,
            completion = ChatCompletionBackend { _, _, _, _, _ -> calls++; release.await(); "answer" })
        try {
            val photo = LumoAttachment("photo", listOf(LumoImage(PhotoPrivacyFixtures.JPEG)))
            conversation.restore(listOf(LumoMessage("user", "Earlier photo", listOf(photo)), LumoMessage("assistant", "Earlier answer")), "")
            assertFalse(conversation.send("Explain its colors")); assertTrue(conversation.mediaConsentPending)
            conversation.chooseOnlineMedia(OnlineMediaMode.ERASE_METADATA)
            await { calls == 1 }; assertTrue(conversation.queueMessage("Queued follow-up"))
            release.complete(Unit); await { conversation.mediaConsentPending }
            conversation.chooseOnlineMedia(null); delay(30)
            assertEquals(1, calls); assertTrue(conversation.queueHeld)
            assertFalse(conversation.queueDispatchPending); assertEquals("Queued follow-up", conversation.queuedMessages.single().text)
        } finally { conversation.close() }
    }
    @Test fun anUnmountedAssistantSenderCannotLaunchAQueuedPhoneOrScreenHandoff() = onMain {
        val release = CompletableDeferred<Unit>(); var providerCalls = 0; var handoffs = 0
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> providerCalls++; release.await(); "answer" })
        try {
            val owner = Any()
            conversation.bindQueuedSubmit(owner) { handoffs++; true }
            conversation.send("Explain hail"); await { providerCalls == 1 }
            conversation.queueMessage("Keep this follow-up")
            conversation.unbindQueuedSubmit(owner); release.complete(Unit)
            await { !conversation.busy }; delay(30)
            assertEquals(0, handoffs); assertEquals(1, providerCalls)
            assertTrue(conversation.queueHeld); assertEquals(1, conversation.queuedMessages.size)
        } finally { conversation.close() }
    }
    @Test fun aChangedPrivacyPolicyRequiresReviewBeforeAutomaticQueuedDispatch() = onMain {
        val release = CompletableDeferred<Unit>(); var calls = 0
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> calls++; release.await(); "answer" })
        try {
            conversation.send("Explain fog"); await { calls == 1 }
            conversation.queueMessage("Keep this next question")
            OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
            release.complete(Unit); await { !conversation.busy }; delay(30)
            assertEquals(1, calls); assertTrue(conversation.queueHeld); assertEquals(1, conversation.queuedMessages.size)
        } finally { conversation.close() }
    }
    @Test fun rejectedAssistantHandoffLeavesTheOriginalQueuedPartsEditable() = onMain {
        val release = CompletableDeferred<Unit>(); var calls = 0
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> calls++; release.await(); "answer" })
        try {
            val owner = Any()
            conversation.bindQueuedSubmit(owner) {
                conversation.rejectQueuedSend("Select the screen and send that request directly. Your queued text is kept.")
            }
            conversation.send("Explain frost"); await { calls == 1 }
            conversation.queueMessage("Ask about the screen"); val id = conversation.queuedMessages.single().id
            release.complete(Unit); await { !conversation.busy }; delay(30)
            assertTrue(conversation.queueHeld); assertFalse(conversation.queueDispatchPending); assertEquals(1, calls)
            conversation.beginQueuedMessageEdit(id); assertEquals(id, conversation.queuedMessageEditId)
        } finally { conversation.close() }
    }
    @Test fun busySendCountsTheDifferentPreservedDraftBeforeQueuingMoreText() = onMain {
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> awaitCancellation() })
        try {
            assertTrue(conversation.send("Explain snow"))
            conversation.draft = "d".repeat(10000)
            assertFalse(conversation.send("q".repeat(6000), fromVoice = true))
            assertTrue(conversation.queuedMessages.isEmpty()); assertEquals(10000, conversation.draft.length)
            assertTrue(conversation.queueMessage("q".repeat(5998)))
            assertEquals(10000, conversation.draft.length)
            assertTrue(ChatQueue.withinCharacters(conversation.queuedMessages.toList(), conversation.draft))
        } finally { conversation.close() }
    }
    @Test fun queuingTheExactComposerDraftDoesNotCountItsCharactersTwice() = onMain {
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> awaitCancellation() })
        try {
            assertTrue(conversation.send("Explain hail"))
            conversation.draft = "q".repeat(16000)
            assertTrue(conversation.queueMessage(conversation.draft))
            assertEquals("", conversation.draft)
            assertEquals(16000, conversation.queuedMessages.single().text.length)
        } finally { conversation.close() }
    }
    @Test fun admissionAtSeventyEightContextMessagesKeepsTheDraftOutOfAnUnsendableQueue() = onMain {
        var calls = 0
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> calls++; awaitCancellation() })
        try {
            conversation.restore(List(77) { LumoMessage(if (it % 2 == 0) "user" else "assistant", "Earlier $it") }, "")
            assertTrue(conversation.send("Current question")); await { calls == 1 }
            assertEquals(78, conversation.messages.size)
            conversation.draft = "Keep this draft"
            assertFalse(conversation.queueMessage(conversation.draft))
            assertEquals("Keep this draft", conversation.draft); assertTrue(conversation.queuedMessages.isEmpty())
            assertEquals("This chat is full. Keep this draft or start a new chat.", conversation.queueNotice)
        } finally { conversation.close() }
    }
    @Test fun aBusyQueuedMessageEditorPreventsAnotherSendFromChangingThePartList() = onMain {
        val conversation = chat(ChatCompletionBackend { _, _, _, _, _ -> awaitCancellation() })
        try {
            assertTrue(conversation.send("Explain frost")); assertTrue(conversation.queueMessage("First queued text"))
            val id = conversation.queuedMessages.single().id
            conversation.beginQueuedMessageEdit(id)
            assertFalse(conversation.send("Second queued text", fromVoice = true))
            assertEquals(id, conversation.queuedMessageEditId)
            assertEquals(listOf("First queued text"), conversation.queuedMessages.map { it.text })
        } finally { conversation.close() }
    }
    @Test fun changingOnlyTheDuckModelKeepsTheQueuedFollowupForReviewAfterASuccessfulReply() = onMain {
        DuckAiSettings.setModel(app, "gpt-6-luna")
        ProviderRegistry.refresh(app)
        val originalProvider = requireNotNull(ProviderRegistry.resolve(app, ChatProvider.DUCK.key))
        val release = CompletableDeferred<Unit>(); var calls = 0
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.DUCK,
            completion = ChatCompletionBackend { _, _, _, _, _ ->
                if (++calls == 1) release.await()
                "Completed Duck reply $calls"
            })
        val host = Any(); conversation.duckWebsite.attach(host, true)
        try {
            assertTrue(conversation.send("First public question")); await { calls == 1 }
            conversation.draft = "Keep my separate draft"
            assertTrue(conversation.queueMessage("Queued under the original Duck model"))
            val queued = conversation.queuedMessages.single()
            // Both models have the same image capability and unchanged provider record:
            // this must exercise the model-id fingerprint, not another settings guard.
            DuckAiSettings.setModel(app, "gpt-5.4-mini")
            assertEquals(originalProvider, ProviderRegistry.resolve(app, ChatProvider.DUCK.key))
            assertTrue(conversation.duckWebsite.canDispatchQueued())
            release.complete(Unit)
            await { !conversation.busy && (conversation.queueHeld || calls > 1) }
            assertEquals(1, calls); assertNull(conversation.error)
            assertEquals("Completed Duck reply 1", conversation.messages.last().text)
            assertTrue(conversation.queueHeld); assertFalse(conversation.queueDispatchPending)
            assertEquals(listOf(queued), conversation.queuedMessages.toList())
            assertEquals("Keep my separate draft", conversation.draft)
            assertFalse(conversation.messages.any { it.queuedParts.isNotEmpty() })
        } finally { conversation.close() }
    }
    @Test fun aPausedDuckHostKeepsQueuedTextUncommittedUntilForegroundAndAnExplicitSend() = onMain {
        DuckAiSettings.setModel(app, "gpt-6-luna")
        val release = CompletableDeferred<Unit>(); var calls = 0
        val observed = mutableListOf<List<LumoMessage>>()
        val conversation = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.DUCK,
            completion = ChatCompletionBackend { _, history, _, _, _ ->
                observed += history.toList()
                if (++calls == 1) release.await()
                "Completed Duck reply $calls"
            })
        val host = Any(); conversation.duckWebsite.attach(host, true)
        try {
            assertFalse(BackgroundResponseSettings.enabled(app)) // Existing foreground fixture does not mask the per-host guard.
            assertTrue(conversation.send("First public question")); await { calls == 1 }
            assertTrue(conversation.queueMessage("Wait for my Duck chat"))
            val queued = conversation.queuedMessages.single()
            conversation.duckWebsite.paused(host) // Only this website host pauses; the conversation is still alive.
            assertFalse(conversation.duckWebsite.canDispatchQueued())
            release.complete(Unit)
            await { !conversation.busy && (conversation.queueHeld || calls > 1) }
            assertEquals(1, calls); assertNull(conversation.error)
            assertTrue(conversation.queueHeld); assertFalse(conversation.queueDispatchPending)
            assertEquals(listOf(queued), conversation.queuedMessages.toList())
            assertEquals(1, conversation.messages.count { it.role == "user" })
            assertFalse(conversation.messages.any { it.queuedParts.isNotEmpty() })
            conversation.duckWebsite.resumed(host); yield()
            assertTrue(conversation.duckWebsite.canDispatchQueued())
            assertEquals(1, calls); assertTrue(conversation.queueHeld)
            assertTrue(conversation.sendQueued(includeDraft = false))
            await { calls == 2 && !conversation.busy }
            assertTrue(conversation.queuedMessages.isEmpty())
            assertEquals(queued.id, conversation.messages.single { it.queuedParts.isNotEmpty() }.id)
            assertEquals("Wait for my Duck chat", observed.last().last().text)
        } finally { conversation.close() }
    }
}
