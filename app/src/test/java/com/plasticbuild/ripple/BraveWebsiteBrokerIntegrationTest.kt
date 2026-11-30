package com.plasticbuild.ripple

import android.net.Uri
import android.os.SystemClock
import java.io.File

import android.os.Looper
import kotlinx.coroutines.*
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
import java.time.Duration

/** Real request ownership and profile lifetimes; fake visible replies, no WebView or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BraveWebsiteBrokerIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val parent = SupervisorJob()
        val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try {
            withTimeout(10_000) {
                while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
                work.await()
            }
        } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun CoroutineScope.request(broker: BraveWebsiteBroker, query: String = "Explain this synthetic topic",
        history: List<BraveVisibleMessage> = emptyList(), purpose: BraveWebsitePurpose = BraveWebsitePurpose.ANSWER,
        recheck: () -> Unit = {}): Deferred<Result<BraveWebsiteReply>> = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { withContext(broker.requests) { BraveWebsiteRequests.request(query, history, purpose, recheck) } }
    }
    private suspend fun pending(broker: BraveWebsiteBroker): BraveWebsiteBroker.Request {
        withTimeout(5_000) { while (broker.pending == null) delay(1) }
        return requireNotNull(broker.pending)
    }
    private fun reply(text: String = "Synthetic answer") = BraveWebsiteReply(text, emptyList())

    @Test fun explicitScreenTextSkipsDuplicateApprovalWithoutHistoryOrBackgroundPermission() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, true)
        val broker = BraveWebsiteBroker(app, false, directScreenRequests = true) { true }
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
            withContext(broker.requests) { BraveWebsiteTextSend.run {
                BraveWebsiteRequests.request("Synthetic selected text", emptyList(), BraveWebsitePurpose.SCREEN_TEXT)
            } }
        } }
        try {
            val current = pending(broker)
            assertNotNull(current.prompt); assertTrue(current.directScreenSend)
            assertFalse(current.automaticHistory); assertFalse(broker.backgroundEligible(current))
            broker.accept(current, reply()); result.await().getOrThrow()
        } finally { broker.clearTransient(); result.cancelAndJoin() }
        broker.reviewNextSend()
        val reviewed = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
            withContext(broker.requests) { BraveWebsiteTextSend.run {
                BraveWebsiteRequests.request("Review this selection", emptyList(), BraveWebsitePurpose.SCREEN_TEXT)
            } }
        } }
        try { assertNull(pending(broker).prompt); broker.cancel(); assertTrue(reviewed.await().isFailure) }
        finally { broker.clearTransient(); reviewed.cancelAndJoin() }
    }

    @Test fun noConversationCapabilityFailsWithoutCreatingAWebsiteRequest() = onMain {
        val result = runCatching { BraveWebsiteRequests.request("Synthetic question", emptyList(), BraveWebsitePurpose.ANSWER) }
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test fun selectionAndPreviewDoNotSendAndHistoryRequiresExplicitChoice() = onMain {
        val broker = BraveWebsiteBroker(app, ghost = false) { true }
        val history = listOf(BraveVisibleMessage("user", "Earlier synthetic question", true),
            BraveVisibleMessage("assistant", "Earlier synthetic answer"))
        val result = request(broker, history = history)
        try {
            val pending = pending(broker)
            assertNull(pending.prompt); assertNull(pending.sessionId); assertFalse(result.isCompleted)
            val latest = broker.preview(pending, false)
            assertFalse(latest.contains("Earlier synthetic question"))
            val shared = broker.preview(pending, true)
            assertTrue(shared.contains("Earlier synthetic question")); assertTrue(shared.contains("Earlier synthetic answer"))
            assertTrue(shared.contains("original contents have NOT been sent"))
            broker.accept(pending, reply("An unapproved result"))
            assertFalse(result.isCompleted); assertNull(broker.toolProposal)
            broker.approve(pending, false)
            assertEquals(latest, pending.prompt)
            assertTrue(BrowserPrivacy.isGhostSession(pending.sessionId))
            broker.accept(pending, reply())
            assertEquals("Synthetic answer", result.await().getOrThrow().text)
            assertFalse(BrowserPrivacy.isSessionActive(pending.sessionId)); assertNull(broker.pending)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun answerStyleIsReviewVisibleAndExcludedFromNonAnswerPurposes() = onMain {
        val style = FunModePrompt.finalAnswerStyle(FunMode.JOHN_JOHN)
        for (purpose in listOf(BraveWebsitePurpose.ANSWER, BraveWebsitePurpose.RESEARCH, BraveWebsitePurpose.TRANSLATION)) {
            val broker = BraveWebsiteBroker(app, ghost = false) { true }
            val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
                withContext(broker.requests + WebsiteFinalAnswerStyle(style)) {
                    BraveWebsiteRequests.request("Visible synthetic request", emptyList(), purpose)
                }
            } }
            try {
                val current = pending(broker)
                if (purpose == BraveWebsitePurpose.ANSWER) {
                    assertEquals("Visible synthetic request\n\n$style", current.query)
                    assertTrue(broker.preview(current, false).contains("pigeon analogy"))
                } else {
                    assertEquals("Visible synthetic request", current.query)
                    assertFalse(broker.preview(current, false).contains("pigeon analogy"))
                }
                broker.cancel(current)
                assertTrue(result.await().isFailure)
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
    }

    @Test fun eachCompletedTurnUsesFreshProfileAndRequiresNewApproval() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val first = request(broker)
        val old = pending(broker)
        broker.approve(old, false); val token = requireNotNull(old.sessionId)
        broker.accept(old, reply()); first.await().getOrThrow()
        val second = request(broker, "A follow-up question")
        try {
            val current = pending(broker)
            assertNull(current.prompt); assertNull(current.sessionId)
            broker.accept(old, reply("Stale reply")); broker.cancel(old)
            assertFalse(second.isCompleted); assertSame(current, broker.pending)
            broker.approve(current, false)
            assertNotEquals(token, current.sessionId); assertFalse(BrowserPrivacy.isSessionActive(token))
            broker.accept(current, reply("Current reply"))
            assertEquals("Current reply", second.await().getOrThrow().text)
        } finally { broker.clearTransient(); second.cancelAndJoin() }
    }

    @Test fun cancellationRetiresOnlyItsOwnedRequestAndRejectsLateResult() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = request(broker)
        val pending = pending(broker)
        broker.approve(pending, false)
        broker.cancel(pending)
        assertTrue(result.await().exceptionOrNull() is CancellationException)
        assertNull(broker.pending); assertNull(broker.toolProposal)
        assertFalse(BrowserPrivacy.isSessionActive(pending.sessionId))
        broker.accept(pending, reply("Late private result"))
        assertNull(broker.toolProposal)
    }

    @Test fun ownerAndPolicyRevocationAreRecheckedAtApprovalIntakeAndCompletion() = onMain {
        var active = true; var allowed = true
        val broker = BraveWebsiteBroker(app, false) { active }
        val result = request(broker, recheck = { if (!allowed) throw IOException("Synthetic permission revoked") })
        try {
            val pending = pending(broker)
            allowed = false; broker.approve(pending, false)
            assertNull(pending.prompt); assertNotNull(pending.error)
            allowed = true; broker.approve(pending, false)
            allowed = false; broker.accept(pending, reply("Rejected by permission"))
            assertFalse(result.isCompleted)
            allowed = true; active = false; broker.accept(pending, reply("Rejected by retired owner"))
            assertFalse(result.isCompleted)
            broker.cancel(pending)
            assertTrue(result.await().isFailure); assertNull(broker.toolProposal)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun manuallyOpenedWebsiteCannotDeliverUntilExplicitReturn() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = request(broker)
        try {
            val pending = pending(broker)
            broker.approve(pending, false); broker.openWebsite(pending)
            assertTrue(pending.manual)
            broker.accept(pending, reply("Manual page result")); assertFalse(result.isCompleted)
            broker.returnToChat(pending); assertFalse(pending.manual)
            broker.accept(pending, reply()); assertTrue(result.await().isSuccess)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun ghostCannotApprovePriorHistoryButCanApproveExactLatestQuestion() = onMain {
        val broker = BraveWebsiteBroker(app, true) { true }
        val result = request(broker, history = listOf(BraveVisibleMessage("user", "Earlier Ghost message")))
        try {
            val pending = pending(broker)
            broker.approve(pending, true)
            assertNull(pending.prompt); assertNull(pending.sessionId); assertNotNull(pending.error)
            broker.approve(pending, false)
            assertFalse(requireNotNull(pending.prompt).contains("Earlier Ghost message"))
            broker.cancel(pending); assertTrue(result.await().isFailure)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun concurrentRequestIsRejectedWithoutDisplacingExistingApproval() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val first = request(broker)
        try {
            val pending = pending(broker)
            broker.approve(pending, false)
            val second = request(broker, "Another concurrent question")
            assertTrue(second.await().exceptionOrNull() is IOException)
            assertSame(pending, broker.pending); assertTrue(broker.current(pending))
            broker.cancel(); assertTrue(first.await().isFailure)
        } finally { broker.clearTransient(); first.cancelAndJoin() }
    }

    @Test fun researchReplyIsNotPromotedToAnExecutableToolProposal() = onMain {
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = request(broker, purpose = BraveWebsitePurpose.RESEARCH)
        try {
            val pending = pending(broker)
            assertTrue(pending.tools.isEmpty())
            broker.approve(pending, false)
            val text = """{"ripple_tool":{"name":"pdf","arguments":{"request":"merge PDFs"}}}"""
            broker.accept(pending, reply(text)); assertEquals(text, result.await().getOrThrow().text)
            assertNull(broker.toolProposal)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    /** A visible text send; [request] above is the headless helper form without this capability. */
    private fun CoroutineScope.textRequest(broker: BraveWebsiteBroker,
        history: List<BraveVisibleMessage> = emptyList(), query: String = "Current synthetic text",
        purpose: BraveWebsitePurpose = BraveWebsitePurpose.ANSWER): Deferred<Result<BraveWebsiteReply>> = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { withContext(broker.requests) { BraveWebsiteTextSend.run {
            BraveWebsiteRequests.request(query, history, purpose)
        } } }
    }
    private suspend fun approved(request: BraveWebsiteBroker.Request): String {
        withTimeout(5_000) { while (request.prompt == null) delay(1) }
        return requireNotNull(request.prompt)
    }
    private fun imageUpload(): Pair<DirectImageUpload, File> {
        val file = File.createTempFile("brave-private-test-", ".jpg", app.cacheDir).apply { writeBytes(byteArrayOf(1,2,3)) }
        val uri = Uri.parse("content://${app.packageName}.fileprovider/search_upload/${file.name}")
        return DirectImageUpload("Brave AI", 0, uri, file, SystemClock.elapsedRealtime(), "synthetic") to file
    }
    private fun CoroutineScope.imageRequest(broker: BraveWebsiteBroker, image: DirectImageUpload) = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { withContext(broker.imageRequests) { BraveWebsiteImageRequests.request("Explain this synthetic crop", image) {} } }
    }

    @Test fun explicitChatSendsDoNotRepeatApprovalOrGrantHistoryAndHelperConsent() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, true)
        val broker = BraveWebsiteBroker(app, false) { true }
        var previousSession: String? = null
        repeat(2) { index ->
            val result = textRequest(broker, listOf(BraveVisibleMessage("user", "PRIOR_PRIVATE_CONTEXT")), "Visible send $index")
            try {
                val current = pending(broker)
                val prompt = approved(current)
                assertTrue(current.directTextSend)
                assertFalse(current.automaticHistory)
                assertFalse(prompt.contains("PRIOR_PRIVATE_CONTEXT"))
                assertTrue(prompt.contains("Visible send $index"))
                assertTrue("Explicit chat Send does not disable general online-help consent", AssistantHelpSettings.askBeforeOnline(app))
                assertNotEquals(previousSession, current.sessionId)
                previousSession = current.sessionId
                broker.accept(current, reply())
                result.await().getOrThrow()
                assertFalse(BrowserPrivacy.isSessionActive(previousSession))
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
        broker.reviewNextSend()
        val review = textRequest(broker)
        try {
            val current = pending(broker)
            assertNull(current.prompt); assertFalse(current.directTextSend)
            broker.cancel(current); assertTrue(review.await().isFailure)
        } finally { broker.clearTransient(); review.cancelAndJoin() }
    }

    @Test fun directChatApprovalCannotAuthorizeOtherVisiblePurposes() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, true)
        for (purpose in listOf(BraveWebsitePurpose.RESEARCH, BraveWebsitePurpose.TASKING, BraveWebsitePurpose.TRANSLATION)) {
            val broker = BraveWebsiteBroker(app, false) { true }
            val result = textRequest(broker, purpose = purpose)
            try {
                val current = pending(broker)
                assertNull(purpose.name, current.prompt)
                assertFalse(current.directTextSend); assertFalse(current.automaticHistory)
                broker.cancel(current); assertTrue(result.await().isFailure)
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
    }

    @Test fun explicitNoAskTextChoiceCarriesActiveChatHistoryAndRetiresItsFreshProfile() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = textRequest(broker, listOf(BraveVisibleMessage("user", "PRIOR_VISIBLE_CONTEXT")))
        try {
            val current = pending(broker)
            val prompt = approved(current)
            assertNotNull(current.automaticConsentRevision); assertTrue(current.automaticHistory)
            assertTrue(prompt.contains("PRIOR_VISIBLE_CONTEXT"))
            assertTrue(prompt.indexOf("PRIOR_VISIBLE_CONTEXT") < prompt.indexOf("Current user request:"))
            assertTrue(prompt.contains("Current synthetic text"))
            assertTrue(BrowserPrivacy.isGhostSession(current.sessionId))
            broker.accept(current, reply())
            assertTrue(result.await().isSuccess); assertNull(broker.pending)
            assertFalse(BrowserPrivacy.isSessionActive(current.sessionId))
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun noAskDoesNotReplaceFreshGhostConsentOrPermitItsPriorHistory() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, true) { true }
        val result = textRequest(broker, listOf(BraveVisibleMessage("user", "PRIOR_GHOST_SECRET")))
        try {
            val current = pending(broker)
            assertNull(current.prompt); assertNull(current.automaticConsentRevision)
            broker.approve(current, true); assertNull(current.prompt)
            broker.approve(current, false)
            assertFalse(requireNotNull(current.prompt).contains("PRIOR_GHOST_SECRET"))
            broker.accept(current, reply()); assertTrue(result.await().isSuccess)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun reviewNextSendIsOneShotAndCanSeparatelyAuthorizeVisibleHistory() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        broker.reviewNextSend()
        val first = textRequest(broker, listOf(BraveVisibleMessage("user", "Visible earlier question")))
        try {
            val current = pending(broker)
            assertNull(current.prompt); assertNull(current.automaticConsentRevision)
            broker.approve(current, true)
            assertTrue(requireNotNull(current.prompt).contains("Visible earlier question"))
            broker.accept(current, reply()); first.await().getOrThrow()
        } finally { broker.clearTransient(); first.cancelAndJoin() }
        val second = textRequest(broker)
        try {
            val current = pending(broker)
            withTimeout(5_000) { while (current.prompt == null) delay(1) }
            assertNotNull(current.automaticConsentRevision)
            broker.accept(current, reply()); second.await().getOrThrow()
        } finally { broker.clearTransient(); second.cancelAndJoin() }
    }

    @Test fun tightenedConsentThenNoAskAgainCannotReviveAnOldAutomaticGrant() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = textRequest(broker)
        try {
            val current = pending(broker)
            withTimeout(5_000) { while (current.prompt == null) delay(1) }
            AssistantHelpSettings.setAskBeforeOnline(app, true)
            AssistantHelpSettings.setAskBeforeOnline(app, false)
            assertFalse(broker.current(current))
            broker.accept(current, reply("Late unapproved answer")); assertFalse(result.isCompleted)
            broker.cancel(current); assertTrue(result.await().isFailure)
            assertFalse(BrowserPrivacy.isSessionActive(current.sessionId))
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun noAskSettingAloneCannotAuthorizeAResearchOrHeadlessCaller() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = request(broker, purpose = BraveWebsitePurpose.RESEARCH)
        try {
            val current = pending(broker)
            assertNull(current.prompt); assertNull(current.sessionId)
            broker.accept(current, reply()); assertFalse(result.isCompleted)
            broker.approve(current, false); broker.accept(current, reply()); result.await().getOrThrow()
        } finally { broker.clearTransient(); result.cancelAndJoin() }
        assertTrue(runCatching { BraveWebsiteRequests.request("Synthetic query", emptyList(), BraveWebsitePurpose.RESEARCH) }.isFailure)
    }

    @Test fun imageUploadAlwaysNeedsSeparateApprovalAndSubmittedWitnessBeforePublishing() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val (image, file) = imageUpload()
        val result = imageRequest(broker, image)
        try {
            val current = pending(broker)
            assertEquals(BraveWebsitePurpose.CAPTURE_IMAGE, current.purpose)
            assertNull(current.prompt); assertNull(current.automaticConsentRevision); assertTrue(current.history.isEmpty())
            broker.approve(current, true); assertNull(current.prompt)
            broker.approve(current, false); assertNotNull(current.prompt)
            broker.accept(current, reply("Unsubmitted page")); assertFalse(result.isCompleted)
            broker.imageSubmitted(current); broker.accept(current, reply("Crop answer"))
            assertEquals("Crop answer", result.await().getOrThrow().text)
            assertFalse(file.exists()); assertFalse(BrowserPrivacy.isSessionActive(current.sessionId))
        } finally { broker.clearTransient(); result.cancelAndJoin(); image.close() }
    }

    @Test fun ghostImageRejectionAndCancelledImageBothRetireOwnedFilesAndIgnoreLateIntake() = onMain {
        val ghost = BraveWebsiteBroker(app, true) { true }
        val (forbidden, forbiddenFile) = imageUpload()
        assertTrue(imageRequest(ghost, forbidden).await().exceptionOrNull() is IOException)
        assertNull(ghost.pending); assertFalse(forbiddenFile.exists())
        val broker = BraveWebsiteBroker(app, false) { true }
        val (image, file) = imageUpload()
        val result = imageRequest(broker, image)
        try {
            val current = pending(broker); broker.approve(current, false)
            broker.cancel(current); assertTrue(result.await().isFailure)
            assertFalse(file.exists()); assertFalse(BrowserPrivacy.isSessionActive(current.sessionId))
            broker.imageSubmitted(current); broker.accept(current, reply("Late crop answer"))
            assertNull(broker.pending); assertNull(broker.toolProposal)
        } finally { broker.clearTransient(); result.cancelAndJoin(); image.close() }
    }

    @Test fun brokerStatusTracksExplicitReviewAndOnlyHistoryConsentCarriesPriorText() = onMain {
        for (ask in listOf(true, false)) {
            AssistantHelpSettings.setAskBeforeOnline(app, ask)
            val broker = BraveWebsiteBroker(app, false) { true }
            if (ask) broker.reviewNextSend()
            val phases = mutableListOf<BraveWebsiteProgressPhase>()
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { withContext(broker.requests + BraveWebsiteProgress { phases += it }) {
                    BraveWebsiteTextSend.run { BraveWebsiteRequests.request("Current synthetic question",
                        listOf(BraveVisibleMessage("user", "Earlier private text")), BraveWebsitePurpose.ANSWER) }
                } }
            }
            try {
                val owned = pending(broker)
                if (ask) {
                    assertNull(owned.prompt)
                    assertEquals(listOf(BraveWebsiteProgressPhase.REVIEW), phases)
                    broker.approve(owned, false)
                    assertEquals(listOf(BraveWebsiteProgressPhase.REVIEW, BraveWebsiteProgressPhase.READING), phases)
                } else assertEquals(listOf(BraveWebsiteProgressPhase.READING), phases)
                // Manual review stays explicit; the no-ask visible send continues the active chat.
                assertEquals(!ask, requireNotNull(owned.prompt).contains("Earlier private text"))
                broker.cancel(owned); assertTrue(result.await().isFailure)
                val afterCancel = phases.toList()
                broker.approve(owned, false)
                assertEquals(afterCancel, phases)
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
    }

    @Test fun ghostStillReportsReviewWithNoAskSetAndDoesNotAutoApprove() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, true) { true }
        val phases = mutableListOf<BraveWebsiteProgressPhase>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { withContext(broker.requests + BraveWebsiteProgress { phases += it }) {
                BraveWebsiteTextSend.run { BraveWebsiteRequests.request("Current Ghost question", emptyList(), BraveWebsitePurpose.ANSWER) }
            } }
        }
        try {
            val owned = pending(broker)
            assertNull(owned.prompt); assertNull(owned.sessionId)
            assertEquals(listOf(BraveWebsiteProgressPhase.REVIEW), phases)
            broker.cancel(owned); assertTrue(result.await().isFailure)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun noAskVisibleSendKeepsShortActiveChatKeyFactsInOrder() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val history = listOf(
            BraveVisibleMessage("user", "For this chat, my project is Cedar and my meeting is Tuesday at 3 PM."),
            BraveVisibleMessage("assistant", "Synthetic reply one."),
            BraveVisibleMessage("user", "The project color is teal. Keep the earlier details for this conversation."),
            BraveVisibleMessage("assistant", "Synthetic reply two."))
        val result = textRequest(broker, history, "What is the project name, color, and meeting time?")
        try {
            val current = pending(broker)
            assertEquals(history, current.history)
            val prompt = approved(current)
            val positions = history.map { prompt.indexOf(org.json.JSONObject().put("role", it.role).put("text", it.text).toString()) }
            assertTrue(positions.all { it >= 0 }); assertEquals(positions.sorted(), positions)
            assertTrue(positions.last() < prompt.indexOf("Current user request:"))
            listOf("Cedar", "Tuesday at 3 PM", "teal").forEach { assertTrue(it, prompt.contains(it)) }
            broker.accept(current, reply()); assertTrue(result.await().isSuccess)
            assertFalse(BrowserPrivacy.isSessionActive(current.sessionId))
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun noAskLongHistoryIsBoundedToFirstAndNewestWholeMessagesAndStillDelivers() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val history = List(40) { i ->
            BraveVisibleMessage(if (i % 2 == 0) "user" else "assistant", "MSG_%02d ".format(i) + "x".repeat(890))
        }
        val result = textRequest(broker, history)
        try {
            val current = pending(broker)
            val prompt = approved(current)
            assertNull(current.error)
            assertTrue(prompt.length <= BraveWebsiteContract.MAX_PROMPT)
            assertTrue(current.history.size <= 20)
            assertTrue(current.history.sumOf { it.text.length } <= BraveWebsiteContract.MAX_HISTORY)
            assertTrue(current.history.all { it in history })
            assertEquals(history.first(), current.history.first()); assertEquals(history.last(), current.history.last())
            assertTrue(prompt.contains("MSG_00 ")); assertTrue(prompt.contains("MSG_39 ")); assertFalse(prompt.contains("MSG_05 "))
            broker.accept(current, reply()); assertTrue(result.await().isSuccess)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

    @Test fun noAskInvalidBaseQueryFailsClearlyWithoutStrandingARequest() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val failure = textRequest(broker, listOf(BraveVisibleMessage("user", "Earlier text")), "a".repeat(BraveWebsiteContract.MAX_QUERY + 1))
            .await().exceptionOrNull()
        assertTrue(failure is IOException); assertTrue(failure!!.message!!.contains("4,000"))
        assertNull(broker.pending)
    }

    @Test fun headlessHelperAndNonAnswerVisibleSendsGainNoAutomaticHistory() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val secret = listOf(BraveVisibleMessage("user", "PRIOR_ACTIVE_CHAT_TEXT"))
        // A headless caller without the visible text-send capability is never automatic.
        val headless = BraveWebsiteBroker(app, false) { true }
        val helper = request(headless, history = secret)
        try {
            val current = pending(headless)
            assertNull(current.prompt); assertNull(current.automaticConsentRevision); assertFalse(current.automaticHistory)
            headless.approve(current, false)
            assertFalse(requireNotNull(current.prompt).contains("PRIOR_ACTIVE_CHAT_TEXT"))
            headless.cancel(current); assertTrue(helper.await().isFailure)
        } finally { headless.clearTransient(); helper.cancelAndJoin() }
        // Visible sends for other purposes are automatic but carry the current text only.
        for (purpose in listOf(BraveWebsitePurpose.TRANSLATION, BraveWebsitePurpose.SCREEN_TEXT, BraveWebsitePurpose.RESEARCH, BraveWebsitePurpose.TASKING)) {
            val broker = BraveWebsiteBroker(app, false) { true }
            val result = textRequest(broker, secret, purpose = purpose)
            try {
                val current = pending(broker)
                val prompt = approved(current)
                assertFalse(purpose.name, current.automaticHistory)
                assertFalse(purpose.name, prompt.contains("PRIOR_ACTIVE_CHAT_TEXT"))
                broker.cancel(current); assertTrue(result.await().isFailure)
            } finally { broker.clearTransient(); result.cancelAndJoin() }
        }
    }

    @Test fun revokedNoAskConsentInvalidatesAnAutomaticHistoryDelivery() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val result = textRequest(broker, listOf(BraveVisibleMessage("user", "PRIOR_VISIBLE_CONTEXT")))
        try {
            val current = pending(broker)
            assertTrue(approved(current).contains("PRIOR_VISIBLE_CONTEXT"))
            AssistantHelpSettings.setAskBeforeOnline(app, true)
            assertFalse(broker.current(current))
            broker.accept(current, reply("Answer after revocation")); assertFalse(result.isCompleted)
            broker.cancel(current); assertTrue(result.await().isFailure)
            assertFalse(BrowserPrivacy.isSessionActive(current.sessionId)); assertNull(broker.pending)
        } finally { broker.clearTransient(); result.cancelAndJoin() }
    }

}
