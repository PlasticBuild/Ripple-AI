package com.plasticbuild.ripple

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
import java.time.Duration
import java.util.Locale

/** Prompt-size selection only. No WebView, network, tool execution or proposal parsing change. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BraveWebsiteToolCatalogSelectionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val all = setOf(BraveToolName.PDF, BraveToolName.TEXT, BraveToolName.FILE, BraveToolName.IMAGE)
    private val ordinary = "Summarize our shelf plan in two sentences."
    private fun detail(query: String, history: List<BraveVisibleMessage> = emptyList(), attachments: Boolean? = false) =
        BraveWebsiteToolCatalog.needsDetail(query, history, attachments)
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun ordinaryTextWithKnownNoAttachmentsUsesOnlyTheValidationRules() {
        assertFalse(detail(ordinary))
        val compact = BraveWebsiteToolCatalog.select(app, all, ordinary, emptyList(), false)
        assertEquals(BraveWebsiteToolCatalog.VALIDATION, compact)
        val full = BraveWebsiteToolCatalog.select(app, all, ordinary, emptyList(), null)
        assertEquals(BraveWebsiteToolCatalog.describe(app, all), full)
        assertTrue(full.endsWith(BraveWebsiteToolCatalog.VALIDATION))
        assertTrue(compact.length < full.length)
    }

    @Test fun compactPromptKeepsEnabledNamesExactProposalShapeAndValidation() {
        val prompt = BraveWebsiteContract.prompt(ordinary, emptyList(), false, false, BraveWebsitePurpose.ANSWER,
            "Answer helpfully.", all, BraveWebsiteToolCatalog.VALIDATION)
        assertTrue(prompt.contains("Enabled local tool names: " + all.joinToString { it.key } + "."))
        assertTrue(prompt.contains("return ONLY {\"ripple_tool\":{\"name\":\"one enabled name\",\"arguments\":{\"request\":\"one exact operation for the user to review\"}}}."))
        assertTrue(prompt.contains(BraveWebsiteToolCatalog.VALIDATION))
        assertTrue(prompt.endsWith("Current user request:\n$ordinary"))
        for (detailMarker in listOf("Text commands use exactly:", "Document operation IDs:", "File byte commands:", "Image operations:"))
            assertFalse(detailMarker, prompt.contains(detailMarker))
        // Proposal parsing and its strict schema are untouched by catalog choice.
        assertEquals(BraveToolRequest(BraveToolName.TEXT, "local tool uppercase {\"input\":\"a\",\"options\":{}}"),
            BraveWebsiteToolRequests.parse("{\"ripple_tool\":{\"name\":\"text\",\"arguments\":{\"request\":\"local tool uppercase {\\\"input\\\":\\\"a\\\",\\\"options\\\":{}}\"}}}"))
    }

    @Test fun unknownOrPresentAttachmentsAlwaysKeepTheFullCatalog() {
        assertTrue(detail(ordinary, attachments = null))
        assertTrue(detail(ordinary, attachments = true))
        assertTrue(detail(ordinary, listOf(BraveVisibleMessage("user", "Earlier question", true)), false))
    }

    @Test fun currentToolIntentKeepsTheFullCatalog() {
        listOf("Rotate this image 90 degrees.", "Extract text from this PDF.", "base64 encode this file",
            "Convert this document to text.", "Please sort lines of this list.", "uppercase this sentence",
            "What tools do you have?", "Search for the latest train times.", "Make a QR code for my site.",
            "Use a local tool for this.", "Hash this text with SHA-256.", "Split this binary file into 3 parts.").forEach {
            assertTrue(it, detail(it))
        }
    }

    @Test fun everyCatalogOperationNameIsRecognizedWithoutAWordList() {
        AssistantLocalUtilities.Operation.entries.forEach { op ->
            assertTrue(op.id, detail("Run ${op.id} on my text"))
            assertTrue(op.id, detail("Please ${op.id.replace('-', ' ')} now"))
        }
        AssistantImageUtilities.Operation.entries.forEach { op ->
            assertTrue(op.name, detail("Apply ${op.name.lowercase(Locale.ROOT).replace('_', ' ')} to it"))
        }
        AssistantFileUtilities.Operation.entries.forEach { op ->
            assertTrue(op.name, detail("Do ${op.name.lowercase(Locale.ROOT).replace('_', ' ')} please"))
        }
    }

    @Test fun followUpsToEarlierToolRequestsOrProposalsKeepTheFullCatalog() {
        val referential = "Do the same again, but 180 this time."
        assertFalse(detail(referential))
        assertTrue(detail(referential, listOf(BraveVisibleMessage("user", "Rotate this image 90 degrees."),
            BraveVisibleMessage("assistant", "Done."))))
        assertTrue(detail(referential, listOf(BraveVisibleMessage("user", "Help me with this."),
            BraveVisibleMessage("assistant", "Brave AI proposed a text operation. Review it below; nothing has run."))))
        assertTrue(detail(referential, listOf(BraveVisibleMessage("assistant", "{\"ripple_tool\":{\"name\":\"pdf\"}}"))))
    }

    @Test fun ordinaryAssistantWordsAndCitationsDoNotForceDetail() {
        val history = listOf(BraveVisibleMessage("user", "Explain why leaves change colour in autumn."),
            BraveVisibleMessage("assistant", "Pigments break down; images and search results vary, and files exist in archives.\n\nSources from Brave AI:\n[Example](<https://example.org/leaves>)"))
        assertFalse(detail("Which tree changes first?", history))
    }

    @Test fun brokerSelectsCompactOnlyForAKnownAttachmentFreeOrdinaryTurnAndPreviewMatchesTheSentPrompt() = onMain {
        val broker = BraveWebsiteBroker(app, ghost = false) { true }
        suspend fun captured(element: BraveWebsiteTurnAttachments?): BraveWebsiteBroker.Request {
            val context = if (element == null) broker.requests else broker.requests + element
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { withContext(context) { BraveWebsiteRequests.request(ordinary, emptyList(), BraveWebsitePurpose.ANSWER) } }
            }
            withTimeout(5_000) { while (broker.pending == null) delay(1) }
            val pending = requireNotNull(broker.pending)
            broker.approve(pending, false)
            assertEquals(broker.preview(pending, false), pending.prompt)
            assertTrue(requireNotNull(pending.prompt).contains(pending.toolCatalog))
            broker.accept(pending, BraveWebsiteReply("Synthetic answer", emptyList()))
            result.await().getOrThrow()
            return pending
        }
        val tools = broker.availableTools()
        assertEquals(BraveWebsiteToolCatalog.describe(app, tools), captured(null).toolCatalog)
        assertEquals(BraveWebsiteToolCatalog.describe(app, tools), captured(BraveWebsiteTurnAttachments(true)).toolCatalog)
        assertEquals(BraveWebsiteToolCatalog.VALIDATION, captured(BraveWebsiteTurnAttachments(false)).toolCatalog)
        broker.clearTransient()
    }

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
}
