package com.plasticbuild.ripple

/** Source-policy inventory only. An admitted path is not a device or operation-placement result. */
internal enum class LocalNpuCatalogVisibility { ORDINARY, RETIRED, DEVELOPER }
internal enum class LocalNpuCatalogRoute { EXPERIMENTAL_GENIEX, EXPERIMENTAL_LITERT_LM, SAME_MODEL_CPU, UNSUPPORTED }
internal data class LocalNpuCapability(val profile: LocalModelProfile, val provider: LocalNpuProvider?,
    val visibility: LocalNpuCatalogVisibility) {
    val textPathAdmitted get() = provider != null
    // Neither current provider admits a projector or photo request.
    val imagePathAdmitted get() = false
    val runtimeVersion: String? get() = when (provider) {
        LocalNpuProvider.GENIEX -> GenieXRuntimePack.VERSION
        LocalNpuProvider.LITERT_LM -> "0.18.0"
        LocalNpuProvider.DIRECT_HEXAGON -> "b11856 diagnostic"
        null -> null
    }

    /** Mirrors current manual saved-NPU behavior; it never changes routing or preferences. */
    fun manualRoute(genieX: Boolean): LocalNpuCatalogRoute = when {
        provider == LocalNpuProvider.LITERT_LM -> LocalNpuCatalogRoute.EXPERIMENTAL_LITERT_LM
        !genieX && profile.files.all { it.name.endsWith(".gguf") } -> LocalNpuCatalogRoute.SAME_MODEL_CPU
        provider == LocalNpuProvider.GENIEX && genieX -> LocalNpuCatalogRoute.EXPERIMENTAL_GENIEX
        else -> LocalNpuCatalogRoute.UNSUPPORTED
    }
}

internal object LocalNpuCapabilities {
    /** Enumerate the real catalog rather than a second, drifting list of model IDs. */
    fun all(): List<LocalNpuCapability> = LocalModelCatalog.profiles.map(::of)

    fun of(profile: LocalModelProfile): LocalNpuCapability {
        val provider = when {
            matches(profile, RustInferenceNpuPolicy.PROFILE_ID, RustInferenceNpuPolicy.DIRECTORY,
                RustInferenceNpuPolicy.DIRECTORY.removePrefix("qwen35-08b-q4-0-text-"),
                RustInferenceNpuPolicy.FILE, RustInferenceNpuPolicy.BYTES, RustInferenceNpuPolicy.SHA,
                "unsloth/Qwen3.5-0.8B-GGUF") -> LocalNpuProvider.GENIEX
            LocalModelCatalog.profiles.any { it.id == profile.id } && matches(profile, LiteRtNpuPolicy.PROFILE_ID, LiteRtNpuPolicy.DIRECTORY, LiteRtNpuPolicy.REVISION,
                LiteRtNpuPolicy.FILE, LiteRtNpuPolicy.BYTES, LiteRtNpuPolicy.SHA,
                LiteRtNpuPolicy.REPOSITORY) -> LocalNpuProvider.LITERT_LM
            else -> null
        }
        return LocalNpuCapability(profile, provider, when {
            profile.developerOnly -> LocalNpuCatalogVisibility.DEVELOPER
            LocalModelCatalog.retiredFromChoices(profile) -> LocalNpuCatalogVisibility.RETIRED
            else -> LocalNpuCatalogVisibility.ORDINARY
        })
    }

    private fun matches(profile: LocalModelProfile, id: String, directory: String, revision: String,
        name: String, bytes: Long, sha: String, repository: String): Boolean =
        profile.id == id && profile.directoryName == directory && profile.revision == revision &&
            !profile.supportsImages && !profile.automaticEligible && profile.files.singleOrNull()?.let {
                it.name == name && it.size == bytes && it.sha256 == sha &&
                    it.url == "https://huggingface.co/$repository/resolve/$revision/$name"
            } == true

    /** Developer model controls remain absent in ordinary/release builds. */
    fun genieXControlsAvailable(capability: LocalNpuCapability, genieX: Boolean, supportedDevice: Boolean) =
        genieX && supportedDevice && capability.provider == LocalNpuProvider.GENIEX
}
