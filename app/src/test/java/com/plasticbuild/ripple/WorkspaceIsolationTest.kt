package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

/** Real atomic storage and production request preparation; no model or network substitution. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class WorkspaceIsolationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val owners = mutableListOf<WorkspaceId>()
    private val records = mutableListOf<StoredLumoChat>()
    private val attachments = mutableListOf<LumoAttachment>()
    @Before fun prepare() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        WorkspaceStore.refresh(app)
        ChatHistoryStore.clearVisibleState(); UserMemoryStore.clearVisibleState()
    }
    @After fun cleanup() = runBlocking {
        select(WorkspaceId.DEFAULT, false)
        owners.forEach { owner -> runCatching { WorkspaceStore.delete(app, owner) } }
        records.forEach { record -> runCatching { ChatHistoryStore.delete(WorkspaceStore.bound(app, record.workspaceId), record.id) } }
        attachments.forEach { it.discard() }
    }
    private suspend fun space(name: String) = WorkspaceStore.create(app, name).also { owners += it }
    private suspend fun select(owner: WorkspaceId, enabled: Boolean = true) {
        WorkspaceStore.commitSelection(app, WorkspaceSelection(enabled, owner))
        ChatHistoryStore.clearVisibleState(); UserMemoryStore.clearVisibleState()
        WorkspaceStore.refresh(app)
    }
    private fun content(owner: WorkspaceId) = WorkspaceStore.bound(app, owner)
    private fun chat(owner: WorkspaceId, text: String, id: String = UUID.randomUUID().toString(), photo: LumoAttachment? = null): StoredLumoChat {
        val now = System.currentTimeMillis()
        return StoredLumoChat(id, text, now, now, listOf(LumoMessage("user", text, listOfNotNull(photo)),
            LumoMessage("assistant", "$text answer")), provider = "local", workspaceId = owner).also { records += it }
    }
    private fun photo(color: Int): LumoAttachment {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val bytes = ByteArrayOutputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out); out.toByteArray() }
        return LumoAttachment("Owned photo", listOf(LumoImage(Base64.encodeToString(bytes, Base64.NO_WRAP), bitmap))).also { attachments += it }
    }

    @Test fun disabledReadsDoNotCreateCatalogOrChangeLegacyPaths() = runBlocking {
        assertFalse(WorkspaceStore.enabled(app))
        assertEquals(WorkspaceId.DEFAULT, WorkspaceStore.id(app))
        assertEquals(File(app.noBackupFilesDir, "lumo-chats"), WorkspaceStore.chatRoot(app))
        assertEquals(File(app.noBackupFilesDir, "user-memory.json"), WorkspaceStore.memoryFile(app))
        WorkspaceStore.refresh(app)
        assertFalse(File(app.noBackupFilesDir, "workspaces/catalog.json").exists())
        assertSame(app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE), WorkspaceStore.preferences(app))
    }

    @Test fun enableDisableCyclesPreserveLegacyBytesAndRememberNamedSelection() = runBlocking {
        val original = chat(WorkspaceId.DEFAULT, "Legacy chat — ş")
        ChatHistoryStore.save(app, original)
        UserMemoryStore.save(app, "Default memory — ü")
        val chatFile = File(WorkspaceStore.chatRoot(app), "${original.id}/chat.json")
        val beforeChat = chatFile.readBytes(); val beforeMemory = WorkspaceStore.memoryFile(app).readBytes()
        val a = space("Planning")
        select(a); assertTrue(ChatHistoryStore.listForMaintenance(app).isEmpty())
        UserMemoryStore.save(app, "Planning memory")
        select(a, false)
        assertEquals(WorkspaceId.DEFAULT, WorkspaceStore.id(app))
        assertEquals(a, WorkspaceStore.state.value.selected)
        assertArrayEquals(beforeChat, chatFile.readBytes())
        assertArrayEquals(beforeMemory, WorkspaceStore.memoryFile(app).readBytes())
        select(a)
        assertTrue(UserMemoryStore.prompt(app, "memory", 2200).contains("Planning memory"))
        assertFalse(UserMemoryStore.prompt(app, "memory", 2200).contains("Default memory"))
    }

    @Test fun sameChatIdKeepsOriginalMessagesPhotosSummaryAndPinsInSeparateRoots() = runBlocking {
        val a = space("A"); val b = space("B"); val id = UUID.randomUUID().toString()
        val first = chat(a, "ALPHA", id, photo(0xffff0000.toInt()))
        val second = chat(b, "BRAVO", id, photo(0xff0000ff.toInt()))
        ChatHistoryStore.save(content(a), first); ChatHistoryStore.save(content(b), second)
        ChatHistoryStore.writeContextSummary(content(a), id, "ALPHA SUMMARY")
        ChatHistoryStore.writeContextSummary(content(b), id, "BRAVO SUMMARY")
        ChatHistoryStore.setPinnedBatch(content(a), listOf(id), true)
        val loadedA = requireNotNull(ChatHistoryStore.loadForMaintenance(content(a), id))
        val loadedB = requireNotNull(ChatHistoryStore.loadForMaintenance(content(b), id))
        assertEquals(a, loadedA.workspaceId); assertEquals(b, loadedB.workspaceId)
        assertEquals("ALPHA", loadedA.messages.first().text); assertEquals("BRAVO", loadedB.messages.first().text)
        assertEquals(first.messages.first().attachments.first().images.first().jpeg, loadedA.messages.first().attachments.first().images.first().jpeg)
        assertNotEquals(loadedA.messages.first().attachments.first().images.first().jpeg, loadedB.messages.first().attachments.first().images.first().jpeg)
        assertEquals("ALPHA SUMMARY", ChatHistoryStore.readContextSummary(content(a), id))
        assertEquals("BRAVO SUMMARY", ChatHistoryStore.readContextSummary(content(b), id))
        select(a); ChatHistoryStore.refresh(app); assertTrue(ChatHistoryStore.chats.value.single().pinned)
        select(b); ChatHistoryStore.refresh(app); assertFalse(ChatHistoryStore.chats.value.single().pinned)
    }

    @Test fun deletingOneChatDoesNotTombstoneSameIdentifierInAnotherWorkspace() = runBlocking {
        val a = space("A"); val b = space("B"); val id = UUID.randomUUID().toString()
        ChatHistoryStore.save(content(a), chat(a, "A", id))
        val second = chat(b, "B", id); ChatHistoryStore.save(content(b), second)
        ChatHistoryStore.delete(content(a), id)
        ChatHistoryStore.save(content(b), second.copy(updatedAt = second.updatedAt + 1, draft = "B draft"))
        assertNull(ChatHistoryStore.loadForMaintenance(content(a), id))
        assertEquals("B draft", ChatHistoryStore.loadForMaintenance(content(b), id)?.draft)
    }

    @Test fun oldOwnerSaveAfterSwitchCannotWriteOrPublishIntoNewWorkspace() = runBlocking {
        val a = space("A"); val b = space("B")
        val captured = chat(a, "A PRIVATE")
        select(b)
        ChatHistoryStore.save(app, captured) // Deliberately pass mutable active B, immutable record owns A.
        assertTrue(ChatHistoryStore.chats.value.isEmpty())
        assertTrue(ChatHistoryStore.listForMaintenance(content(b)).isEmpty())
        assertEquals("A PRIVATE", ChatHistoryStore.loadForMaintenance(content(a), captured.id)?.messages?.first()?.text)
    }

    @Test fun historyOffAndRetentionAreScopedAndCannotCancelAnotherOwnersSave() = runBlocking {
        val a = space("A"); val b = space("B")
        ChatHistoryStore.setSavingEnabled(content(a), false)
        ProviderPolicy.setHistoryEnabled(content(a), "local", false)
        ChatHistoryStore.setRetentionDays(content(a), 7).join()
        assertTrue(ChatHistoryStore.savingEnabled(content(b)))
        assertEquals(30, ChatHistoryStore.retentionDays(content(b)))
        val bChat = chat(b, "B survives policy A")
        ChatHistoryStore.save(content(b), bChat)
        assertNotNull(ChatHistoryStore.loadForMaintenance(content(b), bChat.id))
        val aChat = chat(a, "A not retained")
        ChatHistoryStore.save(content(a), aChat)
        assertNull(ChatHistoryStore.loadForMaintenance(content(a), aChat.id))
    }

    @Test fun memoryDocumentsAndProviderSharingPoliciesStayInTheirOwner() = runBlocking {
        val a = space("A"); val b = space("B")
        UserMemoryStore.save(content(a), "I prefer ALPHA units.")
        UserMemoryStore.save(content(b), "I prefer BRAVO units.")
        UserMemoryStore.setSharing(content(a), ChatProvider.LUMO, false)
        assertEquals("", UserMemoryStore.prompt(content(a), "units", 2200, ChatProvider.LUMO))
        val bPrompt = UserMemoryStore.prompt(content(b), "units", 2200, ChatProvider.LUMO)
        assertTrue(bPrompt.contains("BRAVO")); assertFalse(bPrompt.contains("ALPHA"))
        assertTrue(UserMemoryStore.prompt(content(a), "units", 2200).contains("ALPHA"))
    }

    @Test fun pausedLearnerWritesOnlyOriginalOwnerAndDoesNotPublishOverNewMemory() = runBlocking {
        val a = space("A"); val b = space("B"); select(a)
        val source = chat(a, "I prefer ALPHA answers every day.")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val learning = async { UserMemoryStore.learn(content(a), source) { _, _ ->
            entered.complete(Unit); release.await()
            """{"memories":[{"id":"${source.messages.first().id}","quote":"I prefer ALPHA answers every day."}]}"""
        } }
        entered.await(); select(b); UserMemoryStore.save(app, "BRAVO manual memory")
        release.complete(Unit); assertEquals(1, learning.await())
        assertEquals("BRAVO manual memory", UserMemoryStore.document.value)
        assertFalse(UserMemoryStore.prompt(content(b), "answers", 2200).contains("ALPHA"))
        assertTrue(UserMemoryStore.prompt(content(a), "answers", 2200).contains("ALPHA"))
    }

    @Test fun deletingWorkspaceDuringInferenceRejectsLateLearningAndCapturedSaves() = runBlocking {
        val a = space("A"); val b = space("B"); select(a)
        val source = chat(a, "I prefer private ALPHA answers.")
        val captured = content(a)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val learning = async { runCatching { UserMemoryStore.learn(captured, source) { _, _ ->
            entered.complete(Unit); release.await()
            """{"memories":[{"id":"${source.messages.first().id}","quote":"I prefer private ALPHA answers."}]}"""
        } } }
        entered.await(); select(b); WorkspaceStore.delete(app, a)
        release.complete(Unit)
        assertTrue(learning.await().exceptionOrNull() is IOException)
        assertTrue(runCatching { ChatHistoryStore.save(captured, source) }.exceptionOrNull() is IOException)
        assertFalse(File(app.noBackupFilesDir, "workspaces/${a.value}").exists())
        assertTrue(runCatching { UserMemoryStore.setSharing(captured, ChatProvider.LUMO, true) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { ChatHistoryStore.setSavingEnabled(captured, false) }.exceptionOrNull() is IOException)
        assertFalse(File(app.applicationInfo.dataDir, "shared_prefs/workspace_${a.value}.xml").exists())
        assertTrue(ChatHistoryStore.listForMaintenance(content(b)).isEmpty())
        assertFalse(WorkspaceStore.memoryFile(content(b)).exists())
    }

    @Test fun offThenOnStillInvalidatesPausedLearnerInOnlyThatWorkspace() = runBlocking {
        val a = space("A"); val source = chat(a, "I prefer concise ALPHA answers.")
        assertEquals(0, UserMemoryStore.learn(content(a), source) { _, _ ->
            UserMemoryStore.setAutoLearn(content(a), false); UserMemoryStore.setAutoLearn(content(a), true)
            """{"memories":[{"id":"${source.messages.first().id}","quote":"I prefer concise ALPHA answers."}]}"""
        })
        assertEquals("", UserMemoryStore.prompt(content(a), "answers", 2200))
    }

    @Test fun productionPersonalizationAndSerializedPayloadUseCapturedOwnerOnly() = runBlocking {
        val a = space("A"); val b = space("B")
        UserMemoryStore.save(content(a), "ALPHA_PRIVATE_MEMORY")
        UserMemoryStore.save(content(b), "BRAVO_PRIVATE_MEMORY")
        select(b)
        val history = listOf(LumoMessage("user", "BRAVO first"), LumoMessage("assistant", "BRAVO previous answer"), LumoMessage("user", "My preference?"))
        val input = ChatProviders.personalizedInput(app, b, ChatProvider.LUMO, history, "Assistant", true)
        val payload = LumoProtocol.payload(input.history, systemPrompt = input.systemPrompt, visualSearchPrompt = false).toString()
        assertTrue(payload.contains("BRAVO_PRIVATE_MEMORY")); assertFalse(payload.contains("ALPHA_PRIVATE_MEMORY"))
        assertEquals(history, input.history)
        val oldInput = ChatProviders.personalizedInput(app, a, ChatProvider.LUMO, listOf(LumoMessage("user", "A question")), "Assistant", true)
        assertTrue(oldInput.systemPrompt.contains("ALPHA_PRIVATE_MEMORY")); assertFalse(oldInput.systemPrompt.contains("BRAVO_PRIVATE_MEMORY"))
        assertSame(app, WorkspaceStore.base(content(a)))
    }

    @Test fun namedWorkspaceNeverImplicitlyRetrievesSharedSnapshotContext() = runBlocking {
        val a = space("A")
        val explicit = LumoAttachment("Explicit shared-library selection", text = "EXPLICIT BRAVO DOCUMENT")
        val history = listOf(LumoMessage("user", "Read my saved photos", listOf(explicit)))
        val prepared = LocalSnapshotContext.prepare(ChatProvider.LOCAL, true, content(a), history, "Assistant")
        assertEquals(history, prepared.history)
        assertEquals("Assistant", prepared.systemPrompt)
        assertEquals("EXPLICIT BRAVO DOCUMENT", prepared.history.single().attachments.single().text)
    }

    @Test fun renamePreservesStableStorageAndDeleteCannotTouchDefault() = runBlocking {
        val legacy = chat(WorkspaceId.DEFAULT, "Default survives")
        ChatHistoryStore.save(app, legacy)
        val a = space("A"); val first = chat(a, "A content"); ChatHistoryStore.save(content(a), first)
        val bytes = File(WorkspaceStore.chatRoot(content(a)), "${first.id}/chat.json").readBytes()
        WorkspaceStore.rename(app, a, "Renamed / label")
        assertArrayEquals(bytes, File(WorkspaceStore.chatRoot(content(a)), "${first.id}/chat.json").readBytes())
        WorkspaceStore.delete(app, a)
        assertNotNull(ChatHistoryStore.loadForMaintenance(app, legacy.id))
        assertTrue(runCatching { WorkspaceStore.delete(app, WorkspaceId.DEFAULT) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun invalidIdentifiersNamesAndDuplicateCatalogEntriesFailClosed() = runBlocking {
        assertTrue(runCatching { WorkspaceId("../../default") }.isFailure)
        assertTrue(runCatching { space("Default") }.isFailure)
        assertTrue(runCatching { space("line\nbreak") }.isFailure)
        space("Planning")
        assertTrue(runCatching { space("planning") }.isFailure)
        assertTrue(runCatching { space("x".repeat(41)) }.isFailure)
    }

    @Test fun corruptCatalogCannotRedirectCapturedNamedOwnerIntoDefault() = runBlocking {
        val a = space("A"); val captured = content(a)
        UserMemoryStore.save(app, "DEFAULT KEEP")
        val catalog = File(app.noBackupFilesDir, "workspaces/catalog.json")
        val original = catalog.readBytes()
        try {
            catalog.writeText("{malformed")
            assertTrue(runCatching { UserMemoryStore.save(captured, "A PRIVATE") }.isFailure)
            assertTrue(runCatching { WorkspaceStore.commitSelection(app, WorkspaceSelection(true, a)) }.isFailure)
            assertFalse(WorkspaceStore.enabled(app))
            assertTrue(UserMemoryStore.prompt(app, "memory", 2200).contains("DEFAULT KEEP"))
            assertFalse(UserMemoryStore.prompt(app, "memory", 2200).contains("A PRIVATE"))
        } finally { catalog.writeBytes(original) }
    }
}
