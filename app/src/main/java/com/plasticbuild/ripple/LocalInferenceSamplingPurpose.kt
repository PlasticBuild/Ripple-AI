package com.plasticbuild.ripple

/** Explicit trusted utility intent, independent of prompt text and model-routing task. */
internal enum class LocalInferenceSamplingPurpose {
    ORDINARY, SCREEN_UTILITY;

    val eligibleForUserComputeEvidence: Boolean get() = this == ORDINARY

    fun sampler(backend: RustInferenceWorkerBackend, original: RustInferenceWorkerSampler): RustInferenceWorkerSampler =
        if (this == SCREEN_UTILITY && backend in setOf(RustInferenceWorkerBackend.CPU,
                RustInferenceWorkerBackend.VULKAN, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
            original.copy(temperature = 0f, seed = 1L)
        else original
}
