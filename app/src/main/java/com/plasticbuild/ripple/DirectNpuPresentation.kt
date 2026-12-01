package com.plasticbuild.ripple

/** Presentation only. Runtime model, resource and DSP evidence gates remain authoritative. */
internal object DirectNpuPresentation {
    fun catalogCompatible(profile: LocalModelProfile): Boolean =
        LocalModelCatalog.profiles.any { it === profile } && !profile.developerOnly &&
            profile.files.isNotEmpty() && profile.files.all { it.name.endsWith(".gguf") } &&
            !DirectHexagonPolicy.newerArchitecture(profile)
    fun summary(profile: LocalModelProfile, enabled: Boolean, supported: Boolean, qualified: Boolean): String {
        if(!enabled)return "Direct Hexagon is disabled in this build."
        if(!catalogCompatible(profile))return "This artifact is not a Direct Hexagon GGUF model."
        if(!supported)return "Direct Hexagon requires a supported SM8750 ARM64 phone."
        val phase=if(qualified) "Direct Hexagon language path." else "Diagnostic Direct Hexagon language path."
        val vision=if(profile.supportsImages) " Photos use CPU encoding." else " Text-only model."
        return phase+vision+" Completed replies require verified NPU language execution; there is no CPU language fallback."
    }
}
