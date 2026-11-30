package com.plasticbuild.ripple

import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.time.Duration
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

/** Real note store, broker preview, policy watchers and workspace namespace.
 * All facts/files are synthetic. No WebView, network, model or JSON reply stub. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class Build60BraveMemorySharingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val note = "SYNTHETIC_SHARED_NOTE: the workshop project is Cobalt Kite with 4 shelves and 6 hooks per shelf."
    private val question = "What is my workshop project called?"
    private val history = listOf(BraveVisibleMessage("user", "Synthetic earlier question"),
        BraveVisibleMessage("assistant", "Synthetic earlier answer"))

    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        WorkspaceStore.commitSelection(app, WorkspaceSelection(false)); WorkspaceStore.refresh(app)
        UserMemoryStore.save(app, note)
    }

    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val parent = SupervisorJob()
        val work = CoroutineScope(parent + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(15_000) {
            while (!work.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            work.await()
        } } finally { parent.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun CoroutineScope.start(broker: BraveWebsiteBroker, purpose: BraveWebsitePurpose = BraveWebsitePurpose.ANSWER,
        visible: Boolean = true): Deferred<Result<BraveWebsiteReply>> = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
        withContext(broker.requests) {
            suspend fun send() = BraveWebsiteRequests.request(question, history, purpose) { }
            if (visible) BraveWebsiteTextSend.run { send() } else send()
        }
    } }
    private suspend fun pending(broker: BraveWebsiteBroker, work: Deferred<*>): BraveWebsiteBroker.Request {
        withTimeout(5_000) { while (broker.pending == null && !work.isCompleted) delay(1) }
        return requireNotNull(broker.pending)
    }
    private suspend fun finish(broker: BraveWebsiteBroker, work: Deferred<*>) {
        broker.clearTransient(); work.cancelAndJoin()
    }

    @Test fun braveSharingStartsOnByDefaultAndDoesNotAlterSameChatHistory() = onMain {
        assertTrue(UserMemoryStore.sharesWith(app, ChatProvider.BRAVE))
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val work = start(broker)
        try {
            val request = pending(broker, work)
            assertNotNull(request.savedMemory)
            assertTrue(requireNotNull(request.prompt).contains("SYNTHETIC_SHARED_NOTE"))
            assertEquals(history, request.history)
            assertEquals(question, request.query)
        } finally { finish(broker, work) }
    }

    @Test fun savedBraveSharingOptOutStillKeepsNotesOutOfTheSameChatRequest() = onMain {
        UserMemoryStore.setSharing(app, ChatProvider.BRAVE, false)
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val work = start(broker)
        try {
            val request = pending(broker, work)
            assertNull(request.savedMemory)
            assertFalse(requireNotNull(request.prompt).contains("SYNTHETIC_SHARED_NOTE"))
            assertEquals(history, request.history)
            assertEquals(question, request.query)
        } finally { finish(broker, work) }
    }

    @Test fun optedInNoAskSendIncludesRelevantNotesWithoutAddingAReviewOrChangingHistory() = onMain {
        UserMemoryStore.setSharing(app, ChatProvider.BRAVE, true)
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val work = start(broker)
        try {
            val request = pending(broker, work)
            val prompt = requireNotNull(request.prompt)
            assertNotNull(request.savedMemory); assertNotNull(request.automaticConsentRevision)
            assertTrue(prompt.contains("Saved memory shared with Brave AI")); assertTrue(prompt.contains(note))
            assertEquals(prompt, broker.preview(request, true)); assertEquals(history, request.history)
            assertEquals(question, request.query); assertNull(request.error)
            assertTrue(broker.current(request)); assertFalse(AssistantHelpSettings.askBeforeOnline(app))
        } finally { finish(broker, work) }
    }

    @Test fun normalWebsiteReviewShowsTheExactCapturedNotesEvenWhenPriorMessagesAreNotShared() = onMain {
        UserMemoryStore.setSharing(app, ChatProvider.BRAVE, true)
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))
        val broker = BraveWebsiteBroker(app, false) { true }
        broker.reviewNextSend()
        val work = start(broker)
        try {
            val request = pending(broker, work)
            assertNull(request.prompt); assertNull(request.sessionId)
            val preview = broker.preview(request, false)
            assertTrue(preview.contains(note)); assertFalse(preview.contains("Synthetic earlier question"))
            broker.approve(request, false)
            assertEquals(preview, request.prompt); assertTrue(broker.current(request))
        } finally { finish(broker, work) }
    }

    @Test fun masterMemoryOffAndGhostOrNonUserHelperPurposesNeverCarrySavedNotes() = onMain {
        UserMemoryStore.setSharing(app, ChatProvider.BRAVE, true)
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        for ((ghost, purpose, visible) in listOf(
            Triple(true, BraveWebsitePurpose.ANSWER, true),
            Triple(false, BraveWebsitePurpose.RESEARCH, true),
            Triple(false, BraveWebsitePurpose.TRANSLATION, true),
            Triple(false, BraveWebsitePurpose.TASKING, true),
            Triple(false, BraveWebsitePurpose.SCREEN_TEXT, true),
            Triple(false, BraveWebsitePurpose.ANSWER, false)
        )) {
            val broker = BraveWebsiteBroker(app, ghost) { true }
            val work = start(broker, purpose, visible)
            try {
                val request = pending(broker, work)
                assertNull(request.savedMemory)
                assertFalse(broker.preview(request, false).contains("SYNTHETIC_SHARED_NOTE"))
            } finally { finish(broker, work) }
        }
        UserMemoryStore.setEnabled(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val work = start(broker)
        try { assertNull(pending(broker, work).savedMemory) } finally { finish(broker, work) }
    }

    @Test fun pendingSharingIsRevokedByOffThenOnBeforeApprovalAndCannotPublishALateAnswer() = onMain {
        for (automatic in listOf(false, true)) for (master in listOf(false, true)) {
            val mode = "automatic=$automatic, master=$master"
            UserMemoryStore.setEnabled(app, true); UserMemoryStore.setSharing(app, ChatProvider.BRAVE, true)
            AssistantHelpSettings.setAskBeforeOnline(app, !automatic)
            val broker = BraveWebsiteBroker(app, false) { true }
            if (!automatic) broker.reviewNextSend()
            val work = start(broker)
            try {
                val request = pending(broker, work)
                assertNotNull("$mode must capture the opted-in notes", request.savedMemory)
                assertEquals("$mode initial approval state", automatic, request.prompt != null)
                val allocatedSession = request.sessionId
                if (automatic) assertNotNull("$mode must allocate its approved private session", allocatedSession)
                else assertNull("$mode must not allocate a session before approval", allocatedSession)
                if (master) { UserMemoryStore.setEnabled(app, false); UserMemoryStore.setEnabled(app, true) }
                else { UserMemoryStore.setSharing(app, ChatProvider.BRAVE, false); UserMemoryStore.setSharing(app, ChatProvider.BRAVE, true) }
                shadowOf(Looper.getMainLooper()).idle()
                broker.approve(request, false)
                assertFalse("$mode must revoke the captured grant even after re-enabling", broker.current(request))
                if (!automatic) assertNull("$mode must not approve the stale request", request.prompt)
                broker.accept(request, BraveWebsiteReply("SYNTHETIC_LATE_REPLY", emptyList()))
                assertTrue("$mode must cancel instead of returning a late answer",
                    runCatching { work.await().getOrThrow() }.exceptionOrNull() is CancellationException)
                assertNull("$mode must retire the pending request", broker.pending)
                if (automatic) {
                    assertEquals("$mode must retire the original session", allocatedSession, request.sessionId)
                    assertFalse("$mode allocated session must be closed",
                        BrowserPrivacy.isSessionActive(requireNotNull(allocatedSession)))
                } else {
                    // BrowserPrivacy's null sentinel represents unscoped ordinary
                    // browsing, not an allocated Brave session that can be closed.
                    assertNull("$mode must still have no browser session", request.sessionId)
                }
            } finally { finish(broker, work) }
        }
    }

    @Test fun committedNoteEditsInvalidateTheSnapshotButChangingLearningAloneDoesNot() = onMain {
        UserMemoryStore.setSharing(app, ChatProvider.BRAVE, true)
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val broker = BraveWebsiteBroker(app, false) { true }
        val work = start(broker)
        try {
            val request = pending(broker, work)
            UserMemoryStore.setLearning(app, ChatProvider.BRAVE, true)
            UserMemoryStore.setLearning(app, ChatProvider.BRAVE, false)
            assertTrue(broker.current(request))
            UserMemoryStore.save(app, "SYNTHETIC_REPLACEMENT_NOTE: my workshop project is Copper Finch.")
            assertFalse(broker.current(request))
            assertThrows(CancellationException::class.java) { broker.preview(request, true) }
            assertTrue(requireNotNull(request.prompt).contains(note))
            assertFalse(requireNotNull(request.prompt).contains("SYNTHETIC_REPLACEMENT_NOTE"))
        } finally { finish(broker, work) }
    }

    @Test fun capturedWorkspaceNeverReadsAnotherNamespaceAndSwitchingRetiresThePendingGrant() = onMain {
        UserMemoryStore.setSharing(app, ChatProvider.BRAVE, true)
        val other = WorkspaceStore.create(app, "Synthetic memory isolation")
        val otherContext = WorkspaceStore.bound(app, other)
        UserMemoryStore.save(otherContext, "SYNTHETIC_OTHER_WORKSPACE: private project Indigo Otter.")
        UserMemoryStore.setSharing(otherContext, ChatProvider.BRAVE, true)
        val broker = BraveWebsiteBroker(app, false) { true }
        val work = start(broker)
        try {
            val request = pending(broker, work)
            val preview = broker.preview(request, false)
            assertTrue(preview.contains(note)); assertFalse(preview.contains("SYNTHETIC_OTHER_WORKSPACE"))
            WorkspaceStore.commitSelection(app, WorkspaceSelection(true, other)); WorkspaceStore.refresh(app)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(broker.current(request))
            assertTrue(runCatching { work.await().getOrThrow() }.exceptionOrNull() is CancellationException)
        } finally {
            finish(broker, work)
            WorkspaceStore.commitSelection(app, WorkspaceSelection(false)); WorkspaceStore.refresh(app)
        }
    }

    @Test fun ordinaryChatPhotoMayShareOptedInNotesButCtsImageSearchNeverDoes() = onMain {
        UserMemoryStore.setSharing(app, ChatProvider.BRAVE, true)
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA)
        for (capture in listOf(false, true)) {
            val file = File.createTempFile("brave-memory-synthetic-", ".jpg", app.cacheDir).apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val image = DirectImageUpload(AskBraveBrowser.NAME, 0,
                Uri.parse("content://${app.packageName}.fileprovider/search_upload/${file.name}"),
                file, SystemClock.elapsedRealtime(), "synthetic")
            val broker = BraveWebsiteBroker(app, false) { true }
            val work = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
                withContext(if (capture) broker.imageRequests else broker.photoRequests) {
                    BraveWebsiteCaptureConsent.afterResolved(app, image, OnlineMediaMode.ERASE_METADATA) {
                        if (capture) BraveWebsiteImageRequests.request(question, image) { }
                        else BraveWebsitePhotoRequests.request(question, history, image) { }
                    }
                }
            } }
            try {
                val request = pending(broker, work)
                assertEquals(if (capture) BraveWebsitePurpose.CAPTURE_IMAGE else BraveWebsitePurpose.CHAT_PHOTO, request.purpose)
                assertEquals(!capture, request.savedMemory != null)
                assertEquals(!capture, requireNotNull(request.prompt).contains("SYNTHETIC_SHARED_NOTE"))
            } finally { finish(broker, work); image.close() }
        }
    }
}
