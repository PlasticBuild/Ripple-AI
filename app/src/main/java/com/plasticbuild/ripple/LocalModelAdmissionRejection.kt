package com.plasticbuild.ripple

/** Request-local facts only: no model identifier, path, prompt, conversation or persisted last-error state. */
internal data class LocalModelAdmissionRejection(
    val reason: Reason, val installedPacks: Int, val availableBytes: Long? = null,
    val requiredBytes: Long? = null, val thermalStatus: Int? = null, val sameModelWarm: Boolean = false,
    val afterIdleRelease: Boolean = false,
) {
    enum class Reason { FUSION_NEEDS_PACKS, NO_ELIGIBLE_PACKS, SELECTED_PACK_MISSING,
        SEVERE_HEAT, UNKNOWN_MEMORY, INSUFFICIENT_MEMORY, UNAVAILABLE }

    fun message(): String = when (reason) {
        Reason.FUSION_NEEDS_PACKS -> "Fusion needs at least ${LocalModelCatalog.MIN_FUSION_MODELS} installed chat and photo packs ($installedPacks available)."
        Reason.NO_ELIGIBLE_PACKS -> "No compatible Local AI chat and photo pack is installed. Check model settings."
        Reason.SELECTED_PACK_MISSING -> "The selected Local AI pack is missing or unavailable. Check model settings."
        Reason.SEVERE_HEAT -> "Android reports severe heat (thermal status $thermalStatus). Wait for the phone to cool down."
        Reason.UNKNOWN_MEMORY -> "Android could not report available RAM for the installed Local AI packs. Try again."
        Reason.INSUFFICIENT_MEMORY -> "Not enough available RAM for the installed Local AI packs (available ${availableBytes?.div(MIB)} MiB; smallest ${if (sameModelWarm) "same-model warm" else "cold-load"} requirement ${requiredBytes?.let { (it + MIB - 1) / MIB }} MiB)." +
            (if (afterIdleRelease) " Measured after releasing the idle local model." else "")
        Reason.UNAVAILABLE -> "The installed Local AI packs are unavailable for this request. Check model settings and try again."
    }

    private companion object { const val MIB = 1024L * 1024L }
}
