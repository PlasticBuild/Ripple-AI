package com.plasticbuild.ripple

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiteRtNpuVisibilityTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val pack get() = LocalModelCatalog.liteRtGemma4Sm8750
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun developerPackIsNeverInSetupOrOrdinaryPickersEvenWhenSelected() {
        assertFalse(pack in LocalModelManager.standardProfiles)
        for (shown in listOf(false, true)) {
            OptionalModelSettings.setEnabled(app, shown)
            assertFalse(OptionalModelSettings.profiles(app).contains(pack))
            assertFalse(OptionalModelSettings.profiles(app, pack.id).contains(pack))
        }
        assertEquals(LocalModelCatalog.profiles.filter { LocalModelCatalog.ordinaryChoice(it) }, OptionalModelSettings.profiles(app))
        // Only the exact retired selection is migrated; no replacement download starts.
        app.getSharedPreferences("circle_custom", 0).edit().putString("local_ai_model_profile", pack.id).commit()
        assertNotEquals(pack.id, LocalModelManager.selectedProfile(app).id)
        assertTrue(LocalModelManager.automatic(app))
        assertFalse(OptionalModelSettings.profiles(app, pack.id).contains(pack))
        assertThrows(IllegalArgumentException::class.java) { LocalModelManager.installedModel(app, pack.id) }
        assertNull(LocalModelManager.installedStorageModel(app, pack.id))
        assertEquals(File(app.noBackupFilesDir, "local-vision/${LiteRtNpuPolicy.DIRECTORY}"), LocalModelManager.storageDirectory(app, pack))
    }

    @Test fun savedProviderDefaultsToGenieXIgnoresUnknownValuesAndIsEffectiveOnlyWithGenieX() {
        // The historical GenieX default is retained; it never falls back to retired LiteRT.
        assertEquals(LocalNpuProvider.GENIEX, LocalInferencePreferences.savedNpuProvider(app))
        assertEquals(GenieXAvailability.provider(LocalNpuProvider.GENIEX), LocalInferencePreferences.npuProvider(app))
        val before = LocalInferencePreferences.revision.value
        LocalInferencePreferences.setNpuProvider(app, LocalNpuProvider.LITERT_LM)
        assertEquals(LocalNpuProvider.GENIEX, LocalInferencePreferences.savedNpuProvider(app))
        assertEquals(LocalNpuProvider.GENIEX, LocalInferencePreferences.npuProvider(app))
        assertEquals(before,LocalInferencePreferences.revision.value)
        app.getSharedPreferences("circle_custom", 0).edit().putString("npu_provider", "ONLINE").commit()
        assertEquals(LocalNpuProvider.GENIEX, LocalInferencePreferences.savedNpuProvider(app))
        // The backend choice is independent: the provider never changes the saved compute backend.
        assertEquals(RustInferenceWorkerBackend.AUTOMATIC, LocalInferencePreferences.backend(app))
    }

    @Test fun litertlmFileTakesItsExplicitEarlyBranchAndNeverReachesGgufInspection() {
        val path = File(LocalModelManager.storageDirectory(app, pack), LiteRtNpuPolicy.FILE).path
        val failure = assertThrows(IllegalArgumentException::class.java) { runBlocking { RustInferenceModelAssets.resolve(app, path, "") } }
        assertEquals("This retired LiteRT model is storage-only and cannot be loaded.", failure.message)
        // A sibling name in the same managed directory is not the pinned file and is refused as unmanaged storage.
        val sibling = File(LocalModelManager.storageDirectory(app, pack), "other.litertlm").path
        assertThrows(IllegalArgumentException::class.java) { runBlocking { RustInferenceModelAssets.resolve(app, sibling, "") } }
    }
}
