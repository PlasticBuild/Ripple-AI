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
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ChatPrivacyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10)
            }
            operation.await()
        } } finally { owner.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private suspend fun awaitHome() = withTimeout(10_000) { while (LumoSupport.homeLoading) delay(10) }
    private fun chat(text: String, created: Long = System.currentTimeMillis()) = StoredLumoChat(
        UUID.randomUUID().toString(), text, created, created, listOf(LumoMessage("user", text)), provider = "local")

    @Before fun reset(): Unit = onMain {
        LumoSupport.clearHome(); LumoSupport.endSession()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        WorkspaceStore.refresh(app)
        ChatHistoryStore.deleteAll(app)
        File(app.noBackupFilesDir, "user-memory.json").delete()
        UserMemoryStore.setEnabled(app, true); UserMemoryStore.setAutoLearn(app, true)
        UserMemoryStore.refresh(app)
        LocalAiPreferences.setSelectedProvider(app, "local")
        LumoSupport.resetHome(app)
    }
    @After fun cleanup(): Unit = onMain {
        LumoSupport.clearHome(); ChatHistoryStore.deleteAll(app)
    }

    @Test fun ghostTransitionArchivesOrdinaryChatButNeverPersistsGhostIdentityOrContent(): Unit = onMain {
        val ordinaryId = LumoSupport.currentHomeId()!!
        LumoSupport.conversation(LumoSupport.homeUrl(app))!!.messages += LumoMessage("user", "Keep this ordinary chat")
        LumoSupport.setGhostHome(app, true); awaitHome()
        val ghostId = LumoSupport.currentHomeId()!!
        val ghost = LumoSupport.conversation(LumoSupport.homeUrl(app))!!
        assertTrue(ghost.ghost); assertTrue(ghost.noLearning); assertNotEquals(ordinaryId, ghostId)
        assertNotNull(ChatHistoryStore.loadForMaintenance(app, ordinaryId))
        ghost.messages += LumoMessage("user", "A private message", listOf(LumoAttachment("Private document", text = "Secret contents")))
        ghost.draft = "Private draft"
        LumoSupport.prepareHomeAttachment(app, LumoSupport.homeUrl(app))
        LumoSupport.flushHome(app); LumoSupport.refreshHistory(app)
        assertEquals(ordinaryId, WorkspaceStore.preferences(app).getString("main_chat_id", null))
        assertNull(WorkspaceStore.preferences(app).getString("home_attachment_id", null))
        assertFalse(File(WorkspaceStore.chatRoot(app), ghostId).exists())
        LumoSupport.setGhostHome(app, false); awaitHome()
        assertFalse(LumoSupport.conversation(LumoSupport.homeUrl(app))!!.ghost)
        assertTrue(ghost.messages.isEmpty()); assertFalse(ghost.send("Cannot reopen"))
        assertNotNull(ChatHistoryStore.loadForMaintenance(app, ordinaryId))
        assertNull(ChatHistoryStore.loadForMaintenance(app, ghostId))
    }

    @Test fun providerTransferKeepsGhostButNewChatReturnsToOrdinaryByDefault(): Unit = onMain {
        LumoSupport.setGhostHome(app, true); awaitHome()
        LumoSupport.conversation(LumoSupport.homeUrl(app))!!.messages += LumoMessage("user", "Private context")
        LumoSupport.transferHome(app, ChatProvider.LUMO); awaitHome()
        val moved = LumoSupport.conversation(LumoSupport.homeUrl(app))!!
        assertTrue(moved.ghost); assertEquals("Private context", moved.messages.single().text)
        assertEquals(ChatProvider.LUMO, moved.provider)
        LumoSupport.resetHome(app); awaitHome()
        assertFalse(LumoSupport.conversation(LumoSupport.homeUrl(app))!!.ghost)
        assertTrue(moved.ghost); assertTrue(moved.noLearning); assertTrue(moved.messages.isEmpty())
        assertFalse(moved.send("Cannot revive the discarded private chat"))
        LumoSupport.refreshHistory(app)
        assertTrue(ChatHistoryStore.chats.value.isEmpty())
    }

    @Test fun ghostRecordsCannotReachHistorySummaryOrLearning(): Unit = onMain {
        val ghost = chat("I prefer quiet places.").copy(ghost = true)
        ChatHistoryStore.save(app, ghost)
        assertFalse(ChatContextSummary.prepare(app, ghost) { _, _ -> error("Ghost summary model must not run") })
        assertEquals(0, UserMemoryStore.learn(app, ghost) { _, _ -> error("Ghost learner must not run") })
        assertFalse(File(WorkspaceStore.chatRoot(app), ghost.id).exists())
        assertEquals("", UserMemoryStore.document.value)
    }

    @Test fun abandonedGhostCameraAndDecodeTempsAreRemovedWithoutRemovingOrdinaryCaptures() {
        val directory = File(app.cacheDir, "assistant-camera").apply { mkdirs() }
        val abandoned = File(directory, "ghost-${UUID.randomUUID()}-${UUID.randomUUID()}.jpg").apply { writeText("private pixels") }
        val ordinary = File(directory, "capture-${UUID.randomUUID()}.jpg").apply { writeText("ordinary pending capture") }
        val document = File(app.cacheDir, "lumo-attachment-${UUID.randomUUID()}-old.pdf").apply { writeText("private document") }
        val unrelated = File(app.cacheDir, "unrelated.pdf").apply { writeText("keep") }
        try {
            AssistantCamera.cleanupTransient(app); LumoAttachments.cleanupStale(app)
            assertFalse(abandoned.exists()); assertFalse(document.exists())
            assertTrue(ordinary.exists()); assertTrue(unrelated.exists())
        } finally { ordinary.delete(); unrelated.delete(); abandoned.delete(); document.delete() }
    }

    @Test fun ghostPdfExportsAreDiscardedOnCloseAndLateExportsCannotSurvive(): Unit = onMain {
        val ghost = LumoConversation(app, null, null, homeChat = true, ghost = true)
        val ordinary = LumoConversation(app, null, null, homeChat = true)
        val pdf = LumoAttachment("Private.pdf", pdf = LumoPdf.fromBytes("%PDF-1.4\nSynthetic private bytes".toByteArray()))
        val exported = LocalPdfFiles.prepareExport(app, pdf, ghost)
        val retained = LocalPdfFiles.prepareExport(app, pdf, ordinary)
        val abandoned = File(exported.parentFile, "ghost-${UUID.randomUUID()}-${UUID.randomUUID()}.pdf").apply { writeText("abandoned private bytes") }
        try {
            assertTrue(exported.exists()); assertArrayEquals(pdf.pdf!!.bytes, exported.readBytes())
            LocalPdfFiles.cleanupTransient(app)
            assertFalse(abandoned.exists()); assertTrue(exported.exists()); assertTrue(retained.exists())
            ghost.close()
            assertFalse(exported.exists()); assertTrue(retained.exists())
            assertThrows(IOException::class.java) { LocalPdfFiles.prepareExport(app, pdf, ghost) }
            assertFalse(exported.parentFile!!.listFiles().orEmpty().any { it.name.startsWith("ghost-") })
        } finally { ghost.close(); ordinary.close(); exported.delete(); retained.delete(); abandoned.delete() }
    }

    @Test fun attachingSnapshotToGhostDraftCreatesNoShareCacheCopy(): Unit = onMain {
        val bitmap = android.graphics.Bitmap.createBitmap(64, 32, android.graphics.Bitmap.Config.ARGB_8888)
        val disk = com.plasticbuild.ripple.data.SnapshotLocations.current(app)
        val snapshot = try { disk.save(bitmap, System.currentTimeMillis()) { true }!! } finally { bitmap.recycle() }
        val shareCache = File(app.cacheDir, "snapshot-share")
        val before = shareCache.listFiles().orEmpty().map { it.name }.toSet()
        try {
            LumoSupport.setGhostHome(app, true); awaitHome()
            assertTrue(SnapshotDraftAttachments.addHome(app, listOf(snapshot.id)))
            val ghost = LumoSupport.conversation(LumoSupport.homeUrl(app))!!
            assertEquals(1, ghost.stagedAttachments.size); assertTrue(ghost.messages.isEmpty())
            assertEquals(before, shareCache.listFiles().orEmpty().map { it.name }.toSet())
            assertNotNull(disk.find(snapshot.id, System.currentTimeMillis()))
            LumoSupport.setGhostHome(app, false); awaitHome()
            assertTrue(ghost.stagedAttachments.isEmpty())
        } finally { disk.delete(snapshot.id) }
    }

    @Test fun excludingAnInFlightChatBlocksTheLearningCommitEvenIfAllowedAgain(): Unit = onMain {
        val record = chat("I prefer concise replies and metric units.")
        val message = record.messages.single()
        assertEquals(0, UserMemoryStore.learn(app, record) { _, _ ->
            LumoSupport.setChatNoLearning(app, record.id, true)
            LumoSupport.setChatNoLearning(app, record.id, false)
            """{"memories":[{"id":"${message.id}","quote":"${message.text}"}]}"""
        })
        assertEquals("", UserMemoryStore.document.value)
    }

    @Test fun learningExclusionRevokesCommitBeforeWaitingForBusyWorkspaceStorage(): Unit = onMain {
        val id = UUID.randomUUID().toString()
        val acceptedRevision = ChatLearningPolicy.revision(app, id)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val storage = async(Dispatchers.IO) { WorkspaceStore.withAccess(app) { entered.complete(Unit); release.await() } }
        try {
            entered.await()
            val exclude = async(start = CoroutineStart.UNDISPATCHED) { ChatHistoryStore.setNoLearning(app, id, true) }
            assertTrue(ChatLearningPolicy.excluded(app, id))
            assertFalse(ChatLearningPolicy.commitIfAllowed(app, id, acceptedRevision, false) { true })
            release.complete(Unit); storage.await(); exclude.await()
        } finally { release.complete(Unit); storage.cancel() }
    }

    @Test fun learningExclusionIsDurableAndAnOlderSaveCannotUndoIt(): Unit = onMain {
        val record = chat("I enjoy hiking on weekends.")
        ChatHistoryStore.save(app, record)
        LumoSupport.setChatNoLearning(app, record.id, true)
        ChatHistoryStore.save(app, record.copy(updatedAt = record.updatedAt + 10))
        assertTrue(ChatHistoryStore.loadForMaintenance(app, record.id)!!.noLearning)
        assertTrue(ChatHistoryStore.chats.value.single().noLearning)
        assertEquals(0, UserMemoryStore.learn(app, record) { _, _ -> error("Excluded chat") })
        LumoSupport.setChatNoLearning(app, record.id, false)
        ChatHistoryStore.save(app, record.copy(updatedAt = record.updatedAt + 20, noLearning = true))
        assertFalse(ChatHistoryStore.loadForMaintenance(app, record.id)!!.noLearning)
    }

    @Test fun exclusionBelongsToItsWorkspace(): Unit = onMain {
        val owner = WorkspaceStore.create(app, "Other")
        val id = UUID.randomUUID().toString()
        val other = WorkspaceStore.bound(app, owner)
        ChatHistoryStore.setNoLearning(other, id, true)
        assertTrue(ChatLearningPolicy.excluded(other, id))
        assertFalse(ChatLearningPolicy.excluded(WorkspaceStore.bound(app, WorkspaceId.DEFAULT), id))
    }

    @Test fun allowingLearningBeforeTheFirstSaveWinsOverAnOlderExcludedSnapshot(): Unit = onMain {
        val record = chat("A new excluded chat").copy(noLearning = true)
        LumoSupport.setChatNoLearning(app, record.id, false)
        ChatHistoryStore.save(app, record)
        assertFalse(ChatHistoryStore.loadForMaintenance(app, record.id)!!.noLearning)
    }

    @Test fun mergingOrdersChatsAndPreservesAttachmentsAndExclusionWithoutChangingSources() {
        val first = chat("First", 100).copy(noLearning = true,
            messages = listOf(LumoMessage("user", "First", listOf(LumoAttachment("Document", text = "Original text")), id = "same")))
        val second = chat("Second", 200).copy(messages = listOf(LumoMessage("assistant", "Second", id = "same", tools = listOf("Clock"))))
        val merged = ChatHistoryMerge.prepare(listOf(second, first), WorkspaceId.DEFAULT, 300)
        assertEquals(listOf("First", "Second"), merged.messages.map { it.text })
        assertEquals("Original text", merged.messages.first().attachments.single().text)
        assertEquals(listOf("Clock"), merged.messages.last().tools)
        assertEquals(2, merged.messages.map { it.id }.toSet().size)
        assertEquals(listOf(first.id, second.id), merged.mergedFrom)
        assertTrue(merged.noLearning); assertNotEquals(first.id, merged.id); assertEquals("same", second.messages.single().id)
    }

    @Test fun mergeRejectsCrossWorkspaceAndOversizedConversation() {
        val first = chat("First")
        val second = chat("Second").copy(workspaceId = WorkspaceId(UUID.randomUUID().toString()))
        assertThrows(IOException::class.java) { ChatHistoryMerge.prepare(listOf(first, second), WorkspaceId.DEFAULT) }
        assertThrows(IOException::class.java) { ChatHistoryMerge.prepare(listOf(first, first.copy(id = UUID.randomUUID().toString(), messages = List(80) { LumoMessage("user", "$it") })), WorkspaceId.DEFAULT) }
        val large = first.copy(id = UUID.randomUUID().toString(), messages = listOf(LumoMessage("user", "Photo", listOf(LumoAttachment("Photo", listOf(LumoImage("A".repeat(13 * 1024 * 1024))))))))
        assertThrows(IOException::class.java) { ChatHistoryMerge.prepare(listOf(first, large), WorkspaceId.DEFAULT) }
    }

    @Test fun mergingIntoHomeIsUnsentAndOriginalsAndProvenanceRemainSaved(): Unit = onMain {
        val first = chat("Earlier context").copy(noLearning = true)
        val second = chat("Later context", first.createdAt + 10)
        ChatHistoryStore.save(app, first); ChatHistoryStore.save(app, second)
        val id = LumoSupport.mergeHomeChats(app, listOf(second.id, first.id))
        val merged = LumoSupport.conversation(LumoSupport.homeUrl(app))!!
        assertEquals(id, LumoSupport.currentHomeId()); assertEquals(0, merged.submitted); assertFalse(merged.busy)
        assertTrue(merged.noLearning); assertEquals(listOf("Earlier context", "Later context"), merged.messages.map { it.text })
        assertNotNull(ChatHistoryStore.loadForMaintenance(app, first.id)); assertNotNull(ChatHistoryStore.loadForMaintenance(app, second.id))
        assertEquals(listOf(first.id, second.id), ChatHistoryStore.loadForMaintenance(app, id)!!.mergedFrom)
    }
}
