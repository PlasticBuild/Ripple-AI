package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class Qwen35Q4TextModelCatalogTest {
    private val app get() = RuntimeEnvironment.getApplication() as Context
    private val pack get() = LocalModelCatalog.qwen35Q4Text
    private fun resources(bytes: Long?, low: Boolean = false, thermal: Int = 0) =
        LocalDeviceResources(bytes, low, true, 100, false, thermal, true)

    @Before fun reset() {
        LocalModelManager.cancel()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
    }

    @Test fun exactQ4WeightsHaveIndependentStorageAndLeaveStandardQwenUnchanged() {
        assertEquals("qwen35_08b_q4_0_text", pack.id)
        assertEquals("6ab461498e2023f6e3c1baea90a8f0fe38ab64d0", pack.revision)
        assertEquals(507154688L, pack.totalBytes)
        val file = pack.files.single()
        assertEquals("Qwen3.5-0.8B-Q4_0.gguf", file.name)
        assertEquals("444406ddd926550c724ec18d5120a9d40ded44908a063b0e66e9a7e5464c652c", file.sha256)
        assertEquals("https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/${pack.revision}/${file.name}", file.url)
        assertTrue(pack.source.contains("Apache 2.0"))
        assertEquals(File(app.noBackupFilesDir, "local-vision/qwen35-08b-q4-0-text-${pack.revision}"),
            LocalModelManager.storageDirectory(app, pack))
        assertNotEquals(LocalModelManager.storageDirectory(app, LocalModelCatalog.quality), LocalModelManager.storageDirectory(app, pack))
        assertEquals("Qwen3.5-0.8B-Q4_K_M.gguf", LocalModelCatalog.quality.files[0].name)
        assertEquals("bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517", LocalModelCatalog.quality.files[0].sha256)
        assertEquals(737504352L, LocalModelCatalog.quality.totalBytes)
        assertEquals(listOf("quality", "bonsai2_4b_q2"), LocalModelCatalog.standardProfiles.map { it.id })
        assertEquals(LocalModelCatalog.profiles.size, LocalModelCatalog.profiles.map { it.id }.toSet().size)
        assertEquals(LocalModelCatalog.profiles.size, LocalModelCatalog.profiles.map { it.directoryName }.toSet().size)
    }

    @Test fun hiddenOptionalChoiceDoesNotLeakOrCreateAnyDownload() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putBoolean(OptionalModelSettings.KEY, false).putString("local_ai_model_profile", pack.id).commit()
        val before = prefs.all.toMap()
        assertTrue(pack.optionalLarge)
        assertFalse(pack.preserveHiddenSelection)
        assertFalse(OptionalModelSettings.profiles(app, pack.id).contains(pack))
        assertEquals(before, prefs.all)
        OptionalModelSettings.setEnabled(app, true)
        assertFalse(OptionalModelSettings.profiles(app).contains(pack))
        assertFalse(LocalModelManager.storageDirectory(app, pack).exists())
        assertNull(LocalModelManager.installedModel(app, pack.id))
    }

    @Test fun explicitSelectionRemainsManualAndDoesNotDownloadOrChooseCloud() = runBlocking<Unit> {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putString("home_chat_provider", "lumo").commit()
        LocalModelManager.selectProfile(app, pack.id).join()
        assertEquals(pack.id, LocalModelManager.selectedProfile(app).id)
        assertFalse(LocalModelManager.automatic(app))
        assertEquals("${pack.id}:${pack.revision}", LocalModelManager.selectedRevision(app))
        assertNull(LocalModelManager.installedModel(app))
        assertFalse(LocalModelManager.storageDirectory(app, pack).exists())
        assertEquals("lumo", prefs.getString("home_chat_provider", null))
    }

    @Test fun optionalQ4ReadyCannotSatisfyAutomaticFusionOrPhotoAdmission() {
        val ready = LocalModelReadiness(setOf(pack.id))
        assertTrue(ready.usable(pack.id, false))
        assertFalse(pack.supportsImages)
        assertFalse(pack.automaticEligible)
        assertFalse(ready.usable("automatic", false))
        assertFalse(ready.usable(pack.id, true))
        assertNull(LocalFusionPolicy.choose(setOf(pack.id), LocalModelTask.CHAT, resources(Long.MAX_VALUE)))
        assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.VISION, resources(Long.MAX_VALUE)))
    }

    @Test fun manualQ4AdmissionRequiresKnownFreeMemoryAndNoPressureOrHeat() {
        val minimum = 3072L * 1024 * 1024
        assertEquals(3072L, pack.minimumMemoryMiB)
        assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources(null)))
        assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources(minimum - 1)))
        assertTrue(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources(minimum)))
        assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources(minimum, low = true)))
        assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources(minimum, thermal = 3)))
    }

    @Test fun bothQwenTextVariantsMapToExistingClosedArchitectureModeOnly() {
        assertEquals(RustInferenceWorkerProfile.QWEN35_TEXT, RustInferenceModelAssets.nativeTextProfile(pack.id))
        assertEquals(RustInferenceWorkerProfile.QWEN35_TEXT,
            RustInferenceModelAssets.nativeTextProfile(LocalModelCatalog.qwen35Text.id))
        assertEquals(RustInferenceWorkerProfile.ROCKET, RustInferenceModelAssets.nativeTextProfile("text_rocket_3b_q8"))
        assertThrows(NoSuchElementException::class.java) { RustInferenceModelAssets.nativeTextProfile("quality") }
        assertThrows(NoSuchElementException::class.java) { RustInferenceModelAssets.nativeTextProfile("qwen35_unknown_text") }
    }

    @Test fun q4RequestKeepsExactModelPathAndCpuTextOnlyNativeIdentity() {
        val model = "/owned/${pack.directoryName}/${pack.files.single().name}"
        val request = RustInferenceWorkerRequest(RustInferenceModelAssets.nativeTextProfile(pack.id), model, "", "/owned/${pack.directoryName}", "literal system",
            listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "How do you eat an apple?")), maxOutputTokens = 32)
        assertEquals(request, RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(request)))
        val native = JSONObject(RustInferenceWorkerProtocol.text(RustInferenceWorkerNativeJson.load(request)))
        assertEquals("qwen35_text", native.getString("profile"))
        assertEquals(model, native.getString("model"))
        assertEquals("", native.getString("projector"))
        assertEquals("cpu", native.getString("backend"))
        // Explicit Vulkan is an intended Qwen text choice: it round-trips with its backend preserved.
        val vulkan = request.copy(backend = RustInferenceWorkerBackend.VULKAN)
        val decoded = RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(vulkan))
        assertEquals(vulkan, decoded)
        assertEquals(RustInferenceWorkerBackend.VULKAN, decoded.backend)
        assertEquals("vulkan", JSONObject(RustInferenceWorkerProtocol.text(RustInferenceWorkerNativeJson.load(vulkan))).getString("backend"))
        fun reject(value: RustInferenceWorkerRequest) {
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encode(value) }
        }
        reject(request.copy(projector = "/owned/projector.gguf"))
        reject(request.copy(messages = listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "photo",
            listOf(RustInferenceWorkerImage(1, 1, byteArrayOf(255.toByte(), 0, 0)))))))
    }
}
