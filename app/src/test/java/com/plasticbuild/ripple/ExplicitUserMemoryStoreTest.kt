package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class ExplicitUserMemoryStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val spaces = mutableListOf<WorkspaceId>()
    private val chatId = UUID.randomUUID().toString()
    @Before fun reset() = runBlocking {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        for (suffix in listOf("", ".new", ".bak")) File(app.noBackupFilesDir, "user-memory.json$suffix").delete()
        WorkspaceStore.refresh(app); UserMemoryStore.clearVisibleState()
        UserMemoryStore.setEnabled(app, true); UserMemoryStore.setAutoLearn(app, false)
        UserMemoryStore.refresh(app)
    }
    @After fun cleanup() = runBlocking {
        WorkspaceStore.commitSelection(app, WorkspaceSelection(false, WorkspaceId.DEFAULT))
        WorkspaceStore.refresh(app)
        spaces.forEach { WorkspaceStore.delete(app, it) }
        UserMemoryStore.clearVisibleState()
    }
    private suspend fun remember(note: String = "I prefer metric units.", provider: ChatProvider = ChatProvider.LOCAL,
                                 ghost: Boolean = false, noLearning: Boolean = false,
                                 context: android.content.Context = app, canCommit: () -> Boolean = { true }) =
        UserMemoryStore.rememberExplicit(context, note, provider, chatId, ghost, noLearning, canCommit)

    @Test fun explicitRequestWorksWithAutoLearningAndProviderLearningOffAndSurvivesReload() = runBlocking {
        UserMemoryStore.setLearning(app, ChatProvider.LOCAL, false)
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.SAVED, remember().status)
        val saved = UserMemoryStore.state.value.explicitRequests.single()
        assertEquals("I prefer metric units.", saved.text); assertEquals("local", saved.provider)
        assertTrue(saved.createdAt > 0); assertTrue(saved.id.matches(Regex("[a-f0-9]{64}")))
        UserMemoryStore.clearVisibleState(); UserMemoryStore.refresh(app)
        assertEquals(saved, UserMemoryStore.state.value.explicitRequests.single())
        assertTrue(UserMemoryStore.prompt(app, "units", 2200).contains(saved.text))
    }
    @Test fun duplicateRequestHasStableIdentityAndDoesNotRewriteItsTimestampOrFile() = runBlocking {
        remember(); val first = UserMemoryStore.state.value.explicitRequests.single()
        val before = WorkspaceStore.memoryFile(app).readBytes()
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.ALREADY_SAVED, remember("  I   prefer metric units.  ", ChatProvider.LUMO).status)
        assertEquals(first, UserMemoryStore.state.value.explicitRequests.single())
        assertArrayEquals(before, WorkspaceStore.memoryFile(app).readBytes())
    }
    @Test fun sharedSeparateCopiesRemainOneLogicalItemAndRemovalDeletesEveryCopy() = runBlocking {
        UserMemoryStore.save(app, "A different manual note.")
        remember(); val id = UserMemoryStore.state.value.explicitRequests.single().id
        UserMemoryStore.setUnified(app, false)
        assertEquals(1, UserMemoryStore.state.value.explicitRequests.size)
        assertTrue(UserMemoryStore.prompt(app, "units", 2200, ChatProvider.LOCAL).contains("metric"))
        assertTrue(UserMemoryStore.prompt(app, "units", 2200, ChatProvider.LUMO).contains("metric"))
        assertTrue(UserMemoryStore.removeExplicit(app, id)); UserMemoryStore.refresh(app)
        assertTrue(UserMemoryStore.state.value.explicitRequests.isEmpty())
        assertFalse(UserMemoryStore.state.value.documents.values.any { it.contains("metric") })
        assertTrue(UserMemoryStore.state.value.documents.values.any { it.contains("different manual") })
        assertFalse(UserMemoryStore.removeExplicit(app, id))
    }
    @Test fun separateBanksReceiveOnlyRequestedNoteUntilExplicitlyCombined() = runBlocking {
        UserMemoryStore.setUnified(app, false); remember()
        val id = UserMemoryStore.state.value.explicitRequests.single().id
        assertFalse(UserMemoryStore.prompt(app, "units", 2200, ChatProvider.LUMO).contains("metric"))
        remember(provider = ChatProvider.LUMO)
        assertEquals(id, UserMemoryStore.state.value.explicitRequests.single().id)
        UserMemoryStore.setUnified(app, true)
        assertEquals(1, UserMemoryStore.state.value.explicitRequests.size)
    }
    @Test fun ghostExcludedNoLearningAndDisabledMemoryNeverWrite() = runBlocking {
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.BLOCKED, remember(ghost = true).status)
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.BLOCKED, remember(noLearning = true).status)
        ChatLearningPolicy.setExcluded(app, chatId, true)
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.BLOCKED, remember().status)
        ChatLearningPolicy.setExcluded(app, chatId, false); UserMemoryStore.setEnabled(app, false)
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.BLOCKED, remember().status)
        assertFalse(WorkspaceStore.memoryFile(app).exists()); assertTrue(UserMemoryStore.state.value.explicitRequests.isEmpty())
    }
    @Test fun staleTurnBeforeWriteAndAtAtomicCommitCannotReplaceExistingNotes() = runBlocking {
        UserMemoryStore.save(app, "An existing manual note.")
        val before = WorkspaceStore.memoryFile(app).readBytes()
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.BLOCKED, remember(canCommit = { false }).status)
        var checks = 0
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.BLOCKED, remember(canCommit = { ++checks < 4 }).status)
        assertTrue(checks >= 4); assertArrayEquals(before, WorkspaceStore.memoryFile(app).readBytes())
        UserMemoryStore.refresh(app); assertTrue(UserMemoryStore.state.value.explicitRequests.isEmpty())
    }
    @Test fun privacyRevisionChangeDuringPreparationBlocksEvenAfterReallow() = runBlocking {
        var once = false
        val result = remember(canCommit = {
            if (!once) { once = true; ChatLearningPolicy.setExcluded(app, chatId, true); ChatLearningPolicy.setExcluded(app, chatId, false) }
            true
        })
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.BLOCKED, result.status)
        assertFalse(WorkspaceStore.memoryFile(app).exists())
    }
    @Test fun workspaceListAndRemovalAreBoundToTheirOriginalNamespace() = runBlocking {
        remember("Default workspace detail.")
        val defaultId = UserMemoryStore.state.value.explicitRequests.single().id
        val owner = WorkspaceStore.create(app, "Explicit tests").also(spaces::add)
        WorkspaceStore.commitSelection(app, WorkspaceSelection(true, owner)); WorkspaceStore.refresh(app)
        UserMemoryStore.clearVisibleState(); UserMemoryStore.refresh(app)
        assertTrue(UserMemoryStore.state.value.explicitRequests.isEmpty())
        remember("Named workspace detail."); val named = UserMemoryStore.state.value.explicitRequests.single()
        assertFalse(UserMemoryStore.removeExplicit(app, defaultId))
        val original = WorkspaceStore.bound(app, WorkspaceId.DEFAULT)
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.BLOCKED, remember(context = original).status)
        UserMemoryStore.refresh(original); assertEquals(named, UserMemoryStore.state.value.explicitRequests.single())
        WorkspaceStore.commitSelection(app, WorkspaceSelection(false, WorkspaceId.DEFAULT)); WorkspaceStore.refresh(app)
        UserMemoryStore.refresh(app); assertEquals(defaultId, UserMemoryStore.state.value.explicitRequests.single().id)
    }
    @Test fun legacyVersionsReadWithoutInventingExplicitRequestsAndUpgradePreservesNotes() = runBlocking {
        WorkspaceStore.memoryFile(app).writeText(JSONObject().put("version", 1).put("text", "Legacy manual detail.").toString())
        UserMemoryStore.refresh(app); assertTrue(UserMemoryStore.state.value.explicitRequests.isEmpty())
        remember(); UserMemoryStore.clearVisibleState(); UserMemoryStore.refresh(app)
        assertTrue(UserMemoryStore.document.value.contains("Legacy manual detail."))
        assertEquals(1, UserMemoryStore.state.value.explicitRequests.size)
        val json = JSONObject(WorkspaceStore.memoryFile(app).readText())
        assertEquals(2, json.getInt("version"))
        assertEquals(1, (0 until json.getJSONArray("notes").length()).count { json.getJSONArray("notes").getJSONObject(it).optBoolean("explicit") })
        WorkspaceStore.memoryFile(app).writeText(JSONObject().put("version", 2).put("unified", true)
            .put("seen", JSONArray()).put("notes", JSONArray().put(JSONObject().put("text", "Old version two note.")
                .put("source", "manual").put("at", 1).put("bank", "shared"))).toString())
        UserMemoryStore.refresh(app); assertTrue(UserMemoryStore.state.value.explicitRequests.isEmpty())
        assertTrue(UserMemoryStore.document.value.contains("Old version two"))
    }
    @Test fun returnedListIsImmutableAndOlderSnapshotsDoNotChange() = runBlocking {
        remember(); val previous = UserMemoryStore.state.value.explicitRequests
        try { (previous as MutableList<UserExplicitMemory>).clear(); fail("Exposed list must be immutable") }
        catch (_: UnsupportedOperationException) { }
        remember("I prefer concise answers.")
        assertEquals(1, previous.size); assertEquals(2, UserMemoryStore.state.value.explicitRequests.size)
    }
    @Test fun fullMemoryRejectsNewDetailWithoutDeletingAnyExistingData() = runBlocking {
        UserMemoryStore.save(app, "a".repeat(UserMemoryStore.MAX_DOCUMENT_BYTES))
        val before = WorkspaceStore.memoryFile(app).readBytes()
        assertEquals(UserMemoryStore.ExplicitMemoryStatus.BLOCKED, remember().status)
        assertArrayEquals(before, WorkspaceStore.memoryFile(app).readBytes())
    }
    @Test fun removedExplicitCommandIsNotAutomaticallyLearnedAgain() = runBlocking {
        remember(); UserMemoryStore.removeExplicit(app, UserMemoryStore.state.value.explicitRequests.single().id)
        UserMemoryStore.setAutoLearn(app, true)
        val request = LumoMessage("user", "Remember that I prefer metric units.")
        val chat = StoredLumoChat(chatId, "Synthetic explicit request", 1, 2, listOf(request), provider = "local")
        assertEquals(0, UserMemoryStore.learn(app, chat) { _, _ -> error("Explicit commands must not be automatic-learning input") })
        assertTrue(UserMemoryStore.state.value.explicitRequests.isEmpty())
        assertEquals("", UserMemoryStore.document.value)
    }
}
