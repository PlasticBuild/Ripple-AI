package com.plasticbuild.ripple

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class ImageGenerationSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val originalSecrets = ProviderRegistry.secrets
    private val keys = mutableMapOf<String, String>()
    @Before fun setup() = runBlocking {
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ProviderRegistry.secrets = object : ProviderSecretStore {
            override fun write(context: Context, id: String, secret: String) { keys[id] = secret }
            override fun read(context: Context, id: String) = keys[id]
            override fun delete(context: Context, id: String) { keys.remove(id) }
        }
        ProviderRegistry.refresh(app)
    }
    @After fun cleanup() = runBlocking {
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        ProviderRegistry.secrets = originalSecrets
        ProviderRegistry.refresh(app)
    }
    @Test fun generationSettingsAndSearchOnlyAppearAfterAnOnlineConnectionIsAdded() {
        val lumo = ProviderRecord("lumo", "Lumo", ProviderKind.LUMO)
        val local = ProviderRecord("custom_local", "Imported", ProviderKind.LOCAL)
        assertFalse(ImageGenerationSettings.visible(listOf(lumo, local)))
        val api = ProviderRecord("custom_api", "My API", ProviderKind.OPENAI, "chat-model", "https://api.openai.com/v1")
        assertTrue(ImageGenerationSettings.visible(listOf(lumo, api)))
        assertEquals(listOf("lumo", "custom_api"), ImageGenerationSettings.candidates(listOf(lumo, local, api)).map { it.id })
        assertFalse(SettingsSearch.find("online image generation").any { it.id == "imagegeneration" })
        assertTrue(SettingsSearch.find("online image generation", includeImageGeneration = true).any { it.id == "imagegeneration" })
    }
    @Test fun unsupportedOrDisabledApiDoesNotBecomeAnImageProviderAndLumoIsDefault() {
        val claude = ProviderRecord("custom_claude", "Claude", ProviderKind.CLAUDE)
        val disabled = ProviderRecord("custom_off", "Off", ProviderKind.OPENAI, enabled = false)
        assertTrue(ImageGenerationSettings.visible(listOf(claude)))
        assertEquals(listOf("lumo"), ImageGenerationSettings.candidates(listOf(claude, disabled)).map { it.id })
        assertEquals(ImageGenerationSettings.Selection(), ImageGenerationSettings.selection(app))
        assertEquals(ChatProvider.LUMO, ImageGenerationSettings.provider(app))
        assertTrue(runCatching { ImageGenerationSettings.set(app, claude.id, "image-model", listOf(claude)) }.isFailure)
    }
    @Test fun exactImageModelPersistsIndependentlyOfTheChatModelAndKeys() = runBlocking {
        val api = ProviderRegistry.addOnline(app, "My images", ProviderKind.OPENAI, "chat-model", "private-test-key")
        assertTrue(runCatching { ImageGenerationSettings.set(app, api.id, "") }.isFailure)
        val before = ImageGenerationSettings.fingerprint(app)
        ImageGenerationSettings.set(app, api.id, "image-model-exact")
        assertNotEquals(before, ImageGenerationSettings.fingerprint(app))
        ProviderRegistry.updateModel(app, api.id, "another-chat-model")
        val selected = ImageGenerationSettings.resolve(app)
        assertEquals("image-model-exact", selected.model)
        assertEquals("another-chat-model", selected.record.model)
        assertEquals("private-test-key", ProviderRegistry.credential(app, api.id))
        assertFalse(File(app.noBackupFilesDir, "ai-providers.json").readText().contains("private-test-key"))
        val fingerprint = ImageGenerationSettings.fingerprint(app)
        ImageGenerationSettings.set(app, api.id, "image-model-exact")
        assertEquals(fingerprint, ImageGenerationSettings.fingerprint(app))
    }
    @Test fun removingAChosenConnectionFailsInsteadOfSilentlySendingToAnotherProvider() = runBlocking {
        val api = ProviderRegistry.addOnline(app, "My images", ProviderKind.GEMINI, "chat-model", "private-test-key")
        ImageGenerationSettings.set(app, api.id, "models/my-image-model")
        ProviderRegistry.remove(app, api.id)
        assertEquals(api.provider, ImageGenerationSettings.provider(app))
        val failure = runCatching { ImageGenerationSettings.resolve(app) }.exceptionOrNull()
        assertNotNull(failure); assertTrue(failure!!.message!!.contains("removed"))
    }
    @Test fun aRemovedLastConnectionKeepsRecoveryVisibleUntilTheUserExplicitlySavesLumo() = runBlocking {
        val api = ProviderRegistry.addOnline(app, "My images", ProviderKind.OPENAI, "chat-model", "private-test-key")
        ImageGenerationSettings.set(app, api.id, "image-model")
        val saved = ImageGenerationSettings.selection(app)
        ProviderRegistry.remove(app, api.id)
        val records = ProviderRegistry.records.value
        assertFalse(ImageGenerationSettings.visible(records))
        assertTrue(ImageGenerationSettings.visible(records, saved))
        assertEquals(saved, ImageGenerationSettings.selection(app))
        assertTrue(runCatching { ImageGenerationSettings.resolve(app) }.isFailure)
        assertTrue(SettingsSearch.find("online image generation", includeImageGeneration = ImageGenerationSettings.visible(records, saved))
            .any { it.id == "imagegeneration" })
        ImageGenerationSettings.set(app, "lumo", "")
        assertFalse(ImageGenerationSettings.visible(records, ImageGenerationSettings.selection(app)))
        assertEquals(ChatProvider.LUMO, ImageGenerationSettings.resolve(app).record.provider)
    }
    @Test fun aPreviouslySelectedIncompatibleCustomConnectionAlsoKeepsRecoveryVisible() {
        val local = ProviderRecord("custom_local", "Imported model", ProviderKind.LOCAL)
        assertFalse(ImageGenerationSettings.visible(listOf(local)))
        assertTrue(ImageGenerationSettings.visible(listOf(local), ImageGenerationSettings.Selection(local.id, "old-image-model")))
        assertEquals(listOf("lumo"), ImageGenerationSettings.candidates(listOf(local)).map { it.id })
    }
    @Test fun modelIdsCannotInjectAUrlOrGeminiPath() {
        assertFalse(ImageGenerationSettings.validModel(ProviderKind.OPENAI, "https://other.example/model"))
        assertFalse(ImageGenerationSettings.validModel(ProviderKind.GEMINI, "models/model:generateContent?key=bad"))
        assertFalse(ImageGenerationSettings.validModel(ProviderKind.GEMINI, "../model"))
        assertFalse(ImageGenerationSettings.validModel(ProviderKind.OPENAI, "image\nmodel"))
        assertTrue(ImageGenerationSettings.validModel(ProviderKind.GEMINI, "models/exact-image-model"))
        assertTrue(ImageGenerationSettings.validModel(ProviderKind.OPENAI_COMPATIBLE, "organization/image-model:version"))
    }
}
