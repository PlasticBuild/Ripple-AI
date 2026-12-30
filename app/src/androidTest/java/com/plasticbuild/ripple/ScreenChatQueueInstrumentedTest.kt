package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.data.SearchEngine
import com.plasticbuild.ripple.ui.CaptureGhostKeyboardTestActivity
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real CTS picker/composer and queue ownership; only the per-chat provider response is synthetic. */
@RunWith(AndroidJUnit4::class)
class ScreenChatQueueInstrumentedTest {
    // This existing debug-only host has production CTS theme/adjustNothing before attachment.
    @get:Rule val compose = createAndroidComposeRule<CaptureGhostKeyboardTestActivity>()
    private val prefix = "screen-queue-${UUID.randomUUID()}-"
    private val selected = "Synthetic selected reference: water evaporates and forms clouds."
    private val first = "Explain the selected process in one short sentence."
    private val second = "Give one plain example of that same process."
    private val names = Collections.synchronizedSet(linkedSetOf<String>())
    private lateinit var app: Context
    private lateinit var directory: File
    private val visible = mutableStateOf(true)
    private val saved = CopyOnWriteArrayList<StoredLumoChat>()
    private var previousSave: (suspend (Context, StoredLumoChat) -> Unit)? = null
    private val completionField = LumoConversation::class.java.getDeclaredField("completion").apply { isAccessible = true }
    private val sessionsField = LumoSupport::class.java.getDeclaredField("sessions").apply { isAccessible = true }
    private data class Call(val history: List<LumoMessage>, val answer: CompletableDeferred<String> = CompletableDeferred())
    private val calls = CopyOnWriteArrayList<Call>()
    private val active = AtomicInteger()
    private val backend = ChatCompletionBackend { _, history, _, _, update ->
        val call = Call(history.toList())
        calls += call
        active.incrementAndGet()
        try {
            update("Synthetic streamed response is being held.")
            withTimeout(30_000) { call.answer.await() }
        } finally { active.decrementAndGet() }
    }

    @Before fun prepare() {
        val host = compose.activity
        directory = File(host.cacheDir, prefix)
        app = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                names += name
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        assertTrue(app.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean("chat_history_saving", true)
            .putBoolean(BackgroundResponseSettings.KEY, false)
            .putBoolean("prepare_other_search_engines", false)
            .putBoolean("engine_enabled_Lumo", true)
            .putBoolean("engine_enabled_Ask Brave", true)
            .putBoolean("engine_enabled_Local AI", false)
            .putBoolean("engine_enabled_Google", false)
            .putBoolean("engine_enabled_TinEye", false).commit())
        GhostPreferences.setKeepOn(app, false)
        assertSharedImageHostingAbsent()
        onMain {
            LumoSupport.endSession()
            val delegate = LumoSupport.saveChat
            previousSave = delegate
            LumoSupport.saveChat = { context, record ->
                // Use the real namespaced disk save; observe only successfully saved synthetic records.
                delegate(context, record)
                saved += record
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides app,
                LocalActivityResultRegistryOwner provides host,
                LocalOnBackPressedDispatcherOwner provides host,
                LocalInterfaceAnimations provides false) {
                MaterialTheme {
                    if (visible.value) RippleCaptureScreen(null, onClose = {}, searchModeOverride = false,
                        initialText = selected, initialTextEngine = "Lumo")
                }
            }
        }
        input().assertIsDisplayed()
        await { sessions().values.singleOrNull { it.provider == ChatProvider.LUMO }?.draft == selected }
        editable(selected)
        onMain {
            val source = source()
            assertEquals(ChatProvider.LUMO, source.provider)
            assertTrue(source.messages.isEmpty()); assertFalse(source.busy)
            assertNull(source.screenSeedMessageId)
            completionField.set(source, backend)
        }
        assertEquals(0, calls.size)
        assertNoWebViews()
    }

