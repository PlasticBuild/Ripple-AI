package com.plasticbuild.ripple

import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class LocalInferencePreferencesTest {
    private val context:Context get()=RuntimeEnvironment.getApplication()
    private val prefs get()=context.getSharedPreferences("circle_custom",0)
    @Before fun clear() { prefs.edit().clear().commit() }
    @Test fun safeDefaultsDoNotWriteOrStartWork() {
        assertEquals(RustInferenceWorkerBackend.AUTOMATIC,LocalInferencePreferences.backend(context))
        assertEquals(RustInferenceWorkerCache.DENSE,LocalInferencePreferences.cache(context))
        assertTrue(prefs.all.isEmpty())
    }
    @Test fun backendChoicesPersistWithoutRevivingLegacyCacheOrErasingOtherSettings() {
        prefs.edit().putString("main_chat_id","synthetic-chat")
            .putString("rust_inference_cache","TURBOQUANT4").commit()
        LocalInferencePreferences.setBackend(context,RustInferenceWorkerBackend.VULKAN)
        val otherContext=context.createConfigurationContext(context.resources.configuration)
        assertEquals(RustInferenceWorkerBackend.VULKAN,LocalInferencePreferences.backend(otherContext))
        assertEquals(RustInferenceWorkerCache.DENSE,LocalInferencePreferences.cache(otherContext))
        LocalInferencePreferences.setBackend(context,RustInferenceWorkerBackend.AUTOMATIC)
        assertEquals(RustInferenceWorkerCache.DENSE,LocalInferencePreferences.cache(context))
        assertEquals("TURBOQUANT4",prefs.getString("rust_inference_cache",null))
        assertEquals("synthetic-chat",prefs.getString("main_chat_id",null))
    }
    @Test fun invalidStoredTypesAndFutureChoicesFallBackWithoutErasure() {
        prefs.edit().putInt("rust_inference_backend",7).putString("rust_inference_cache","future").commit()
        assertEquals(RustInferenceWorkerBackend.AUTOMATIC,LocalInferencePreferences.backend(context))
        assertEquals(RustInferenceWorkerCache.DENSE,LocalInferencePreferences.cache(context))
        assertEquals(7,prefs.getInt("rust_inference_backend",0))
        assertEquals("future",prefs.getString("rust_inference_cache",null))
    }
    @Test fun explicitChoicesSurviveAutomaticDefault() {
        for (choice in RustInferenceWorkerBackend.entries.filter { it != RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON }) {
            prefs.edit().putString("rust_inference_backend",choice.name).commit()
            val before=prefs.all.toMap()
            assertEquals(choice,LocalInferencePreferences.backend(context))
            assertTrue(LocalInferencePreferences.visibleBackends(context).contains(choice))
            assertTrue(LocalInferencePreferences.visibleBackends(context).contains(RustInferenceWorkerBackend.AUTOMATIC))
            assertEquals(before,prefs.all)
        }
    }
    @Test fun experimentalChoicesHiddenByDefaultAndVisibilityDoesNotSwitchCompute() {
        assertFalse(LocalInferencePreferences.showVulkan(context))
        assertEquals(listOf(RustInferenceWorkerBackend.AUTOMATIC),LocalInferencePreferences.visibleBackends(context))
        LocalInferencePreferences.setShowVulkan(context,true)
        assertEquals(RustInferenceWorkerBackend.entries.filter { !DirectHexagonPolicy.usesEngine(it) },LocalInferencePreferences.visibleBackends(context))
        LocalInferencePreferences.setBackend(context,RustInferenceWorkerBackend.VULKAN)
        LocalInferencePreferences.setShowVulkan(context,false)
        assertEquals(RustInferenceWorkerBackend.VULKAN,LocalInferencePreferences.backend(context))
        assertTrue(LocalInferencePreferences.visibleBackends(context).contains(RustInferenceWorkerBackend.VULKAN))
    }
    @Test fun npuVisibilityIsIndependentAndNeverChangesTheBackend() {
        assertFalse(LocalInferencePreferences.showNpu(context))
        LocalInferencePreferences.setShowNpu(context,true)
        assertEquals(listOf(RustInferenceWorkerBackend.AUTOMATIC,RustInferenceWorkerBackend.QUALCOMM_NPU),LocalInferencePreferences.visibleBackends(context))
        assertEquals(RustInferenceWorkerBackend.AUTOMATIC,LocalInferencePreferences.backend(context))
        LocalInferencePreferences.setBackend(context,RustInferenceWorkerBackend.QUALCOMM_NPU)
        LocalInferencePreferences.setShowNpu(context,false)
        assertEquals(RustInferenceWorkerBackend.QUALCOMM_NPU,LocalInferencePreferences.backend(context))
        assertTrue(LocalInferencePreferences.visibleBackends(context).contains(RustInferenceWorkerBackend.QUALCOMM_NPU))
        assertFalse(LocalInferencePreferences.showVulkan(context))
    }
    @Test fun unknownBackendUsesAutomaticWithoutRewritingFutureValue() {
        prefs.edit().putString("rust_inference_backend","future").putBoolean("keep_ghost_mode",true).commit()
        val before=prefs.all.toMap()
        assertEquals(RustInferenceWorkerBackend.AUTOMATIC,LocalInferencePreferences.backend(context))
        assertEquals(listOf(RustInferenceWorkerBackend.AUTOMATIC),LocalInferencePreferences.visibleBackends(context))
        assertEquals(before,prefs.all)
    }
    @Test fun automaticAndManualCpuShareConcreteIdentityButKeepDistinctSavedChoices() {
        val raw=LocalInferencePreferences.backend(context)
        val requested=RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT,"/public/model.gguf","","/public/assets",raw)
        val concrete=LocalComputePolicy.resolve(requested,automaticModel=false,fusion=false)
        assertEquals(RustInferenceWorkerBackend.AUTOMATIC,raw)
        assertEquals(raw,LocalInferencePreferences.backend(context))
        assertNotEquals(concrete.backend,raw)
        LocalInferencePreferences.setBackend(context,RustInferenceWorkerBackend.CPU)
        assertNotEquals(raw,LocalInferencePreferences.backend(context))
        assertEquals(concrete,LocalComputePolicy.resolve(requested.copy(backend=LocalInferencePreferences.backend(context)),false,false))
        assertEquals(listOf(RustInferenceWorkerBackend.CPU,RustInferenceWorkerBackend.AUTOMATIC),LocalInferencePreferences.visibleBackends(context))
    }
    @Test fun quantSpecificVisibilityHidesOnlyUnsupportedRustChoices() {
        LocalInferencePreferences.setShowVulkan(context,true)
        val bonsai = LocalInferencePreferences.visibleBackends(context,RustInferenceWorkerProfile.BONSAI2_4B)
        assertTrue(RustInferenceWorkerBackend.CPU in bonsai)
        assertFalse(RustInferenceWorkerBackend.VULKAN in bonsai)
        val ultra = LocalInferencePreferences.visibleBackends(context,RustInferenceWorkerProfile.MAX_QUALITY)
        assertTrue(RustInferenceWorkerBackend.AUTOMATIC in ultra)
        assertFalse(RustInferenceWorkerBackend.CPU in ultra)
        assertFalse(RustInferenceWorkerBackend.VULKAN in ultra)
        assertTrue(prefs.getBoolean("show_vulkan_compute",false))
    }
    @Test fun computePanelFollowsFusionPreferenceAndDefaultBonsaiPrimary() {
        val selected = LocalModelCatalog.lfm3Vl2b
        assertSame(LocalModelCatalog.bonsai2, com.plasticbuild.ripple.ui.localComputeProfile(
            selected, fusion = true, preferredProfileId = "bonsai2_4b_q2", bonsaiPrimary = true, bonsaiInstalled = true))
        assertSame(LocalModelCatalog.ultraQuality, com.plasticbuild.ripple.ui.localComputeProfile(
            selected, fusion = true, preferredProfileId = "ultra_quality", bonsaiPrimary = true, bonsaiInstalled = true))
        assertSame(LocalModelCatalog.bonsai2, com.plasticbuild.ripple.ui.localComputeProfile(
            selected, fusion = true, preferredProfileId = null, bonsaiPrimary = true, bonsaiInstalled = true))
        assertSame(selected, com.plasticbuild.ripple.ui.localComputeProfile(
            selected, fusion = true, preferredProfileId = null, bonsaiPrimary = false, bonsaiInstalled = true))
        assertSame(selected, com.plasticbuild.ripple.ui.localComputeProfile(
            selected, fusion = false, preferredProfileId = "ultra_quality", bonsaiPrimary = true, bonsaiInstalled = true))
    }
    @Test fun malformedNpuVisibilityDoesNotEraseTheSavedValue() {
        prefs.edit().putString("show_npu_compute","future").commit()
        assertFalse(LocalInferencePreferences.showNpu(context))
        assertEquals("future",prefs.getString("show_npu_compute",null))
    }
    @Test fun retiredCachePreferencesAlwaysUseStandardWithoutWritingOrClearing() {
        for (legacy in listOf("TURBOQUANT3", "TURBOQUANT4", "turboquant_3", "turboquant_4", "DENSE", "future")) {
            prefs.edit().putString("rust_inference_cache",legacy)
                .putBoolean("keep_ghost_mode",true).putString("main_chat_id","synthetic-chat").commit()
            val before=prefs.all.toMap()
            assertEquals(legacy,RustInferenceWorkerCache.DENSE,LocalInferencePreferences.cache(context))
            assertEquals(legacy,before,prefs.all)
        }
        prefs.edit().putInt("rust_inference_cache",2).commit()
        val before=prefs.all.toMap()
        assertEquals(RustInferenceWorkerCache.DENSE,LocalInferencePreferences.cache(context))
        assertEquals(before,prefs.all)
    }
}
