package com.plasticbuild.ripple

/** Saved compute policy resolves before PREPARE or GENERATE; manual support checks stay in the protocol. */
internal object LocalComputePolicy {
    /**
     * Without GenieX, Qualcomm NPU means the LiteRT-LM provider, which runs only its own .litertlm profile.
     * Any other (GGUF) model with a saved NPU backend runs that same model on Rust CPU: never another model
     * or provider, and the saved backend preference is not rewritten.
     */
    fun resolve(model: RustInferenceWorkerModel, automaticModel: Boolean, fusion: Boolean,
        genieX: Boolean = GenieXAvailability.enabled,
        automaticBackend: RustInferenceWorkerBackend = RustInferenceWorkerBackend.CPU,
        directHexagon: Boolean = BuildConfig.DIRECT_HEXAGON_ENABLED): RustInferenceWorkerModel =
        model.copy(backend = if (model.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) {
            DirectHexagonPolicy.requireEnabled(directHexagon); DirectHexagonPolicy.catalog(model); model.backend
        } else if (model.backend == RustInferenceWorkerBackend.AUTOMATIC)
            if (model.profile.supportsRustCpu.not() && directHexagon && runCatching {
                    DirectHexagonPolicy.catalog(model.copy(backend = RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
                }.isSuccess) RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
            else if (automaticBackend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON && directHexagon &&
                model.cache == RustInferenceWorkerCache.DENSE && runCatching {
                    DirectHexagonPolicy.catalog(model.copy(backend = RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
                }.isSuccess) RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
            else if (automaticBackend == RustInferenceWorkerBackend.VULKAN && model.profile.supportsVulkan)
                RustInferenceWorkerBackend.VULKAN else RustInferenceWorkerBackend.CPU
        else if (unavailableNpu(model, genieX)) RustInferenceWorkerBackend.CPU
        else RustInferenceNpuPolicy.effectiveBackend(model.backend, automaticModel, fusion))

    /** Initial Automatic default for Bonsai only; later timing and resource decisions keep their existing path. */
    fun automaticDefault(model: RustInferenceWorkerModel, directAvailable: Boolean): RustInferenceWorkerBackend {
        if (model.backend != RustInferenceWorkerBackend.AUTOMATIC ||
            model.profile != RustInferenceWorkerProfile.BONSAI2_4B || !directAvailable)
            return RustInferenceWorkerBackend.CPU
        val candidate = model.copy(backend = RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
        return if (runCatching { DirectHexagonPolicy.catalog(candidate) }.isSuccess)
            RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON else RustInferenceWorkerBackend.CPU
    }

    fun unavailableNpu(model: RustInferenceWorkerModel, genieX: Boolean = GenieXAvailability.enabled) = !genieX &&
        model.backend == RustInferenceWorkerBackend.QUALCOMM_NPU && model.profile != RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750
}
