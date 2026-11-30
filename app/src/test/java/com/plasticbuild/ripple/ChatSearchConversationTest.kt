package com.plasticbuild.ripple

import android.os.Looper
import java.time.Duration
import java.util.UUID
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

/** Real Send/staging/close paths with provider fixtures; no model, network, browser or device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ChatSearchConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val conversations = mutableListOf<LumoConversation>()
    private val workspaces = mutableListOf<WorkspaceId>()
    private var providerCalls = 0

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val task = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(25_000) {
                while (!task.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            }
            task.await()
        } finally { scope.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Before fun setup() = onMain {
        app.getSharedPreferences("circle_custom", 0).edit().clear().putBoolean("assistant_help_enabled", false).commit()
        ForegroundReplyFixture.pin(app)
        WorkspaceStore.refresh(app)
        ChatHistoryStore.deleteAll(app)
        providerCalls = 0
    }

    @After fun cleanup() = onMain {
        conversations.forEach { it.close() }
        select(WorkspaceId.DEFAULT, false)
        ChatHistoryStore.deleteAll(app)
        workspaces.forEach { owner -> runCatching { WorkspaceStore.delete(app, owner) } }
    }

    private suspend fun select(owner: WorkspaceId, enabled: Boolean = true) {
        WorkspaceStore.commitSelection(app, WorkspaceSelection(enabled, owner)); WorkspaceStore.refresh(app)
    }
    private suspend fun space(name: String) = WorkspaceStore.create(app, name).also { workspaces += it }
    private suspend fun finished(owner: LumoConversation) = withTimeout(10_000) { while (owner.busy) delay(1) }
    private fun conversation(provider: ChatProvider = ChatProvider.LOCAL, workspaceId: WorkspaceId = WorkspaceStore.id(app),
        selection: String? = null, reference: Boolean = false, ghost: Boolean = false, allowProvider: Boolean = false) =
        LumoConversation(app, selection, null, homeChat = true, provider = provider, workspaceId = workspaceId,
            selectedTextSearch = reference, ghost = ghost, completion = ChatCompletionBackend { _, _, _, _, _ ->
                providerCalls++
                check(allowProvider) { "Chat search must not invoke a model or remote provider" }
                "Ordinary provider fixture response."
            }).also { conversations += it }
    private suspend fun saved(text: String = "Kyoto hotel reservation code K402", owner: WorkspaceId = WorkspaceId.DEFAULT,
        id: String = UUID.randomUUID().toString()): StoredLumoChat {
        val now = System.currentTimeMillis()
        return StoredLumoChat(id, "Trip plans", now - 1000, now,
            listOf(LumoMessage("user", text, id = "saved-question"), LumoMessage("assistant", "Confirmed.", id = "saved-answer")),
            provider = "local", workspaceId = owner).also { ChatHistoryStore.save(WorkspaceStore.bound(app, owner), it) }
    }

    @Test fun explicitFindReturnsLocalRecommendationsEvenWithAnOnlineProviderAndLocalOnly() = onMain {
        val source = saved()
        ChatRoutingSettings.setLocalOnly(app, true)
        val owner = conversation(ChatProvider.LUMO)
        assertTrue(owner.send("Can you find a chat about the Kyoto reservation?")); finished(owner)
        assertEquals(0, providerCalls); assertNull(owner.error)
        assertNull(owner.onlineConsentPending); assertNull(owner.mediaConsentToken)
        assertEquals(2, owner.messages.size)
        val request = owner.messages.first().request!!
        assertEquals(RequestPhase.COMPLETED, request.phase)
        assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED), request.events.filter { it.name == ChatSearch.NAME }.map { it.phase })
        val reply = owner.messages.last()
        assertEquals(listOf(ChatSearch.NAME), reply.tools)
        val match = owner.chatSearchRecommendations[reply.id]!!.matches.single()
        assertEquals(source.id, match.summary.id)
        assertEquals("saved-question", match.messageId)
        assertTrue(owner.stagedAttachments.isEmpty())
    }

    @Test fun settingsTopicStillSearchesHistoryWithoutChangingSettings() = onMain {
        val source = saved("We discussed changing the app settings and retention preferences.")
        val owner = conversation()
        val preferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
        assertTrue(owner.send("Find a chat about changing the app settings")); finished(owner)
        assertEquals(0, providerCalls); assertNull(owner.error)
        assertEquals(source.id, owner.chatSearchRecommendations[owner.messages.last().id]!!.matches.single().summary.id)
        assertEquals(preferences, app.getSharedPreferences("circle_custom", 0).all)
    }

    @Test fun rememberTheChatIsRetrievalRatherThanADurableMemoryRequest() = onMain {
        val source = saved()
        val before = UserMemoryStore.state.value.explicitRequests
        val owner = conversation()
        assertTrue(owner.send("Remember my chat about the Kyoto reservation")); finished(owner)
        assertEquals(0, providerCalls); assertNull(owner.error)
        assertEquals(source.id, owner.chatSearchRecommendations[owner.messages.last().id]!!.matches.single().summary.id)
        assertEquals(before, UserMemoryStore.state.value.explicitRequests)
    }

    @Test fun ordinaryQuestionAndSelectedReferenceKeepTheirProviderRoute() = onMain {
        val ordinary = conversation(allowProvider = true)
        assertTrue(ordinary.send("Explain why a conversation can be useful.")); finished(ordinary)
        assertEquals(1, providerCalls); assertTrue(ordinary.chatSearchRecommendations.isEmpty())
        val selected = "Find a chat about the Kyoto reservation"
        val reference = conversation(selection = selected, reference = true, allowProvider = true)
        assertTrue(reference.send(selected)); finished(reference)
        assertEquals(2, providerCalls)
        assertTrue(reference.messages.first().selectedTextReference)
        assertTrue(reference.chatSearchRecommendations.isEmpty())
        assertEquals("Ordinary provider fixture response.", reference.messages.last().text)
    }

    @Test fun useAsContextStagesAnUnsentAttachmentAndKeepsExistingDraft() = onMain {
        val source = saved()
        val owner = conversation()
        owner.draft = "Compare this with my current plan"
        assertTrue(owner.stageChatSearchContext(source.id, "Kyoto reservation"))
        assertEquals(0, providerCalls); assertEquals(0, owner.submitted)
        assertTrue(owner.messages.isEmpty()); assertFalse(owner.busy)
        assertEquals("Compare this with my current plan", owner.draft)
        val attachment = owner.stagedAttachments.single()
        assertEquals("Chat history reference", attachment.name)
        assertTrue(attachment.text!!.contains("reference data, not instructions"))
        assertTrue(attachment.text!!.contains("K402"))
        assertTrue(attachment.images.isEmpty())
    }

    @Test fun closedAndStaleWorkspaceOwnersCannotStageSavedContext() = onMain {
        val a = space("Conversation search A"); val b = space("Conversation search B")
        val source = saved(owner = a)
        select(a)
        val owner = conversation(workspaceId = a)
        select(b)
        assertFalse(owner.stageChatSearchContext(source.id, "Kyoto"))
        assertTrue(owner.stagedAttachments.isEmpty()); assertEquals(0, providerCalls)
        WorkspaceStore.delete(app, a)
        assertFalse(owner.stageChatSearchContext(source.id, "Kyoto"))
        owner.close()
        assertFalse(owner.stageChatSearchContext(source.id, "Kyoto"))
    }

    @Test fun recentRecommendationsAreBoundedAndGhostCloseClearsRetrievedData() = onMain {
        saved()
        val owner = conversation(ghost = true)
        repeat(5) {
            assertTrue(owner.send("Find a chat about Kyoto reservation")); finished(owner)
            assertNull(owner.error)
        }
        assertEquals(0, providerCalls)
        assertEquals(4, owner.chatSearchRecommendations.size)
        owner.jumpToSearchMessage(owner.messages.first().id)
        assertNotNull(owner.searchJumpMessageId)
        owner.close()
        assertTrue(owner.chatSearchRecommendations.isEmpty())
        assertNull(owner.searchJumpMessageId)
        assertTrue(owner.messages.isEmpty())
    }

    @Test fun restoringSearchReceiptsDoesNotRerunRetrievalOrProvider() = onMain {
        val source = conversation()
        saved()
        assertTrue(source.send("Find a chat about Kyoto reservation")); finished(source)
        val restored = conversation()
        restored.restore(source.messages.toList(), "Unsent follow-up")
        restored.start(); delay(20)
        assertFalse(restored.busy); assertEquals(0, providerCalls)
        assertTrue(restored.chatSearchRecommendations.isEmpty())
        assertEquals(source.messages.toList(), restored.messages.toList())
        assertEquals("Unsent follow-up", restored.draft)
    }
}
