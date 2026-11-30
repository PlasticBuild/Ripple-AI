package com.plasticbuild.ripple

import android.content.Context
import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class LmStudioProviderTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val credentials = mutableMapOf<String, String>()
    private val originalSecrets = ProviderRegistry.secrets
    @Before fun setup(): Unit = runBlocking {
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ProviderRegistry.secrets = object : ProviderSecretStore {
            override fun write(context: Context, id: String, secret: String) { credentials[id] = secret }
            override fun read(context: Context, id: String) = credentials[id]
            override fun delete(context: Context, id: String) { credentials.remove(id) }
        }
        ProviderRegistry.refresh(app)
    }
    @After fun cleanup(): Unit = runBlocking {
        AtomicFile(File(app.noBackupFilesDir, "ai-providers.json")).delete()
        ProviderRegistry.secrets = originalSecrets
        ProviderRegistry.refresh(app)
    }
    @Test fun serverPresetKeepsExactModelAndSecretOutOfRegistryWithPrivacyOff(): Unit = runBlocking {
        val record = ProviderRegistry.addOnline(app, "My private server", ProviderKind.LM_STUDIO,
            "models/vendor/exact-model", "synthetic-private-token", "https://lan.example.test:1234")
        assertEquals("https://lan.example.test:1234/v1", record.endpoint)
        assertEquals("models/vendor/exact-model", record.effectiveModel)
        assertTrue(record.userOwnedServer)
        assertFalse(record.vision)
        assertEquals("synthetic-private-token", ProviderRegistry.credential(app, record.id))
        assertFalse(File(app.noBackupFilesDir, "ai-providers.json").readText().contains("synthetic-private-token"))
        ProviderRegistry.refresh(app)
        assertEquals(record, ProviderRegistry.resolve(app, record.id))
        assertFalse(ProviderPolicy.copyTextEnabled(app, record.id))
        assertFalse(ProviderPolicy.translateEnabled(app, record.id))
        assertFalse(UserMemoryStore.sharesWith(app, record.provider))
        assertFalse(UserMemoryStore.learnsFrom(app, record.provider))
        assertFalse(ImageGenerationSettings.compatible(record))
    }
    @Test fun eachModelChangeRequiresNewPhotoVerification(): Unit = runBlocking {
        val record = ProviderRegistry.addOnline(app, "My server", ProviderKind.LM_STUDIO,
            "photo-a", "synthetic-private-token", "https://lan.example.test/v1", vision = true)
        assertTrue(record.vision)
        ProviderRegistry.updateModel(app, record.id, "text-b")
        assertFalse(ProviderRegistry.resolve(app, record.id)!!.vision)
        ProviderRegistry.updateModel(app, record.id, "photo-c", verifiedVision = true)
        assertTrue(ProviderRegistry.resolve(app, record.id)!!.vision)
        ProviderRegistry.togglePreferredModel(app, record.id, "text-d")
        val preferred = ProviderRegistry.resolve(app, record.id)!!
        assertEquals("text-d", preferred.effectiveModel)
        assertFalse(preferred.vision)
        assertEquals("synthetic-private-token", ProviderRegistry.credential(app, record.id))
    }
    @Test fun unsafeOrUnauthenticatedConfigurationFailsBeforeCredentialPersistence(): Unit = runBlocking {
        listOf("http://lan.example.test:1234", "https://user:secret@lan.example.test",
            "https://lan.example.test?token=hidden", "https://lan.example.test#fragment",
            "https://lan.example.test:0", "https://lan.example.test:99999").forEach { endpoint ->
            assertTrue(endpoint, runCatching { ProviderRegistry.addOnline(app, "Rejected", ProviderKind.LM_STUDIO,
                "model", "synthetic-private-token", endpoint) }.isFailure)
        }
        assertTrue(runCatching { ProviderRegistry.addOnline(app, "Rejected", ProviderKind.LM_STUDIO,
            "model", "", "https://lan.example.test") }.isFailure)
        assertTrue(credentials.isEmpty())
        assertEquals(5, ProviderRegistry.records.value.size)
    }
    @Test fun rootAndVersionedEndpointNormalizeOnceAndDefaultRecordHasNoPhotoPermission() {
        assertEquals("https://lan.example.test/v1", ProviderRegistry.endpoint(ProviderKind.LM_STUDIO, "https://lan.example.test/"))
        assertEquals("https://lan.example.test/v1", ProviderRegistry.endpoint(ProviderKind.LM_STUDIO, "https://lan.example.test/v1/"))
        assertFalse(ProviderRecord("custom_server", "Server", ProviderKind.LM_STUDIO).vision)
    }
}
