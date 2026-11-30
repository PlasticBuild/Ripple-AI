package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Ordinary debug/QA (the unit-test variant) and release are built with GENIEX_ENABLED=false. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GenieXAvailabilityTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("circle_custom", 0)
    private val qwenDirectory = "/owned/local-vision/${RustInferenceNpuPolicy.DIRECTORY}"
    private val qwenNpu = RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT,
        "$qwenDirectory/${RustInferenceNpuPolicy.FILE}", "", qwenDirectory, RustInferenceWorkerBackend.QUALCOMM_NPU)
    private val liteRtDirectory = "/owned/local-vision/${LiteRtNpuPolicy.DIRECTORY}"
    private val liteRtNpu = RustInferenceWorkerModel(RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750,
        "$liteRtDirectory/${LiteRtNpuPolicy.FILE}", "", liteRtDirectory, RustInferenceWorkerBackend.QUALCOMM_NPU)
    @Before fun reset() { prefs.edit().clear().commit() }

    @Test fun ordinaryBuildsDoNotEnableGenieX() {
        assertFalse(BuildConfig.GENIEX_ENABLED)
        assertFalse(GenieXAvailability.enabled)
    }

    @Test fun retiredProviderNeverBecomesTheEffectiveFallback() {
        for (saved in LocalNpuProvider.entries) {
            assertEquals(LocalNpuProvider.GENIEX, GenieXAvailability.provider(saved, genieX = false))
            assertEquals(if(saved==LocalNpuProvider.LITERT_LM) LocalNpuProvider.GENIEX else saved, GenieXAvailability.provider(saved, genieX = true))
        }
    }

    @Test fun staleGenieXProviderIsIgnoredButNeverRewritten() {
        prefs.edit().putString("npu_provider", "GENIEX").putString("rust_inference_backend", "QUALCOMM_NPU").commit()
        val before = prefs.all.toMap()
        assertEquals(LocalNpuProvider.GENIEX, LocalInferencePreferences.npuProvider(app))
        assertEquals(LocalNpuProvider.GENIEX, LocalInferencePreferences.savedNpuProvider(app))
        // A disabled build cannot select GenieX; reading never rewrites the user's saved values.
        LocalInferencePreferences.setNpuProvider(app, LocalNpuProvider.GENIEX)
        assertEquals(before, prefs.all.toMap())
        assertEquals(RustInferenceWorkerBackend.QUALCOMM_NPU, LocalInferencePreferences.backend(app))
        // Retired LiteRT cannot be selected; the unrelated saved GenieX value stays untouched.
        LocalInferencePreferences.setNpuProvider(app, LocalNpuProvider.LITERT_LM)
        assertEquals(LocalNpuProvider.GENIEX, LocalInferencePreferences.savedNpuProvider(app))
    }

    @Test fun staleNpuBackendRunsTheSameGgufModelOnCpuAndLiteRtKeepsItsPairing() {
        // Without GenieX: the same Qwen GGUF model, never another model or provider, on Rust CPU.
        val resolved = LocalComputePolicy.resolve(qwenNpu, automaticModel = false, fusion = false, genieX = false)
        assertEquals(qwenNpu.copy(backend = RustInferenceWorkerBackend.CPU), resolved)
        RustInferenceWorkerProtocol.validate(resolved)
        assertTrue(LocalComputePolicy.unavailableNpu(qwenNpu, genieX = false))
        // Other GGUF profiles too, including the ordinary default path.
        for (profile in RustInferenceWorkerProfile.entries.filter { it != RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750 }) {
            val model = qwenNpu.copy(profile = profile, projector = if (profile.supportsImages) "/owned/projector.gguf" else "")
            assertEquals(RustInferenceWorkerBackend.CPU, LocalComputePolicy.resolve(model, false, false).backend)
        }
        // The captured provider is LiteRT-LM, so the CPU-resolved request still passes main-process pairing.
        LocalNpuPairing.requirePaired(resolved.profile, resolved.backend, GenieXAvailability.provider(LocalNpuProvider.GENIEX, false))
        // LiteRT-LM NPU is unaffected (manual only, exact pairing).
        assertEquals(liteRtNpu, LocalComputePolicy.resolve(liteRtNpu, false, false, genieX = false))
        assertFalse(LocalComputePolicy.unavailableNpu(liteRtNpu, genieX = false))
        LocalNpuPairing.requirePaired(liteRtNpu.profile, liteRtNpu.backend, LocalNpuProvider.LITERT_LM)
        RustInferenceWorkerProtocol.validate(liteRtNpu)
        // CPU, Vulkan and Automatic are unchanged by availability.
        for (backend in listOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.VULKAN, RustInferenceWorkerBackend.AUTOMATIC))
            assertEquals(LocalComputePolicy.resolve(qwenNpu.copy(backend = backend), false, false, genieX = true),
                LocalComputePolicy.resolve(qwenNpu.copy(backend = backend), false, false, genieX = false))
        // With GenieX explicitly enabled the original NPU request is kept.
        assertEquals(qwenNpu, LocalComputePolicy.resolve(qwenNpu, false, false, genieX = true))
    }

    @Test fun overlapExperimentIsOffWithoutGenieXAndItsSavedChoiceIsKept() {
        DeveloperOptions.setEnabled(app, true)
        prefs.edit().putBoolean(LocalHeterogeneousPreferences.KEY, true).commit()
        assertFalse(LocalHeterogeneousPreferences.enabled(app))
        LocalHeterogeneousPreferences.setEnabled(app, true)
        assertTrue(prefs.getBoolean(LocalHeterogeneousPreferences.KEY, false))
        prefs.edit().putBoolean(LocalHeterogeneousPreferences.KEY, false).commit()
        LocalHeterogeneousPreferences.setEnabled(app, true)
        assertFalse("A disabled build cannot turn the GenieX overlap on", prefs.getBoolean(LocalHeterogeneousPreferences.KEY, false))
        assertFalse(LocalHeterogeneousPreferences.enabled(app))
    }

    @Test fun wireOrdinalsAreUnchanged() {
        assertEquals(listOf(0, 1, 2, 3), RustInferenceWorkerBackend.entries.take(4).map { it.wireId })
        assertEquals(5, RustInferenceWorkerProfile.QWEN35_TEXT.ordinal)
        // Existing ordinals never move; Build 73 entries are appended after the LiteRT profile.
        assertEquals(RustInferenceWorkerProfile.MINICPM3.ordinal + 1, RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750.ordinal)
        assertEquals(RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750.ordinal + 1, RustInferenceWorkerProfile.LFM3_VL_2B.ordinal)
        assertEquals(RustInferenceWorkerProfile.entries.last(), RustInferenceWorkerProfile.MISTRAL03Q4)
        assertEquals(listOf(LocalNpuProvider.GENIEX, LocalNpuProvider.LITERT_LM), LocalNpuProvider.entries.take(2))
    }
}
