package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LocalHeterogeneousPolicyTest {
    private fun accepts(enabled: Boolean = true, automatic: Boolean = true, fusion: Boolean = false,
        localTasking: Boolean = true, originalLocal: Boolean = true, answer: Boolean = true, main: Boolean = true,
        thinking: Boolean = false, ghost: Boolean = false, personalize: Boolean = false, visual: Boolean = false,
        history: List<LumoMessage> = listOf(LumoMessage("user", "Explain how fractions work.")), system: String = "Answer honestly.") =
        LocalHeterogeneousPolicy.eligible(enabled, automatic, fusion, localTasking, originalLocal, answer, main,
            thinking, ghost, personalize, visual, history, system)

    @Test fun onlyExplicitFreshPlainLocalAutomaticAnswerCanUseTheException() {
        assertTrue(accepts())
        assertFalse(accepts(enabled = false)); assertFalse(accepts(automatic = false)); assertFalse(accepts(fusion = true))
        assertFalse(accepts(localTasking = false)); assertFalse(accepts(originalLocal = false)); assertFalse(accepts(answer = false))
        assertFalse(accepts(main = false)); assertFalse(accepts(thinking = true)); assertFalse(accepts(ghost = true))
        assertFalse(accepts(personalize = true)); assertFalse(accepts(visual = true))
        assertFalse(accepts(history = listOf(LumoMessage("assistant", "Earlier private answer."), LumoMessage("user", "Explain."))))
        assertFalse(accepts(history = listOf(LumoMessage("user", "x".repeat(2049)))))
        assertFalse(accepts(system = "x".repeat(4096)))
        assertFalse(accepts(history = listOf(LumoMessage("user", "Quoted selection.", selectedTextReference = true))))
        assertFalse(accepts(history = listOf(LumoMessage("user", "Regenerate.", responseRegeneration = true))))
    }

    @Test fun ordinaryHomePersonalizationPermissionNeedsProofThatNoPrivateContextWasAdded() {
        val history = listOf(LumoMessage("user", "Explain fractions."))
        val prompt = "Preserved custom instructions."
        assertTrue(LocalHeterogeneousPolicy.unextendedInput(history, prompt, SnapshotContextInput(history, prompt)))
        assertFalse(LocalHeterogeneousPolicy.unextendedInput(history, prompt,
            SnapshotContextInput(history, prompt + "\nSaved user memory reference")))
        assertFalse(LocalHeterogeneousPolicy.unextendedInput(history, prompt,
            SnapshotContextInput(listOf(LumoMessage("user", "Cached photo reference", displayText = null)) + history, prompt)))
        assertFalse(LocalHeterogeneousPolicy.unextendedInput(history, prompt,
            SnapshotContextInput(history, "Changed custom instructions.")))
    }

    @Test fun unknownPressureHeatBatteryAndBackgroundRefuseBeforeAnyLoad() {
        val safe = LocalDeviceResources(LocalHeterogeneousPolicy.MIN_AVAILABLE_BYTES, false, true, 90, false, 0, true)
        assertTrue(LocalHeterogeneousPolicy.resourcesAllow(safe))
        for (bad in listOf(safe.copy(availableBytes = null), safe.copy(availableBytes = safe.availableBytes!! - 1),
            safe.copy(lowMemory = true), safe.copy(thermalStatus = 2), safe.copy(interactive = false),
            safe.copy(powerSave = true), safe.copy(charging = false, batteryPercent = 19)))
            assertFalse(LocalHeterogeneousPolicy.resourcesAllow(bad))
        assertTrue(LocalHeterogeneousPolicy.resourcesRemainSafe(safe.copy(availableBytes = LocalHeterogeneousPolicy.MIN_REMAINING_BYTES)))
        assertFalse(LocalHeterogeneousPolicy.resourcesRemainSafe(safe.copy(availableBytes = LocalHeterogeneousPolicy.MIN_REMAINING_BYTES - 1)))
        assertFalse(LocalHeterogeneousPolicy.resourcesRemainSafe(safe.copy(lowMemory = true)))
    }

    @Test fun taskerEndpointCannotBecomeAnAnswerVisionPrepareOrDifferentBackend() {
        val good = RustInferenceWorkerRequest(RustInferenceWorkerProfile.BALANCED, "/owned/model", "/owned/projector", "/owned/assets",
            LocalTaskRouter.SYSTEM, listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "Explain fractions.")), 32,
            outputMode = RustInferenceWorkerOutputMode.TASK_ROUTE)
        RustInferenceExperimentTasker.validateShape(good, 12000)
        // The installed MiniCPM5 text pack is an admitted tasker profile on the same fixed shape.
        RustInferenceExperimentTasker.validateShape(good.copy(profile = RustInferenceWorkerProfile.MINICPM5, projector = ""), 12000)
        for (bad in listOf(good.copy(outputMode = RustInferenceWorkerOutputMode.NONE), good.copy(system = "Answer the user."), good.copy(maxOutputTokens = 128),
            good.copy(profile = RustInferenceWorkerProfile.QWEN35_TEXT), good.copy(backend = RustInferenceWorkerBackend.QUALCOMM_NPU),
            good.copy(enableThinking = true), good.copy(sampler = good.sampler.copy(temperature = 1f)),
            good.copy(messages = good.messages + good.messages), good.copy(messages = listOf(good.messages.single().copy(
                images = listOf(RustInferenceWorkerImage(1, 1, byteArrayOf(0, 0, 0))))))))
            assertTrue(runCatching { RustInferenceExperimentTasker.validateShape(bad, 12000) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { RustInferenceExperimentTasker.validateShape(good, 12001) }.isFailure)
    }
}