    @After fun cleanup() {
        var archived = false
        try {
            calls.forEach { it.answer.cancel() }
            onMain { visible.value = false }
            compose.waitForIdle()
            onMain { LumoSupport.endSession() }
            runBlocking { withTimeout(5000) { LumoSupport.awaitRetiredSearchArchives() } }
            compose.waitUntil(5000) { active.get() == 0 }
            archived = true
            assertEquals("Synthetic provider jobs must retire", 0, active.get())
            assertSharedImageHostingAbsent()
        } finally {
            onMain { previousSave?.let { LumoSupport.saveChat = it } }

            if (archived) {
                synchronized(names) { names.toList() }.forEach { compose.activity.deleteSharedPreferences(prefix + it) }
                directory.deleteRecursively()
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun sessions(): Map<String, LumoConversation> = sessionsField.get(null) as Map<String, LumoConversation>
    private fun source(): LumoConversation = sessions().values.single { it.provider == ChatProvider.LUMO }
    private fun input() = compose.onNodeWithTag("chat-composer-input")
    private fun <T> onMain(block: () -> T): T {
        val value = AtomicReference<T>()
        compose.runOnUiThread { value.set(block()) }
        return value.get()
    }
    private fun await(block: () -> Boolean) = compose.waitUntil(10_000) { onMain(block) }
    private fun editable(expected: String) = input().assert(SemanticsMatcher("Exact editable draft characters") {
        it.config.getOrNull(SemanticsProperties.EditableText)?.text == expected
    })
    private fun chooseAgent(name: String) {
        compose.onAllNodesWithTag("screen-search-agent-selector").onFirst().assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithTag("screen-search-agent-$name").assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitForIdle()
    }
    private fun openSeed(automaticDrain: Boolean = true): LumoConversation {
        onMain {
            assertTrue(app.getSharedPreferences("circle_custom", 0).edit()
                .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, !automaticDrain).commit())
        }
        compose.onNodeWithContentDescription("Send message").assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        await { calls.size == 1 && source().busy && source().streaming.isNotBlank() }
        return onMain {
            source().also { chat ->
                val seed = chat.messages.single { it.role == "user" }
                assertTrue(seed.selectedTextReference)
                assertEquals(selected, seed.displayText)
                assertEquals("The real initial Send must commit the original screen seed", seed.id, chat.screenSeedMessageId)
                assertFalse(chat.hasScreenFollowupIntent())
                assertEquals(seed.id, calls.single().history.single { it.role == "user" }.id)
                assertEquals(SelectedTextSearch.task(selected), calls.single().history.single { it.role == "user" }.text)
            }
        }
    }
    private fun acceptTwo(chat: LumoConversation): List<QueuedChatMessage> {
        val observations = JSONArray()
        val evidence = File(compose.activity.applicationContext.filesDir, "validation").apply { mkdirs() }
            .resolve("ripple-screen-queue-acceptance-$prefix.json")
        fun record(stage: String, index: Int, failure: Throwable? = null) {
            val sample = onMain {
                val target = sessions().entries.singleOrNull { it.value === chat }?.key
                val retained = target?.let { ChatAttachmentOperations.state.value[it] }
                JSONObject().put("stage", stage).put("queuePartIndex", index).put("uptimeMs", SystemClock.uptimeMillis())
                    .put("provider", chat.provider.key).put("localOnly", ChatRoutingSettings.localOnly(app))
                    .put("sourceStillRegistered", target != null).put("draft", chat.draft.take(1000))
                    .put("busy", chat.busy).put("calls", calls.size).put("active", active.get())
                    .put("queuedCount", chat.queuedMessages.size).put("queueHeld", chat.queueHeld)
                    .put("queueDispatchPending", chat.queueDispatchPending)
                    .put("queuedEdit", chat.queuedMessageEditId ?: JSONObject.NULL)
                    .put("stagedAttachmentCount", chat.stagedAttachments.size)
                    .put("retainedAttachmentBusy", retained?.busy ?: false)
                    .put("retainedAttachmentError", retained?.error?.take(600) ?: JSONObject.NULL)
                    .put("submittedUserCount", chat.messages.count { it.role == "user" })
                    .put("lastSubmittedText", chat.messages.lastOrNull { it.role == "user" }?.text?.take(1000) ?: JSONObject.NULL)
                    .put("screenSeedCommitted", chat.screenSeedMessageId != null)
                    .put("queueNotice", chat.queueNotice?.take(600) ?: JSONObject.NULL)
                    .put("error", chat.error?.take(600) ?: JSONObject.NULL)
                    .put("retry", chat.retryNotice?.take(600) ?: JSONObject.NULL)
            }
            val nodes = JSONArray()
            compose.onAllNodes(hasContentDescription("Queue message") or hasTestTag("chat-composer-input"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false).take(8).forEach { node ->
                    nodes.put(JSONObject().put("tag", node.config.getOrNull(SemanticsProperties.TestTag) ?: JSONObject.NULL)
                        .put("boundsInRoot", node.boundsInRoot.toString())
                        .put("disabled", node.config.getOrNull(SemanticsProperties.Disabled) != null)
                        .put("editableText", node.config.getOrNull(SemanticsProperties.EditableText)?.text?.take(1000) ?: JSONObject.NULL))
                }
            sample.put("nodes", nodes)
            failure?.let {
                sample.put("failureClass", it.javaClass.name).put("failureMessage", it.message.orEmpty().take(600))
                runCatching { sample.put("failureSemantics", compose.onRoot(useUnmergedTree = true).printToString(maxDepth = 8).take(16000)) }
                    .onFailure { error -> sample.put("semanticsError", error.javaClass.name) }
            }
            observations.put(sample)
            evidence.writeText(JSONObject().put("schema", 1).put("syntheticFixtureOnly", true)
                .put("waitLimitMillis", 10000).put("clicksAndAssertionsUnchanged", true)
                .put("observations", observations).toString(2))
        }
        for ((index, text) in listOf(first, second).withIndex()) {
            var stage = "replace-draft"
            try {
                input().assertIsDisplayed().performTextReplacement(text)
                stage = "touch-queue"
                record("before-touch", index)
                compose.onNodeWithContentDescription("Queue message").assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
                stage = "wait-acceptance"
                record("after-touch", index)
                await { chat.queuedMessages.size == index + 1 }
                record("accepted", index)
                stage = "draft-cleared-assertion"
                editable("")
            } catch (failure: Throwable) {
                runCatching { record(stage, index, failure) }.onFailure { failure.addSuppressed(it) }
                throw failure
            }
        }
        return onMain {
            chat.queuedMessages.toList().also { parts ->
                assertEquals(listOf(first, second), parts.map { it.text })
                assertEquals(2, parts.map { it.id }.toSet().size)
                parts.forEach { assertEquals(it.id, UUID.fromString(it.id).toString()) }
                assertTrue(chat.hasScreenFollowupIntent())
                assertEquals(1, chat.messages.count { it.role == "user" })
            }
        }
    }
    private fun noEarlyDispatch(chat: LumoConversation, parts: List<QueuedChatMessage>, held: Boolean = false) {
        repeat(6) {
            compose.waitForIdle(); SystemClock.sleep(50)
            assertEquals("A queued follow-up cannot dispatch early", 1, calls.size)
            onMain { assertEquals(parts, chat.queuedMessages.toList()); if (held) assertTrue(chat.queueHeld) }
        }
    }
    private fun finish(index: Int) {
        assertTrue(calls[index].answer.complete("Synthetic completed response ${index + 1}."))
    }
    private fun assertOneGroupedDrain(chat: LumoConversation, parts: List<QueuedChatMessage>) {
        await { calls.size == 2 && chat.busy && chat.queuedMessages.isEmpty() }
        onMain {
            val users = chat.messages.filter { it.role == "user" }
            assertEquals(2, users.size)
            assertEquals(chat.screenSeedMessageId, users.first().id)
            assertTrue(users.first().selectedTextReference)
            val accepted = users.last()
            assertEquals(first + "\n\n" + second, accepted.text)
            assertEquals(parts.last().id, accepted.id)
            assertEquals(parts, accepted.queuedParts)
            assertTrue(ChatQueue.valid(accepted))
            assertEquals(parts, calls[1].history.last { it.role == "user" }.queuedParts)
            assertEquals(parts.map { it.id }, chat.visibleRows.mapNotNull { it.partId })
            assertEquals(1, calls[1].history.count { it.selectedTextReference })
            assertTrue(calls[1].history.all { it.attachments.isEmpty() })
        }
        finish(1)
        await { !chat.busy && active.get() == 0 }
        repeat(6) { compose.waitForIdle(); SystemClock.sleep(50); assertEquals(2, calls.size) }
        onMain { assertEquals(2, chat.messages.count { it.role == "assistant" }); assertNull(chat.error) }
    }
    private fun assertNoWebViews() = onMain {
        fun count(view: View): Int = (if (view is WebView) 1 else 0) +
            if (view is ViewGroup) (0 until view.childCount).sumOf { count(view.getChildAt(it)) } else 0
        assertEquals(0, count(compose.activity.window.decorView))
    }

    @Test fun eightMessagesStayReviewableAndDoNotSendWhilePaused() {
        val chat = openSeed()
        onMain { repeat(8) { index -> assertTrue(chat.queueMessage("Question " + (index + 1))) } }
        input().performTextReplacement("Separate draft")
        compose.onNodeWithTag("chat-review-queue").assertIsDisplayed().performClick()
        compose.onNodeWithText("Queued messages (8)").assertIsDisplayed()
        compose.onNodeWithText("Question 8").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove queued message 8").performScrollTo().performClick()
        compose.onNodeWithText("Queued messages (7)").assertIsDisplayed()
        finish(0)
        await { !chat.busy }
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithTag("chat-send-queued").assertIsDisplayed()
        onMain {
            assertTrue(chat.queueHeld)
            assertEquals(7,chat.queuedMessages.size)
            assertEquals(1,calls.size)
        }
        editable("Separate draft")
    }

    @Test fun oversizedPasteKeepsEditorAndQueueOnlySendsTheAcceptedParts() {
        val chat = openSeed()
        val parts = acceptTwo(chat)
        val unsent = "This is an unfinished private draft."
        input().performTextReplacement(unsent)
        editable(unsent)
        input().performTextReplacement("q".repeat(16_001))
        editable(unsent)
        onMain { assertEquals(parts, chat.queuedMessages.toList()) }
        onMain { chat.stop() }
        await { !chat.busy && chat.queueHeld }
        compose.onNodeWithTag("chat-send-queued").assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        await { calls.size == 2 }
        editable(unsent)
        onMain {
            assertTrue(chat.queuedMessages.isEmpty())
            assertEquals(first + "\n\n" + second, calls.last().history.last { it.role == "user" }.text)
            assertFalse(calls.last().history.any { unsent in it.text })
        }
        finish(1)
        await { !chat.busy }
        editable(unsent)
        assertNoWebViews()
    }

    @Test fun selectedTextStreamingComposerQueuesTwoPartsAndDrainsOneOrderedTurnOnce() {
        val chat = openSeed()
        val parts = acceptTwo(chat)
        noEarlyDispatch(chat, parts)
        finish(0)
        assertOneGroupedDrain(chat, parts)
        assertNoWebViews()
    }

    @Test fun agentChoiceHoldsAcceptedQueueAcrossCompletionUntilCancelResumesOnce() {
        val chat = openSeed()
        val parts = acceptTwo(chat)
        chooseAgent(SearchEngine.AskBrave.name)
        compose.onNodeWithText("Switch to ${SearchEngine.AskBrave.getDisplayName(app)}?").assertIsDisplayed()
        onMain { assertTrue(chat.queueHeld) }
        finish(0)
        await { !chat.busy && chat.completedReplyId != null }
        noEarlyDispatch(chat, parts, held = true)
        compose.onNodeWithText("Switch to ${SearchEngine.AskBrave.getDisplayName(app)}?").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close switch assistant dialog").assertIsDisplayed().performTouchInput { click() }
        assertOneGroupedDrain(chat, parts)
        assertNoWebViews()
    }

    @Test fun newChatOpensOnlyOriginalSelectionAndKeepsAcceptedQueueRecoverableInSource() {
        // Local only prevents the fresh Brave destination from automatically starting a provider.
        val chat = openSeed(automaticDrain = false)
        val sourceUrl = onMain { sessions().entries.single { it.value === chat }.key }
        val parts = acceptTwo(chat)
        chooseAgent(SearchEngine.AskBrave.name)
        compose.onNodeWithText("Switch to ${SearchEngine.AskBrave.getDisplayName(app)}?").assertIsDisplayed()
        compose.onNodeWithText("New chat", useUnmergedTree = true).assertIsDisplayed().performClick()
        await { sessions().values.any { it.provider == ChatProvider.BRAVE } && !chat.busy }
        editable(selected)
        onMain {
            assertSame(chat, LumoSupport.conversation(sourceUrl))
            assertTrue(chat.queueHeld); assertEquals(parts, chat.queuedMessages.toList())
            val target = sessions().values.single { it.provider == ChatProvider.BRAVE }
            assertEquals(selected, target.draft); assertTrue(target.messages.isEmpty())
            assertTrue(target.queuedMessages.isEmpty()); assertFalse(target.busy)
            val pending = chat.archiveHistoryMessages().last { it.role == "user" }
            assertEquals(parts, pending.queuedParts); assertEquals(parts.last().id, pending.id)
            assertEquals(RequestPhase.INTERRUPTED, pending.request?.phase)
        }
        await { saved.any { record -> record.messages.lastOrNull { it.role == "user" }?.let {
            it.queuedParts == parts && it.id == parts.last().id && it.request?.phase == RequestPhase.INTERRUPTED
        } == true } }
        assertEquals(1, calls.size)
        assertNoWebViews()
    }

    @Test fun initialSeedAndTypingWithoutQueueAcceptanceRemainFreelySwitchable() {
        val chat = openSeed(automaticDrain = false)
        chooseAgent(SearchEngine.AskBrave.name)
        compose.onNodeWithText("Switch to ${SearchEngine.AskBrave.getDisplayName(app)}?").assertDoesNotExist()
        editable(selected)
        chooseAgent("Lumo")
        val unaccepted = "Synthetic typing alone must not become accepted follow-up intent."
        input().performTextReplacement(unaccepted)
        onMain {
            assertEquals(unaccepted, chat.draft); assertTrue(chat.queuedMessages.isEmpty())
            assertFalse(chat.hasScreenFollowupIntent())
        }
        chooseAgent(SearchEngine.AskBrave.name)
        compose.onNodeWithText("Switch to ${SearchEngine.AskBrave.getDisplayName(app)}?").assertDoesNotExist()
        editable(selected)
        onMain {
            assertEquals(unaccepted, chat.draft); assertTrue(chat.queuedMessages.isEmpty())
            assertFalse(chat.hasScreenFollowupIntent())
        }
        assertEquals(1, calls.size)
        assertNoWebViews()
    }
}
