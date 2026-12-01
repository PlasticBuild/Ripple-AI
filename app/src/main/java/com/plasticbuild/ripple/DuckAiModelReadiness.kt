package com.plasticbuild.ripple

/** Wait for the initial picker to hydrate before consuming the one model-open attempt. */
internal object DuckAiModelReadiness {
    const val HYDRATION_WAIT_MS = 15_000L
    enum class Decision { PROCEED, WAIT, TIMED_OUT }

    /**
     * Only used after a valid strict probe: duplicate pickers are rejected by that probe,
     * and a nonblank model label implies exactly one visible picker. Actions still verify
     * the document and exact controls immediately before clicking or sending.
     */
    fun decide(
        modelLabel: String,
        retainedModelVerified: Boolean,
        modelPreparationStarted: Boolean,
        elapsedMillis: Long
    ): Decision {
        // A verified follow-up or an action already in progress uses its existing guards.
        if (retainedModelVerified || modelPreparationStarted) return Decision.PROCEED
        if (elapsedMillis < 0 || elapsedMillis >= HYDRATION_WAIT_MS) return Decision.TIMED_OUT
        return if (modelLabel.isNotBlank()) Decision.PROCEED else Decision.WAIT
    }
}
