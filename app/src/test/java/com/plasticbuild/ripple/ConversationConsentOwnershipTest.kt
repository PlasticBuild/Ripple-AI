package com.plasticbuild.ripple

import android.Manifest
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

/** Model/network/GPS-free checks for callbacks that arrive after their own prompt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class ConversationConsentOwnershipTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    }
    private fun chat(skipSystemPermission: Boolean = false, ghost: Boolean = false) = LumoConversation(app, null, null,
        homeChat = true, provider = ChatProvider.LOCAL,
        ghost = ghost,
        completion = ChatCompletionBackend { _, _, _, _, _ -> error("Consent tests must not invoke a backend") },
        placeLookup = if (skipSystemPermission) ({ _, _ -> emptyList() }) else null)

    // Android Main is paused by Robolectric. Decode/consent resumptions need its
    // queue pumped, and a stuck test must fail within a bounded wall-clock time.
    private fun runMainTest(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val result = work.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(15_000) {
                while (!result.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10)); delay(5) }
            }
            result.await()
        } finally { work.cancel() }
    }
    private suspend fun waitUntil(condition: () -> Boolean) {
        withTimeout(5_000) { while (!condition()) delay(1) }
    }

    @Test fun oldOnlineDialogCannotApproveOrDeclineANewerQuestion() = runMainTest {
        val owner = chat()
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            val oldToken = requireNotNull(owner.onlineConsentToken)
            owner.approveOnlineOnce(false, oldToken)
            val second = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            val newToken = requireNotNull(owner.onlineConsentToken)
            assertNotEquals(oldToken, newToken)
            owner.approveOnlineOnce(true, oldToken)
            owner.approveOnlineOnce(false, oldToken)
            assertEquals(newToken, owner.onlineConsentToken)
            assertEquals(ChatProvider.LUMO, owner.onlineConsentPending)
            assertFalse(second.isCompleted)
            owner.approveOnlineOnce(false, newToken)
            assertFalse(first.await()); assertFalse(second.await())
        } finally { owner.close() }
    }

    @Test fun cancelledOldOnlineContinuationCannotClearNewPendingPrompt() = runMainTest {
        val owner = chat()
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            val oldToken = requireNotNull(owner.onlineConsentToken)
            // Arrange an old cleanup after the next prompt has taken ownership.
            val second = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            val newToken = requireNotNull(owner.onlineConsentToken)
            first.cancel(); waitUntil { first.isCompleted }
            assertEquals(newToken, owner.onlineConsentToken)
            assertEquals(ChatProvider.LUMO, owner.onlineConsentPending)
            owner.approveOnlineOnce(true, oldToken)
            assertFalse(second.isCompleted)
            owner.approveOnlineOnce(true, newToken)
            assertTrue(second.await()); assertTrue(first.isCancelled)
        } finally { owner.close() }
    }

    @Test fun conversationApprovalSkipsRepeatedPromptsButNotOtherHelpersOrNewChats() = runMainTest {
        val owner = chat(); val other = chat()
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            owner.approveOnlineHelp(OnlineHelpApproval.CONVERSATION)
            assertTrue(first.await()); assertTrue(owner.requestOnlineConsent(ChatProvider.LUMO))
            assertNull(owner.onlineConsentPending); assertTrue(AssistantHelpSettings.askBeforeOnline(app))
            val otherHelper = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.fromKey("gemini")) }
            assertNotNull(owner.onlineConsentPending); owner.approveOnlineOnce(false); assertFalse(otherHelper.await())
            val newChat = async(start = CoroutineStart.UNDISPATCHED) { other.requestOnlineConsent(ChatProvider.LUMO) }
            assertNotNull(other.onlineConsentPending); other.approveOnlineOnce(false); assertFalse(newChat.await())
        } finally { owner.close(); other.close() }
    }

    @Test fun revocationForcesExistingConversationToAskAgain() = runMainTest {
        val owner = chat()
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            owner.approveOnlineHelp(OnlineHelpApproval.CONVERSATION); assertTrue(first.await())
            AssistantHelpSettings.setAskBeforeOnline(app, true)
            val next = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            assertNotNull(owner.onlineConsentToken); owner.approveOnlineOnce(false); assertFalse(next.await())
        } finally { owner.close() }
    }

    @Test fun addingGoogleToNarrowerConversationGrantRequiresApprovalAgain() = runMainTest {
        GoogleSourceSearch.setEnabled(app, false)
        val owner = chat()
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            owner.approveOnlineHelp(OnlineHelpApproval.CONVERSATION); assertTrue(first.await())
            assertTrue(owner.requestOnlineConsent(ChatProvider.LUMO))
            GoogleSourceSearch.setEnabled(app, true)
            val next = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            assertNotNull(owner.onlineConsentToken); owner.approveOnlineOnce(false); assertFalse(next.await())
        } finally { owner.close() }
    }

    @Test fun staleAlwaysAllowCallbackCannotPersistConsentOrChangeLocalOnly() = runMainTest {
        val owner = chat()
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            val token = requireNotNull(owner.onlineConsentToken)
            owner.approveOnlineOnce(false); assertFalse(first.await())
            owner.approveOnlineHelp(OnlineHelpApproval.ALWAYS, token)
            assertTrue(AssistantHelpSettings.askBeforeOnline(app))
            val next = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            ChatRoutingSettings.setLocalOnly(app, true)
            owner.approveOnlineHelp(OnlineHelpApproval.ALWAYS)
            assertFalse(next.await()); assertTrue(AssistantHelpSettings.askBeforeOnline(app))
            assertTrue(ChatRoutingSettings.localOnly(app))
        } finally { owner.close() }
    }

    @Test fun oldLocationDialogCannotGrantANewerNearbyLookup() = runMainTest {
        val owner = chat(skipSystemPermission = true)
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestLocationConsent() }
            val oldToken = requireNotNull(owner.locationConsentToken)
            owner.approveLocationOnce(false, oldToken)
            val second = async(start = CoroutineStart.UNDISPATCHED) { owner.requestLocationConsent() }
            val newToken = requireNotNull(owner.locationConsentToken)
            owner.approveLocationOnce(true, oldToken)
            owner.approveLocationOnce(false, oldToken)
            assertEquals(newToken, owner.locationConsentToken); assertTrue(owner.locationConsentPending)
            assertFalse(second.isCompleted)
            owner.approveLocationOnce(false, newToken)
            assertFalse(first.await()); assertFalse(second.await())
        } finally { owner.close() }
    }

    @Test fun cancelledOldLocationContinuationCannotClearNewPendingPrompt() = runMainTest {
        val owner = chat(skipSystemPermission = true)
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestLocationConsent() }
            val second = async(start = CoroutineStart.UNDISPATCHED) { owner.requestLocationConsent() }
            val newToken = requireNotNull(owner.locationConsentToken)
            first.cancel(); waitUntil { first.isCompleted }
            assertEquals(newToken, owner.locationConsentToken); assertTrue(owner.locationConsentPending)
            owner.approveLocationOnce(true, newToken)
            assertTrue(second.await()); assertTrue(first.isCancelled)
        } finally { owner.close() }
    }

    @Test fun oldAndroidPermissionResultCannotGrantOrCancelNewLocationRequest() = runMainTest {
        val owner = chat()
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestLocationConsent() }
            owner.approveLocationOnce(true, requireNotNull(owner.locationConsentToken))
            waitUntil { owner.locationPermissionPending }
            val oldToken = requireNotNull(owner.locationPermissionToken)
            owner.cancelLocationPermission(oldToken)
            val second = async(start = CoroutineStart.UNDISPATCHED) { owner.requestLocationConsent() }
            owner.approveLocationOnce(true, requireNotNull(owner.locationConsentToken))
            waitUntil { owner.locationPermissionToken != null && owner.locationPermissionToken != oldToken }
            val newToken = requireNotNull(owner.locationPermissionToken)
            // The OS may already have granted a permission when its stale callback arrives.
            shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
            owner.completeLocationPermission(oldToken); owner.cancelLocationPermission(oldToken)
            assertEquals(newToken, owner.locationPermissionToken); assertTrue(owner.locationPermissionPending)
            assertFalse(second.isCompleted)
            owner.completeLocationPermission(newToken)
            assertFalse(first.await()); assertTrue(second.await())
        } finally { owner.close() }
    }

    @Test fun cancelledOldPermissionContinuationCannotClearNewPendingPermission() = runMainTest {
        val owner = chat()
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestLocationConsent() }
            owner.approveLocationOnce(true, requireNotNull(owner.locationConsentToken))
            waitUntil { owner.locationPermissionPending }
            val oldToken = requireNotNull(owner.locationPermissionToken)
            val second = async(start = CoroutineStart.UNDISPATCHED) { owner.requestLocationConsent() }
            owner.approveLocationOnce(true, requireNotNull(owner.locationConsentToken))
            waitUntil { owner.locationPermissionToken != null && owner.locationPermissionToken != oldToken }
            val newToken = requireNotNull(owner.locationPermissionToken)
            first.cancel(); waitUntil { first.isCompleted }
            assertEquals(newToken, owner.locationPermissionToken); assertTrue(owner.locationPermissionPending)
            shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
            owner.completeLocationPermission(oldToken)
            assertFalse(second.isCompleted)
            owner.completeLocationPermission(newToken)
            assertTrue(second.await()); assertTrue(first.isCancelled)
        } finally { owner.close() }
    }
    @Test fun spokenNearestDunkinQuestionUsesMapsWithoutAskingTheModelToInventTools() = runMainTest {
        var requested: String? = null
        var backendCalls = 0
        val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, _ -> backendCalls++; error("Known place questions bypass model generation") },
            placeLookup = { _, query -> requested = query; listOf(com.plasticbuild.ripple.maps.MapPlace(42.36, -71.06, "Synthetic Dunkin")) })
        try {
            assertTrue(owner.send("Can you tell me where the nearest Dunkin donuts is?"))
            waitUntil { owner.locationConsentPending }
            assertNull(requested); assertEquals(0, backendCalls)
            owner.approveLocationOnce(true)
            waitUntil { !owner.busy }
            assertNull(owner.error)
            assertEquals("Dunkin donuts near me", requested)
            assertEquals(0, backendCalls)
            val reply = owner.messages.last()
            assertEquals(listOf("Maps"), reply.tools)
            assertEquals("Synthetic Dunkin", com.plasticbuild.ripple.maps.AssistantPlaceLookup.places(reply.attachments.single()).single().label)
        } finally { owner.close() }
    }
    @Test fun weatherNearMeDoesNotBecomeAPlaceSearch() = runMainTest {
        var completions = 0
        val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, _, _, _, _ -> completions++; "A forecast" },
            placeLookup = { _, _ -> error("Weather must not search Photon for a place named weather") })
        try {
            assertTrue(owner.send("Find weather near me"))
            waitUntil { !owner.busy }
            assertNull(owner.error); assertEquals(1, completions)
            assertFalse(owner.locationConsentPending)
            assertEquals("A forecast", owner.messages.last().text)
        } finally { owner.close() }
    }
    @Test fun explicitEngineQueryDoesNotBecomeASettingsChange() = runMainTest {
        var completions = 0
        val owner = LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL,
            completion = ChatCompletionBackend { _, history, _, _, _ ->
                completions++; assertEquals("Use Google search engine to find my local weather", history.last().text); "Search response"
            })
        try {
            assertTrue(owner.send("Use Google search engine to find my local weather"))
            waitUntil { !owner.busy }
            assertNull(owner.error); assertEquals(1, completions)
            assertEquals("Search response", owner.messages.last().text)
        } finally { owner.close() }
    }

    @Test fun ghostIgnoresGlobalAlwaysAllowAndNeverPersistsConversationOrAlwaysApprovals() = runMainTest {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val owner = chat(ghost = true)
        try {
            for (choice in listOf(OnlineHelpApproval.ALWAYS, OnlineHelpApproval.CONVERSATION, OnlineHelpApproval.ONCE, OnlineHelpApproval.ONCE)) {
                val pending = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
                assertNotNull(owner.onlineConsentToken)
                owner.approveOnlineHelp(choice)
                assertEquals(choice == OnlineHelpApproval.ONCE, pending.await())
            }
            assertEquals(before, app.getSharedPreferences("circle_custom", 0).all)
        } finally { owner.close() }
    }

    @Test fun ghostPhotoRejectsEraseAndLateRetiredOwnerApprovalWithoutChangingSavedPreference() = runMainTest {
        OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA)
        OnlineMediaSettings.setAskEveryTime(app, false)
        val owner = chat(ghost = true)
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineMedia() }
            assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, owner.mediaConsentDefault)
            val staleToken = requireNotNull(owner.mediaConsentToken)
            owner.chooseOnlineMedia(OnlineMediaMode.ERASE_METADATA)
            assertNull(first.await())
            val second = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineMedia() }
            owner.chooseOnlineMedia(OnlineMediaMode.LOCAL_DESCRIPTION, staleToken)
            assertFalse(second.isCompleted)
            owner.close()
            owner.chooseOnlineMedia(OnlineMediaMode.LOCAL_DESCRIPTION)
            assertNull(second.await())
            assertEquals(OnlineMediaMode.ERASE_METADATA, OnlineMediaSettings.mode(app))
            assertFalse(OnlineMediaSettings.askEveryTime(app))
        } finally { owner.close() }
    }

    @Test fun browserIdentityBelongsToOneLiveOwnerAndClosedOwnersCannotBecomeSharedBrowsers() = runMainTest {
        val ordinary = chat(); val owner = chat(ghost = true)
        try {
            val ordinaryToken = requireNotNull(ordinary.browserSessionId())
            val token = requireNotNull(owner.browserSessionId())
            assertNotEquals(ordinaryToken, token)
            assertFalse(BrowserPrivacy.isGhostSession(ordinaryToken)); assertTrue(BrowserPrivacy.isGhostSession(token))
            assertEquals(token, owner.browserSessionId())
            owner.close()
            assertTrue(runCatching { owner.browserSessionId() }.exceptionOrNull() is java.io.IOException)
            assertFalse(BrowserPrivacy.isSessionActive(token))
            assertEquals(ordinaryToken, ordinary.browserSessionId())
            ordinary.close()
            assertFalse(BrowserPrivacy.isSessionActive(ordinaryToken))
            assertTrue(runCatching { ordinary.browserSessionId() }.exceptionOrNull() is java.io.IOException)
        } finally { ordinary.close(); owner.close() }
    }

    @Test fun workspaceChangeRejectsPendingGhostSearchPhotoAndBrowserCallbacks() = runMainTest {
        val owner = chat(ghost = true)
        var other: WorkspaceId? = null
        try {
            val search = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineConsent(ChatProvider.LUMO) }
            val photo = async(start = CoroutineStart.UNDISPATCHED) { owner.requestOnlineMedia() }
            other = WorkspaceStore.create(app, "Consent ${java.util.UUID.randomUUID().toString().take(8)}")
            WorkspaceStore.commitSelection(app, WorkspaceSelection(true, requireNotNull(other)))
            owner.approveOnlineOnce(true)
            owner.chooseOnlineMedia(OnlineMediaMode.LOCAL_DESCRIPTION)
            assertFalse(search.await()); assertNull(photo.await())
            assertTrue(runCatching { owner.browserSessionId() }.exceptionOrNull() is java.io.IOException)
            assertFalse(owner.requestOnlineConsent(ChatProvider.LUMO)); assertNull(owner.requestOnlineMedia())
        } finally {
            owner.close()
            WorkspaceStore.commitSelection(app, WorkspaceSelection(false, WorkspaceId.DEFAULT))
            other?.let { WorkspaceStore.delete(app, it) }
        }
    }

    @Test fun liveOrdinaryOwnerCanReopenAfterCookieClearButDeletedChatCannot() = runMainTest {
        val id = java.util.UUID.randomUUID().toString()
        val owner = LumoConversation(app, null, null, homeChat = true, historyId = id)
        try {
            val first = requireNotNull(owner.browserSessionId())
            BrowserPrivacy.closeChatSession(first)
            val replacement = requireNotNull(owner.browserSessionId())
            assertNotEquals(first, replacement); assertTrue(BrowserPrivacy.isSessionActive(replacement))
            ChatHistoryStore.delete(app, id)
            assertFalse(BrowserPrivacy.isSessionActive(replacement))
            assertTrue(runCatching { owner.browserSessionId() }.exceptionOrNull() is java.io.IOException)
        } finally { owner.close() }
    }

    @Test fun historyOffRetirementClearsOnlyUnsavedOwnerProfileAndKeepsSavedChatProfile() = runMainTest {
        val savedId = java.util.UUID.randomUUID().toString()
        val unsavedId = java.util.UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        ChatHistoryStore.save(app, StoredLumoChat(savedId, "Saved", now, now, listOf(LumoMessage("user", "Saved question"))))
        ChatHistoryStore.setSavingEnabled(app, false)
        val saved = LumoConversation(app, null, null, homeChat = true, historyId = savedId)
        val unsaved = LumoConversation(app, null, null, homeChat = true, historyId = unsavedId)
        try {
            saved.browserSessionId(); unsaved.browserSessionId()
            saved.close(); unsaved.close()
            val tombstones = app.getSharedPreferences("circle_custom", 0).getStringSet("browser_deleted_chat_profiles", emptySet()).orEmpty()
            assertTrue(tombstones.contains(BrowserProfileIdentity.ordinary(ChatBrowserIdentity.key(WorkspaceId.DEFAULT, unsavedId))))
            assertFalse(tombstones.contains(BrowserProfileIdentity.ordinary(ChatBrowserIdentity.key(WorkspaceId.DEFAULT, savedId))))
            assertNotNull(ChatHistoryStore.loadForMaintenance(app, savedId))
        } finally { saved.close(); unsaved.close(); ChatHistoryStore.delete(app, savedId) }
    }

}
