package com.plasticbuild.ripple

/** Manual admission estimates; available memory is not measured reclaimable model RAM. */
internal object LocalTextModelAdmission {
    private const val MIB = 1024L * 1024L
    private const val WARM_FLOOR = 512L * MIB
    internal enum class Reason { READY, TEXT_REQUIRED, LOW_MEMORY, HOT, UNKNOWN_ESTIMATE, UNKNOWN_MEMORY, INSUFFICIENT_MEMORY }
    internal data class Decision(val reason: Reason, val availableBytes: Long?, val requiredBytes: Long?, val sameModel: Boolean,
        val coldRequiredBytes: Long?, val lowMemory: Boolean, val thermalStatus: Int) {
        val accepted get() = reason == Reason.READY
        fun message(): String {
            val why = when (reason) {
                Reason.READY -> "Ready"
                Reason.TEXT_REQUIRED -> "This model requires a text request without photos"
                Reason.LOW_MEMORY -> "Android reports low memory"
                Reason.HOT -> "The phone is too hot for this model"
                Reason.UNKNOWN_ESTIMATE -> "This model has no valid memory estimate"
                Reason.UNKNOWN_MEMORY -> "Available memory could not be read"
                Reason.INSUFFICIENT_MEMORY -> "Not enough free memory for this model"
            }
            val available = availableBytes?.let { "${it / MIB} MiB" } ?: "unknown"
            val required = requiredBytes?.let { "${(it + MIB - 1) / MIB} MiB" } ?: "unknown"
            val mode = if (sameModel) "same-model warm" else "cold-load"
            return "$why (available $available; $mode reserve $required; thermal $thermalStatus; Android low-memory $lowMemory). Choose a smaller model, remove photos, or try again after the phone cools."
        }
    }
    fun accepts(profile: LocalModelProfile, task: LocalModelTask, resources: LocalDeviceResources): Boolean =
        evaluate(profile, task, resources).accepted

    fun evaluate(profile: LocalModelProfile, task: LocalModelTask, resources: LocalDeviceResources,
        verifiedResident: Boolean = false): Decision {
        val minimum = profile.minimumMemoryMiB?.takeIf { it in 1..(Long.MAX_VALUE / MIB) }?.times(MIB)
        val same = verifiedResident && LocalModelCatalog.profiles.any { it === profile } && !profile.supportsImages
        val required = minimum?.let {
            // Already-loaded pinned file bytes reduce the estimate, never Android's measured usage.
            if (same) (it - profile.totalBytes.coerceIn(0L, it)).coerceAtLeast(WARM_FLOOR) else it
        }
        val reason = when {
            profile.supportsImages || task == LocalModelTask.VISION -> Reason.TEXT_REQUIRED
            resources.lowMemory -> Reason.LOW_MEMORY
            resources.thermalStatus >= 3 -> Reason.HOT
            required == null -> Reason.UNKNOWN_ESTIMATE
            resources.availableBytes == null || resources.availableBytes <= 0L -> Reason.UNKNOWN_MEMORY
            resources.availableBytes < required -> Reason.INSUFFICIENT_MEMORY
            else -> Reason.READY
        }
        return Decision(reason, resources.availableBytes, required, same, minimum, resources.lowMemory, resources.thermalStatus)
    }
}
