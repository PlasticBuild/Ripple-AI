package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.time.Duration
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real appearance Send/approval/publication routes; search and model work use explicit fixtures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class VisualAppearanceConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val conversations = mutableListOf<LumoConversation>()
    private val workspaces = mutableListOf<WorkspaceId>()
    private var providerCalls = 0
    private var lookupCalls = 0
    private val queries = mutableListOf<String>()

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
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        WorkspaceStore.commitSelection(app, WorkspaceSelection(false, WorkspaceId.DEFAULT)); WorkspaceStore.refresh(app)
        ChatHistoryStore.deleteAll(app)
        ChatRoutingSettings.setLocalOnly(app, false)
        AssistantHelpSettings.setOnlineEnabled(app, false)
        AssistantHelpSettings.setLocalEnabled(app, false)
        EngineSupport.setEnabled(app, "Google", true)
        VisualAppearanceLookup.SOURCES.forEach { OnlineSourceSettings.setEnabled(app, it, true) }
        providerCalls = 0; lookupCalls = 0; queries.clear()
    }
    @After fun cleanup() = onMain {
        conversations.forEach { owner -> owner.messages.flatMap { it.attachments }.forEach(LumoAttachment::discard); owner.close() }
        WorkspaceStore.commitSelection(app, WorkspaceSelection(false, WorkspaceId.DEFAULT)); WorkspaceStore.refresh(app)
        ChatHistoryStore.deleteAll(app)
        workspaces.forEach { runCatching { WorkspaceStore.delete(app, it) } }
    }
    private fun jpeg(color: Int = Color.BLUE): String {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            return ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
                Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
            }
        } finally { bitmap.recycle() }
    }
    private suspend fun report(query: String): VisualAppearanceLookup.Report {
        val ghost = GhostOnlinePolicy.active(); val photo = jpeg()
        return VisualAppearanceLookup.Report(query, ImageSearchSettings.sources(app).map { source ->
            val blocked = ghost && !GhostOnlinePolicy.allowsSource(source)
            VisualAppearanceLookup.SourceResult(source,
                VisualAppearanceLookup.resultsUrl(source, query),
                title = if (blocked) "" else "Public reference photo", pageUrl = if (blocked) null else "https://example.test/reference",
                imageUrl = if (blocked) null else "https://images.example.test/reference.jpg", jpeg = if (blocked) null else photo,
                detail = if (blocked) "Unavailable in Ghost chats" else "Public preview fixture", checked = !blocked)
        })
    }
    private fun conversation(provider: ChatProvider = ChatProvider.LOCAL, ghost: Boolean = false,
        selection: String? = null, reference: Boolean = false, allowProvider: Boolean = false,
        lookup: (suspend (Context, String) -> VisualAppearanceLookup.Report)? = null): LumoConversation =
        LumoConversation(app, selection, null, homeChat = true, provider = provider, ghost = ghost,
            workspaceId = WorkspaceId.DEFAULT, selectedTextSearch = reference,
            completion = ChatCompletionBackend { _, _, _, _, _ ->
                providerCalls++; check(allowProvider) { "Appearance lookup must not invoke a model or photo provider" }
                "Selected-reference explanation fixture."
            }, appearanceLookup = { context, query ->
                // This seam replaces prepare(), including its selected-source Ghost gate.
                if (GhostOnlinePolicy.active()) GhostOnlinePolicy.requireImageSearch(context, query, ImageSearchSettings.sources(context))
                lookupCalls++; queries += query
                lookup?.invoke(context, query) ?: report(query)
            }).also { conversations += it }
    private suspend fun finished(owner: LumoConversation) = withTimeout(10_000) { while (owner.busy) delay(1) }
    private suspend fun approval(owner: LumoConversation): Long = withTimeout(10_000) {
        while (owner.onlineConsentToken == null) { check(owner.busy) { owner.error ?: "Appearance lookup ended without its required Ghost approval" }; delay(1) }
        requireNotNull(owner.onlineConsentToken)
    }
    private fun cards(owner: LumoConversation) = owner.messages.flatMap { it.attachments }.filter(VisualAppearanceCard::isCard)
    private fun assertNoProviderOrMedia(owner: LumoConversation) {
        assertEquals(0, providerCalls); assertFalse(owner.mediaConsentPending); assertNull(owner.mediaConsentToken)
    }

    @Test fun localProviderUsesExplicitAppearanceSourcesWithOnlineHelpersDisabled() = onMain {
        val owner = conversation()
        assertTrue(owner.send("What does a kingfisher look like?")); finished(owner)
        assertNoProviderOrMedia(owner); assertNull(owner.error)
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
        assertEquals(listOf("a kingfisher"), queries); assertEquals(1, lookupCalls)
        val card = VisualAppearanceCard.read(cards(owner).single())!!
        assertEquals(VisualAppearanceLookup.SOURCES, card.panels.map { it.source })
        assertTrue(card.panels.all { it.ready && it.checked })
        assertEquals(listOf(VisualAppearanceLookup.NAME), owner.messages.last().tools)
        assertEquals(listOf(ToolPhase.STARTED, ToolPhase.SUCCEEDED),
            owner.messages.first().request!!.events.filter { it.name == VisualAppearanceLookup.NAME }.map { it.phase })
    }

    @Test fun earlierPrivatePhotoNeverEntersImageQueryOrOnlineMediaPreparation() = onMain {
        val personalPhoto = jpeg(Color.RED)
        val original = LumoAttachment("PRIVATE-NAME.jpg", images = listOf(LumoImage(personalPhoto)))
        val owner = conversation(provider = ChatProvider.LUMO)
        owner.restore(listOf(LumoMessage("user", "Private earlier photo", attachments = listOf(original)),
            LumoMessage("assistant", "Earlier reply.")), "")
        OnlineMediaSettings.setAskEveryTime(app, true)
        assertTrue(owner.send("Show me pictures of an axolotl")); finished(owner)
        assertNoProviderOrMedia(owner); assertNull(owner.error)
        assertEquals(listOf("an axolotl"), queries)
        assertSame(original, owner.messages.first().attachments.single())
        assertEquals(personalPhoto, original.images.single().jpeg)
        assertEquals(1, cards(owner).size)
        assertTrue(cards(owner).single().images.none { it.jpeg == personalPhoto })
    }

    @Test fun localOnlyBlocksAppearanceEvenForAnExplicitOnlineSend() = onMain {
        ChatRoutingSettings.setLocalOnly(app, true)
        val owner = conversation(provider = ChatProvider.LUMO)
        assertTrue(owner.send("What does a kingfisher look like?", explicitOnline = true)); finished(owner)
        assertNoProviderOrMedia(owner)
        assertEquals(0, lookupCalls)
        val blocked = VisualAppearanceCard.read(cards(owner).single())!!
        assertEquals(VisualAppearanceLookup.SOURCES, blocked.panels.map { it.source })
        assertTrue(blocked.panels.all { !it.ready && !it.checked && it.detail.contains("Local only") })
        assertNull(owner.onlineConsentPending); assertTrue(ChatRoutingSettings.localOnly(app))
    }

    @Test fun noEnabledImageSourcesStopsBeforeLookupOrHelperConsent() = onMain {
        // Explicit choices survive an unavailable/disabled companion. Test the
        // original four selected panels independently of the new default picker.
        ImageSearchSettings.setSources(app, VisualAppearanceLookup.SOURCES)
        VisualAppearanceLookup.SOURCES.forEach { OnlineSourceSettings.setEnabled(app, it, false) }
        val owner = conversation()
        assertTrue(owner.send("What does a kingfisher look like?")); finished(owner)
        assertNoProviderOrMedia(owner)
        assertEquals(0, lookupCalls)
        val blocked = VisualAppearanceCard.read(cards(owner).single())!!
        assertEquals(VisualAppearanceLookup.SOURCES, blocked.panels.map { it.source })
        assertTrue(blocked.panels.all { !it.ready && !it.checked && it.detail.contains("is disabled in Search & browser") })
        assertNull(owner.onlineConsentPending)
        VisualAppearanceLookup.SOURCES.forEach { assertFalse(OnlineSourceSettings.enabled(app, it)) }
    }

    @Test fun allDisabledDefaultImageSourcesDoNotInvokeLookupMediaOrHelperConsent() = onMain {
        assertFalse(app.getSharedPreferences("circle_custom", 0).contains(ImageSearchSettings.KEY))
        VisualAppearanceLookup.SOURCES.forEach { OnlineSourceSettings.setEnabled(app, it, false) }
        val expected = listOf(OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE)
        assertEquals(expected, ImageSearchSettings.sources(app))
        val owner = conversation()
        assertTrue(owner.send("What does a kingfisher look like?")); finished(owner)
        assertNoProviderOrMedia(owner)
        assertEquals(0, lookupCalls)
        val blocked = requireNotNull(VisualAppearanceCard.read(cards(owner).single()))
        assertEquals(expected, blocked.panels.map { it.source })
        assertTrue(blocked.panels.all { !it.ready && !it.checked && it.detail.contains("is disabled in Search & browser") })
        assertNull(owner.onlineConsentPending)
        assertFalse(app.getSharedPreferences("circle_custom", 0).contains(ImageSearchSettings.KEY))
        VisualAppearanceLookup.SOURCES.forEach { assertFalse(OnlineSourceSettings.enabled(app, it)) }
    }

    @Test fun aSingleChosenSourcePublishesOnlyItsOwnPanel() = onMain {
        ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE))
        val owner = conversation(); assertTrue(owner.send("What does a kingfisher look like?")); finished(owner)
        assertNoProviderOrMedia(owner); assertEquals(1, lookupCalls); assertNull(owner.error)
        val card = VisualAppearanceCard.read(cards(owner).single())!!
        assertEquals(listOf(OnlineSource.GOOGLE), card.panels.map { it.source }); assertTrue(card.panels.single().ready)
    }

    @Test fun ghostWithOnlyAnUnavailableChosenSourceNeverApprovesOrAddsDuckDuckGo() = onMain {
        ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE))
        val owner = conversation(ghost = true); assertTrue(owner.send("What does a kingfisher look like?")); finished(owner)
        assertNoProviderOrMedia(owner); assertEquals(0, lookupCalls); assertNull(owner.onlineConsentToken)
        val card = VisualAppearanceCard.read(cards(owner).single())!!
        assertEquals(listOf(OnlineSource.GOOGLE), card.panels.map { it.source })
        assertFalse(card.panels.single().ready); assertTrue(card.panels.single().detail.contains("Ghost"))
    }

    @Test fun changingChosenImageSourcesDuringLookupPreventsLatePublication() = onMain {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = conversation(lookup = { _, query -> entered.complete(Unit); withContext(NonCancellable) { release.await() }; report(query) })
        assertTrue(owner.send("What does a kingfisher look like?")); entered.await()
        ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE)); release.complete(Unit); finished(owner)
        assertNoProviderOrMedia(owner); assertEquals(1, lookupCalls)
        assertTrue(cards(owner).isEmpty()); assertTrue(owner.messages.none { it.role == "assistant" })
    }

    @Test fun ghostDeniedApprovalDoesNotRunLookupDespiteSavedAlwaysAllow() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val owner = conversation(ghost = true)
        assertTrue(owner.send("What does a kingfisher look like?"))
        val token = approval(owner)
        assertEquals(listOf(OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO), owner.onlineConsentSearch!!.sources)
        assertTrue(owner.onlineConsentSearch!!.disclosure.contains("image", true))
        assertEquals(0, lookupCalls)
        owner.approveOnlineOnce(false, token); finished(owner)
        assertNoProviderOrMedia(owner)
        assertEquals(0, lookupCalls); assertTrue(cards(owner).isEmpty())
        assertNull(owner.onlineConsentToken)
    }

    @Test fun ghostRequiresFreshImageApprovalEachTurnAndPublishesBlockedSourceSlots() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val owner = conversation(ghost = true)
        var previousToken: Long? = null
        repeat(2) {
            assertTrue(owner.send("What does a kingfisher look like?"))
            val token = approval(owner); assertNotEquals(previousToken, token); previousToken = token
            assertEquals(listOf(OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO), owner.onlineConsentSearch!!.sources)
            owner.approveOnlineOnce(true, token); finished(owner)
            assertNull(owner.error)
        }
        assertNoProviderOrMedia(owner); assertEquals(2, lookupCalls)
        val latest = VisualAppearanceCard.read(cards(owner).last())!!
        assertEquals(VisualAppearanceLookup.SOURCES, latest.panels.map { it.source })
        assertTrue(latest.panels.filter { GhostOnlinePolicy.allowsSource(it.source) }.all { it.ready && it.checked })
        assertTrue(latest.panels.filterNot { GhostOnlinePolicy.allowsSource(it.source) }.all { !it.ready && !it.checked && it.detail.contains("Ghost") })
        owner.close(); assertTrue(owner.messages.isEmpty())
    }

    @Test fun settingsRevokedDuringLookupCannotPublishAnUncancellableLateResult() = onMain {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = conversation(lookup = { _, query ->
            entered.complete(Unit); withContext(NonCancellable) { release.await() }; report(query)
        })
        assertTrue(owner.send("What does a kingfisher look like?")); entered.await()
        OnlineSourceSettings.setEnabled(app, OnlineSource.DUCKDUCKGO, false)
        release.complete(Unit); finished(owner)
        assertNoProviderOrMedia(owner); assertEquals(1, lookupCalls)
        assertTrue(cards(owner).isEmpty()); assertTrue(owner.messages.none { it.role == "assistant" })
    }

    @Test fun stopPreventsLateAppearancePublicationAndRetiresApprovalState() = onMain {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = conversation(lookup = { _, query ->
            entered.complete(Unit); withContext(NonCancellable) { release.await() }; report(query)
        })
        assertTrue(owner.send("Show me pictures of a kingfisher")); entered.await()
        owner.stop(); release.complete(Unit); delay(100)
        assertNoProviderOrMedia(owner); assertFalse(owner.busy)
        assertTrue(cards(owner).isEmpty()); assertTrue(owner.messages.none { it.role == "assistant" })
        assertNull(owner.onlineConsentPending); assertNull(owner.onlineConsentToken)
    }

    @Test fun selectedAppearanceTextIsReferenceDataAndKeepsItsProviderRoute() = onMain {
        val selected = "What does a kingfisher look like?"
        val owner = conversation(selection = selected, reference = true, allowProvider = true)
        assertTrue(owner.send(selected)); finished(owner)
        assertEquals(1, providerCalls); assertEquals(0, lookupCalls)
        assertTrue(owner.messages.first().selectedTextReference)
        assertEquals("Selected-reference explanation fixture.", owner.messages.last().text)
        assertTrue(cards(owner).isEmpty())
    }

    @Test fun contextualPhotoSendUsesCurrentIdentificationAndKeepsOriginalCropSeparate() = onMain {
        val owner = conversation(provider = ChatProvider.LUMO)
        val original = LumoAttachment("Selected image", images = listOf(LumoImage(jpeg(Color.RED))))
        owner.messages.add(LumoMessage("user", "What is this?", attachments = listOf(original)))
        owner.messages.add(LumoMessage("assistant", "That's an AK-47."))
        assertTrue(owner.send("Show me photos of the circled item")); finished(owner)
        assertNoProviderOrMedia(owner); assertEquals(listOf("an AK-47"), queries)
        assertSame(original, owner.messages.first().attachments.single())
        assertFalse(VisualAppearanceCard.isCard(original))
        assertEquals("an AK-47", VisualAppearanceCard.read(cards(owner).single())!!.query)
        assertEquals(1, lookupCalls); assertNull(owner.error)
    }

    @Test fun ambiguousOrPrivateContextAsksForSubjectWithoutReplayingTheCapture() = onMain {
        val owner = conversation(provider = ChatProvider.LUMO)
        val original = LumoAttachment("Selected image", images = listOf(LumoImage(jpeg(Color.RED))))
        owner.messages.add(LumoMessage("user", "What is this?", attachments = listOf(original)))
        owner.messages.add(LumoMessage("assistant", "This is your bank statement."))
        assertTrue(owner.send("Show me a photo of this")); finished(owner)
        assertNoProviderOrMedia(owner); assertEquals(0, lookupCalls); assertTrue(cards(owner).isEmpty())
        assertTrue(owner.messages.last().text.contains("What should I find photos of?"))
        assertSame(original, owner.messages.first().attachments.single()); assertNull(owner.error)
    }

    @Test fun aWorkspaceChangeDuringLookupPreventsLateCardPublication() = onMain {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = conversation(lookup = { _, query ->
            entered.complete(Unit); withContext(NonCancellable) { release.await() }; report(query)
        })
        assertTrue(owner.send("What does a kingfisher look like?")); entered.await()
        val next = WorkspaceStore.create(app, "Appearance route isolation").also { workspaces += it }
        WorkspaceStore.commitSelection(app, WorkspaceSelection(true, next)); WorkspaceStore.refresh(app)
        release.complete(Unit); finished(owner)
        assertNoProviderOrMedia(owner)
        assertTrue(cards(owner).isEmpty()); assertTrue(owner.messages.none { it.role == "assistant" })
    }
}
