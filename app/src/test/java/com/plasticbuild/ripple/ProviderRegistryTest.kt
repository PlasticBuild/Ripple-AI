package com.plasticbuild.ripple

import android.content.Context
import android.os.Looper
import android.util.AtomicFile
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.IOException
import java.util.UUID

import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ProviderRegistryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val credentials = mutableMapOf<String, String>()
    private val oldSecrets = ProviderRegistry.secrets
    /** Keep Main-owned store continuations runnable while actual IO finishes. */
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val owner = SupervisorJob()
        val operation = CoroutineScope(owner + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!operation.isCompleted) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                delay(10)
            }
            operation.await()
        } } finally {
            owner.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    @Before fun setup(): Unit = onMain {
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ProviderRegistry.secrets = object : ProviderSecretStore {
            override fun write(context: Context, id: String, secret: String) { credentials[id] = secret }
            override fun read(context: Context, id: String) = credentials[id]
            override fun delete(context: Context, id: String) { credentials.remove(id) }
        }
        ProviderRegistry.refresh(app)
    }
    @After fun cleanup(): Unit = onMain {
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        ProviderRegistry.secrets = oldSecrets; ProviderRegistry.refresh(app)
        ChatHistoryStore.deleteAll(app)
    }
    private suspend fun add() = ProviderRegistry.addOnline(app, "My Gemini", ProviderKind.GEMINI, "chosen-model", "test-api-key")
    @Test fun longPressPreferenceRoundTripsWithoutReplacingSavedModelOrCredential(): Unit = onMain {
        val added = add()
        assertEquals("preferred-model", ProviderRegistry.togglePreferredModel(app, added.id, "preferred-model"))
        ProviderRegistry.refresh(app)
        val preferred = requireNotNull(ProviderRegistry.resolve(app, added.id))
        assertEquals("chosen-model", preferred.model)
        assertEquals("preferred-model", preferred.effectiveModel)
        assertEquals("test-api-key", ProviderRegistry.credential(app, added.id))
        assertEquals("", ProviderRegistry.togglePreferredModel(app, added.id, "preferred-model"))
        ProviderRegistry.refresh(app)
        val cleared = requireNotNull(ProviderRegistry.resolve(app, added.id))
        assertEquals("chosen-model", cleared.model)
        assertEquals("chosen-model", cleared.effectiveModel)
        assertEquals(added.provider, cleared.provider)
    }
    private fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    private val screenNodes get() = listOf(com.plasticbuild.ripple.ui.components.TextNode("0", "Words", android.graphics.Rect(0, 0, 80, 20), emptyList()))

    @Test fun removalCancelsAnActiveScreenRequestWithoutChangingItsSelectedProvider(): Unit = onMain {
        val provider = add()
        ProcessingSettings.setOnlineProvider(app, provider.provider); ProviderPolicy.setCopyTextEnabled(app, provider.id, true)
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        val image = android.graphics.Bitmap.createBitmap(80, 40, android.graphics.Bitmap.Config.ARGB_8888)
        var cancelled = false; var calls = 0
        val processor = ScreenProcessing(app, image, { screenNodes }, { true }, warm = { _, _ -> },
            providerRequest = { _, _, _, _, _, _, _, _ -> calls++; try { awaitCancellation() } finally { cancelled = true } })
        try {
            processor.start(); idle(); assertEquals(1, calls)
            ProviderRegistry.remove(app, provider.id); idle()
            assertTrue(cancelled); assertNull(processor.result()); assertFalse(processor.state.value.copyAssisted)
            assertEquals(provider.id, ProcessingSettings.onlineProvider(app).key)
            processor.retry(); processor.select(ProcessingMode.LOCAL); processor.select(ProcessingMode.ONLINE); idle()
            assertEquals(1, calls); assertTrue(processor.state.value.failure!!.contains("removed"))
        } finally { processor.close(); image.recycle(); idle() }
    }
    @Test fun removalClearsCachedWordsAndCancelsSelectedTextResponse(): Unit = onMain {
        val provider = add()
        ProcessingSettings.setOnlineProvider(app, provider.provider)
        ProviderPolicy.setCopyTextEnabled(app, provider.id, true); ProviderPolicy.setTranslateEnabled(app, provider.id, true)
        ProcessingSettings.setPreferred(app, ProcessingMode.ONLINE)
        val image = android.graphics.Bitmap.createBitmap(80, 40, android.graphics.Bitmap.Config.ARGB_8888)
        var cancelled = false; var lastAnswer: String? = "pending"
        val processor = ScreenProcessing(app, image, { screenNodes }, { true }, warm = { _, _ -> },
            providerRequest = { _, nodes, _, input, output, _, _, _ -> OnlineScreenResult(nodes, emptyList(), emptyList(), input, output) },
            providerSelection = { _, _, _ -> try { awaitCancellation() } finally { cancelled = true } })
        var watch: java.io.Closeable? = null
        try {
            processor.start(); idle(); assertNotNull(processor.result())
            watch = processor.observeSelection("Different words", java.util.function.BiConsumer { answer, _ -> lastAnswer = answer }); idle()
            ProviderRegistry.remove(app, provider.id); idle()
            assertTrue(cancelled); assertNull(lastAnswer); assertNull(processor.result())
            val fallback = screenNodes; assertSame(fallback, processor.copyNodes(fallback))
        } finally { watch?.close(); processor.close(); image.recycle(); idle() }
    }

    @Test fun preservesBuiltinsAndAddsIndependentProfilesWithoutStoringSecretsInRegistry(): Unit = onMain {
        val first = add(); val second = add()
        assertNotEquals(first.id, second.id)
        assertEquals(listOf("lumo", "local", "ask_brave", "google_ai", "duck_ai", first.id, second.id), ChatProvider.entries.map { it.key })
        assertFalse(File(app.noBackupFilesDir, "ai-providers.json").readText().contains("test-api-key"))
        assertEquals("test-api-key", ProviderRegistry.credential(app, first.id))
        ProviderRegistry.refresh(app)
        assertEquals(first, ProviderRegistry.resolve(app, first.id))
    }
    @Test fun grokPresetPersistsOfficialEndpointAndKeepsNewConnectionPrivacyOptInsOff(): Unit = onMain {
        val added = ProviderRegistry.addOnline(app, "My Grok", ProviderKind.GROK, "chosen-grok-model", "test-xai-api-key")
        assertEquals("https://api.x.ai/v1", added.endpoint)
        assertEquals(ProviderKind.GROK, added.kind)
        assertEquals("chosen-grok-model", added.model)
        assertTrue(added.vision)
        assertEquals("test-xai-api-key", ProviderRegistry.credential(app, added.id))
        assertFalse(File(app.noBackupFilesDir, "ai-providers.json").readText().contains("test-xai-api-key"))
        ProviderRegistry.refresh(app)
        assertEquals(added, ProviderRegistry.resolve(app, added.id))
        assertFalse(UserMemoryStore.learnsFrom(app, added.provider))
        assertFalse(UserMemoryStore.sharesWith(app, added.provider))
        assertFalse(ProviderPolicy.copyTextEnabled(app, added.id))
        assertFalse(ProviderPolicy.translateEnabled(app, added.id))
    }
    @Test fun grokWebsiteCannotReplaceOfficialEndpointOrPersistCredentials(): Unit = onMain {
        assertTrue(runCatching { ProviderRegistry.addOnline(app, "Bad Grok", ProviderKind.GROK, "model", "test-xai-api-key", "https://grok.com") }.isFailure)
        assertTrue(credentials.isEmpty())
        assertEquals(5, ProviderRegistry.records.value.size)
    }
    @Test fun removalKeepsConversationAndProviderIdentityWithoutCloudFallback(): Unit = onMain {
        val record = add(); val now = System.currentTimeMillis(); val id = UUID.randomUUID().toString()
        val chat = StoredLumoChat(id, "Keep me", now, now, listOf(LumoMessage("user", "Private words")), provider = record.id)
        ChatHistoryStore.save(app, chat); ProviderRegistry.remove(app, record.id)
        assertEquals(record.id, ChatHistoryStore.load(app, id)!!.provider)
        assertNotEquals(ChatProvider.LUMO, ChatProvider.fromKey(record.id))
        assertEquals("Unavailable provider", ChatProvider.fromKey(record.id).title)
        assertNull(credentials[record.id])
        assertTrue(runCatching { ChatProviders.complete(record.provider, app, chat.messages, "", false) {} }.exceptionOrNull() is IOException)
    }
    @Test fun unknownValidProviderPreferenceIsPreservedRatherThanChangedToLumo(): Unit = onMain {
        LocalAiPreferences.setSelectedProvider(app, "custom_removed")
        assertEquals("custom_removed", LocalAiPreferences.selectedProvider(app))
        assertEquals("custom_removed", LocalAiPreferences.provider(app).key)
    }
    @Test fun newOnlineProfilesRequireOptInForLearningAndMemorySharing(): Unit = onMain {
        val provider = add().provider
        assertFalse(UserMemoryStore.learnsFrom(app, provider)); assertFalse(UserMemoryStore.sharesWith(app, provider))
        assertTrue(UserMemoryStore.sharesWith(app, ChatProvider.LUMO))
        UserMemoryStore.setSharing(app, provider, true)
        assertTrue(UserMemoryStore.sharesWith(app, provider))
    }
    @Test fun retentionIsPerProviderAndDoesNotDeleteOtherChats(): Unit = onMain {
        val provider = add(); val now = System.currentTimeMillis(); val old = now - 10 * 86_400_000L
        val first = StoredLumoChat(UUID.randomUUID().toString(), "Expiring", old, old, listOf(LumoMessage("user", "Old")), provider = provider.id)
        val second = first.copy(id = UUID.randomUUID().toString(), provider = "local")
        ChatHistoryStore.save(app, first); ChatHistoryStore.save(app, second)
        ProviderPolicy.setHistoryRetentionDays(app, provider.id, 7); ChatHistoryStore.refresh(app)
        assertNull(ChatHistoryStore.load(app, first.id)); assertNotNull(ChatHistoryStore.load(app, second.id))
    }
    @Test fun customMemoryBanksRoundTripAndSurviveConnectionRemoval(): Unit = onMain {
        val provider = add().provider
        UserMemoryStore.setUnified(app, false)
        UserMemoryStore.save(app, "A private preference", provider)
        ProviderRegistry.remove(app, provider.key)
        UserMemoryStore.refresh(app)
        assertEquals("A private preference", UserMemoryStore.state.value.documents[provider.key])
    }
    @Test fun invalidEndpointFailsBeforeCredentialPersistence(): Unit = onMain {
        assertTrue(runCatching { ProviderRegistry.addOnline(app, "Bad", ProviderKind.OPENAI_COMPATIBLE, "model", "secret-api-key", "https://name:password@example.test") }.isFailure)
        assertTrue(credentials.isEmpty()); assertEquals(5, ProviderRegistry.records.value.size)
    }
    @Test fun choosingScreenProviderDoesNotEnableUploadingAndRejectsWrongChannel(): Unit = onMain {
        val record = add()
        ProcessingSettings.setOnlineProvider(app, record.provider)
        assertEquals(record.id, ProcessingSettings.onlineProvider(app).key)
        assertFalse(ProcessingSettings.copyEnabled(app)); assertFalse(ProcessingSettings.translationEnabled(app))
        assertTrue(runCatching { ProcessingSettings.setLocalAiProvider(app, record.provider) }.isFailure)
        assertEquals(ChatProvider.LOCAL, ProcessingSettings.localAiProvider(app))
        ProviderPolicy.setCopyTextEnabled(app, record.id, true)
        assertTrue(ProcessingSettings.copyEnabled(app)); assertFalse(ProcessingSettings.translationEnabled(app))
    }
    @Test fun providerScreenRouterRejectsOnlineConnectionInLocalOnlyCaptureBeforeInference(): Unit = onMain {
        val record = add()
        ProviderPolicy.setTranslateEnabled(app, record.id, true)
        val failure = runCatching { ProviderScreenProcessor.selection(app, record.id, "Private local text", localOnly = true) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(failure!!.message!!.contains("cannot process"))
    }
}
