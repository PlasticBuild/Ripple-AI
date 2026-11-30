package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class RustInferenceNpuPolicyTest {
    private fun model() = RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT,
        "/owned/local-vision/${RustInferenceNpuPolicy.DIRECTORY}/${RustInferenceNpuPolicy.FILE}", "",
        "/owned/local-vision/${RustInferenceNpuPolicy.DIRECTORY}", RustInferenceWorkerBackend.QUALCOMM_NPU)
    private fun request() = model().let { RustInferenceWorkerRequest(it.profile, it.model, it.projector, it.originalAssets,
        "literal system", listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "public question")),
        sampler = RustInferenceWorkerSampler(presencePenalty = 0f), backend = it.backend) }

    @Test fun oldWireIdsRemainExactAndOnlyNpuAutomaticOrFusionUsesCpu() {
        assertEquals(listOf(0, 1, 2, 3), RustInferenceWorkerBackend.entries.take(4).map { it.wireId })
        assertEquals(listOf("cpu", "automatic", "vulkan", "qualcomm_npu"), RustInferenceWorkerBackend.entries.take(4).map { it.nativeId })
        for (saved in RustInferenceWorkerBackend.entries) for (automatic in listOf(false, true)) for (fusion in listOf(false, true)) {
            val expected = if (saved == RustInferenceWorkerBackend.QUALCOMM_NPU && (automatic || fusion)) RustInferenceWorkerBackend.CPU else saved
            assertEquals(expected, RustInferenceNpuPolicy.effectiveBackend(saved, automatic, fusion))
        }
    }

    @Test fun backendTransitionsRequireDeathOnlyAcrossNpuBoundary() {
        for (before in RustInferenceWorkerBackend.entries) for (after in RustInferenceWorkerBackend.entries) {
            assertEquals(before != after && RustInferenceWorkerBackend.QUALCOMM_NPU in listOf(before, after),
                RustInferenceNpuPolicy.requiresFreshWorker(before, after))
        }
        assertFalse(RustInferenceNpuPolicy.requiresFreshWorker(null, RustInferenceWorkerBackend.QUALCOMM_NPU))
    }

    @Test fun onlyExactPinnedManagedTextDescriptorAndNoPhotosAreAdmitted() {
        val good = request()
        assertEquals(good, RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(good)))
        assertEquals(model(), RustInferenceWorkerProtocol.decodePrepare(RustInferenceWorkerProtocol.encodePrepare(model())))
        listOf(model().copy(profile = RustInferenceWorkerProfile.FAST), model().copy(projector = "/owned/projector.gguf"),
            model().copy(model = model().model.replace("Q4_0", "Q4_K_M")),
            model().copy(model = model().model.replace(RustInferenceNpuPolicy.DIRECTORY, "imported")),
            model().copy(originalAssets = "/owned/metadata")).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encodePrepare(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encode(good.copy(messages = listOf(
            RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "photo", listOf(RustInferenceWorkerImage(1, 1, byteArrayOf(0, 0, 0))))))) }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerNativeJson.load(model()) }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerNativeJson.generate(good) }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceNpuPolicy.validatePin(RustInferenceNpuPolicy.BYTES - 1, RustInferenceNpuPolicy.SHA) }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceNpuPolicy.validatePin(RustInferenceNpuPolicy.BYTES, "0".repeat(64)) }
        RustInferenceNpuPolicy.validatePin(RustInferenceNpuPolicy.BYTES, RustInferenceNpuPolicy.SHA)
    }

    @Test fun npuSamplerKeepsUserChoicesAndRefusesUnsupportedZerosOrTruncation() {
        val original = RustInferenceWorkerSampler(0.7f, 40, 0.8f, 1.12f, 0.25f, 42)
        for (backend in RustInferenceWorkerBackend.entries) {
            val mapped = RustInferenceNpuPolicy.sampler(backend, original)
            assertEquals(if (backend == RustInferenceWorkerBackend.QUALCOMM_NPU) original.copy(presencePenalty = 0f) else original, mapped)
        }
        val good = request().copy(sampler = original.copy(presencePenalty = 0f))
        RustInferenceNpuPolicy.validate(good)
        listOf(good.copy(sampler = good.sampler.copy(temperature = 0f)), good.copy(sampler = good.sampler.copy(seed = 0)),
            good.copy(sampler = good.sampler.copy(seed = Int.MAX_VALUE.toLong() + 1)), good.copy(sampler = good.sampler.copy(topK = 1001)),
            good.copy(sampler = original), good.copy(maxOutputTokens = 513)).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encode(bad) }
        }
        assertEquals(0.05f, RustInferenceNpuPolicy.MIN_P, 0f)
    }
}
