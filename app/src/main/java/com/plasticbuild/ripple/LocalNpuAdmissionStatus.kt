package com.plasticbuild.ripple

/** Settings preview only. Worker validation and request diagnostics remain authoritative. */
internal enum class LocalNpuAdmissionRoute { OTHER_COMPUTE, AUTOMATIC_COMPUTE, SAME_MODEL_CPU, BLOCKED, EXPERIMENTAL_TEXT }
internal enum class LocalNpuAdmissionReason {
    CPU_SELECTED, VULKAN_SELECTED, AUTOMATIC_COMPUTE, LITERT_REQUIRES_NPU,
    GENIEX_NOT_IN_BUILD, AUTOMATIC_MODEL, FUSION, UNSUPPORTED_DEVICE,
    MODEL_NOT_ADMITTED, PROVIDER_MISMATCH, MODEL_NOT_INSTALLED, RUNTIME_NOT_DETECTED,
    EXACT_EXPERIMENTAL_TEXT,
}

internal data class LocalNpuAdmissionStatus(
    val route: LocalNpuAdmissionRoute,
    val reason: LocalNpuAdmissionReason,
    val sourceProvider: LocalNpuProvider?,
) {
    /** Eligibility is not an observed backend, integrity verification, placement result or speed claim. */
    val explicitNpuSelectionEligible: Boolean get() = route == LocalNpuAdmissionRoute.EXPERIMENTAL_TEXT
    val operationPlacementProven: Boolean get() = false
}

internal object LocalNpuAdmission {
    /**
     * Mirrors the existing routing/refusal boundaries without loading a model, writing preferences,
     * changing provider, or admitting another artifact. Files detected by settings still require
     * the worker's full hashes, resource admission and request/modality validation.
     */
    fun preview(capability: LocalNpuCapability, requestedBackend: RustInferenceWorkerBackend,
        requestedProvider: LocalNpuProvider, genieX: Boolean, supportedDevice: Boolean,
        automaticModel: Boolean, fusion: Boolean, modelInstalled: Boolean,
        runtimeDetected: Boolean): LocalNpuAdmissionStatus {
        fun status(route: LocalNpuAdmissionRoute, reason: LocalNpuAdmissionReason) =
            LocalNpuAdmissionStatus(route, reason, capability.provider)
        if (capability.profile.id == LiteRtNpuPolicy.PROFILE_ID && LocalModelCatalog.profiles.none { it.id == capability.profile.id })
            return status(LocalNpuAdmissionRoute.BLOCKED, LocalNpuAdmissionReason.MODEL_NOT_ADMITTED)
        if (capability.provider == LocalNpuProvider.LITERT_LM && requestedBackend != RustInferenceWorkerBackend.QUALCOMM_NPU)
            return status(LocalNpuAdmissionRoute.BLOCKED, LocalNpuAdmissionReason.LITERT_REQUIRES_NPU)
        if (requestedBackend == RustInferenceWorkerBackend.AUTOMATIC)
            return status(LocalNpuAdmissionRoute.AUTOMATIC_COMPUTE, LocalNpuAdmissionReason.AUTOMATIC_COMPUTE)
        if (requestedBackend != RustInferenceWorkerBackend.QUALCOMM_NPU)
            return status(LocalNpuAdmissionRoute.OTHER_COMPUTE, if (requestedBackend == RustInferenceWorkerBackend.VULKAN)
                LocalNpuAdmissionReason.VULKAN_SELECTED else LocalNpuAdmissionReason.CPU_SELECTED)
        // The current release fallback preserves the same GGUF before provider/model NPU checks.
        if (!genieX && capability.provider != LocalNpuProvider.LITERT_LM)
            return status(LocalNpuAdmissionRoute.SAME_MODEL_CPU, LocalNpuAdmissionReason.GENIEX_NOT_IN_BUILD)
        if (automaticModel || fusion) {
            val route = if (capability.provider == LocalNpuProvider.LITERT_LM) LocalNpuAdmissionRoute.BLOCKED
                else LocalNpuAdmissionRoute.SAME_MODEL_CPU
            return status(route, if (fusion) LocalNpuAdmissionReason.FUSION else LocalNpuAdmissionReason.AUTOMATIC_MODEL)
        }
        if (!supportedDevice) return status(LocalNpuAdmissionRoute.BLOCKED, LocalNpuAdmissionReason.UNSUPPORTED_DEVICE)
        if (capability.provider == null) return status(LocalNpuAdmissionRoute.BLOCKED, LocalNpuAdmissionReason.MODEL_NOT_ADMITTED)
        if (capability.provider != requestedProvider) return status(LocalNpuAdmissionRoute.BLOCKED, LocalNpuAdmissionReason.PROVIDER_MISMATCH)
        if (!modelInstalled) return status(LocalNpuAdmissionRoute.BLOCKED, LocalNpuAdmissionReason.MODEL_NOT_INSTALLED)
        if (!runtimeDetected) return status(LocalNpuAdmissionRoute.BLOCKED, LocalNpuAdmissionReason.RUNTIME_NOT_DETECTED)
        return status(LocalNpuAdmissionRoute.EXPERIMENTAL_TEXT, LocalNpuAdmissionReason.EXACT_EXPERIMENTAL_TEXT)
    }
}
