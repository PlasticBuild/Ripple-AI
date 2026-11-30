package com.plasticbuild.ripple

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LocalTextModelCatalogTest {
    private val text get() = LocalModelCatalog.qwen35Text
    private fun resources(available: Long? = 6000L * 1024 * 1024, low: Boolean = false, thermal: Int = 0) =
        LocalDeviceResources(available, low, true, 100, false, thermal, true)

    @Test fun exactQwenWeightsArePinnedWithoutTheVisionDownload() {
        val file = text.files.single()
        assertEquals(3443763168L, text.totalBytes)
        assertEquals("21c4643259ce62ffd979848e5819ce03823fd9e9902279ab54cc0d572d83d33e", file.sha256)
        assertEquals("https://huggingface.co/bartowski/Qwen_Qwen3.5-4B-GGUF/resolve/4168f45a16a1290d65a4ec0fa312ae917a4c15d6/Qwen_Qwen3.5-4B-Q5_K_M.gguf", file.url)
        assertFalse(text.supportsImages); assertFalse(text.automaticEligible)
        assertEquals(listOf("quality", "bonsai2_4b_q2"), LocalModelCatalog.standardProfiles.map { it.id })
    }
    @Test fun optionalVisibilityNeverDownloadsAndHidesNewTextRowsEvenWhenPreviouslySelected() {
        val context = RuntimeEnvironment.getApplication() as Context
        val prefs = context.getSharedPreferences("circle_custom", 0)
        prefs.edit().clear().putBoolean(OptionalModelSettings.KEY, false).commit()
        val before = prefs.all.toMap()
        assertFalse(OptionalModelSettings.profiles(context, text.id).any { it.id == text.id })
        assertEquals(before, prefs.all)
        OptionalModelSettings.setEnabled(context, true)
        assertFalse(OptionalModelSettings.profiles(context).any { it.id == text.id })
        assertFalse(LocalModelManager.storageDirectory(context, text).exists())
    }
    @Test fun textAdmissionRejectsPhotosUnknownMemoryPressureAndHeat() {
        assertTrue(LocalTextModelAdmission.accepts(text, LocalModelTask.CHAT, resources()))
        assertFalse(LocalTextModelAdmission.accepts(text, LocalModelTask.VISION, resources()))
        assertFalse(LocalTextModelAdmission.accepts(text, LocalModelTask.CHAT, resources(null)))
        assertFalse(LocalTextModelAdmission.accepts(text, LocalModelTask.CHAT, resources(5599L * 1024 * 1024)))
        assertFalse(LocalTextModelAdmission.accepts(text, LocalModelTask.CHAT, resources(low = true)))
        assertFalse(LocalTextModelAdmission.accepts(text, LocalModelTask.CHAT, resources(thermal = 3)))
    }
    @Test fun onlyTextPackInstalledDoesNotPretendAutomaticOrFusionIsReady() {
        val ready = LocalModelReadiness(setOf(text.id))
        assertTrue(ready.usable(text.id, false))
        assertFalse(ready.usable("automatic", false)); assertFalse(ready.usable("automatic", true))
        assertNull(LocalFusionPolicy.choose(setOf(text.id), LocalModelTask.CHAT, resources()))
    }
    @Test fun textWireRoundTripIsClosedAndKeepsExistingOrdinals() {
        val request = RustInferenceWorkerRequest(RustInferenceWorkerProfile.QWEN35_TEXT, "/models/model.gguf", "", "/models", "",
            listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "Hello")), maxOutputTokens = 32)
        assertEquals(request, RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(request)))
        assertEquals(listOf("balanced", "quality", "high_quality", "max_quality", "ultra_quality"), RustInferenceWorkerProfile.entries.take(5).map { it.id })
        fun rejected(value: RustInferenceWorkerRequest) { try { RustInferenceWorkerProtocol.encode(value); fail("Invalid text mode admitted") } catch (_: IllegalArgumentException) {} }
        rejected(request.copy(projector = "/models/projector.gguf"))
        val vulkan = request.copy(backend = RustInferenceWorkerBackend.VULKAN)
        assertEquals(vulkan, RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(vulkan)))
        rejected(vulkan.copy(profile = RustInferenceWorkerProfile.LLAMA32ONE))
        rejected(request.copy(profile = RustInferenceWorkerProfile.FAST))
        rejected(request.copy(messages = listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "", listOf(RustInferenceWorkerImage(1, 1, byteArrayOf(0, 0, 0)))))))
    }
}
