package com.plasticbuild.ripple.ui

/** Resolve the captured original default once; failure never authorizes another destination. */
internal object CaptureInitialEngineSelection {
    enum class State { WAITING, READY, UNAVAILABLE }
    data class Resolution(val state: State, val engineName: String? = null)
    data class Candidate(val name: String, val enabled: Boolean)

    fun resolve(state: State, registrySettled: Boolean, registryLoaded: Boolean,
        preserveOwner: Boolean, hasUserWork: Boolean, initialOrder: List<String>,
        availableEngines: List<Candidate>, unpromotedBackgroundOwner: Boolean = false): Resolution {
        if (state != State.WAITING) return Resolution(state)
        // Automatic analysis is allowed to continue, but it is not a user choice
        // of the temporary destination. An explicit View/pick already sets READY.
        if (preserveOwner || (hasUserWork && !unpromotedBackgroundOwner)) return Resolution(State.READY)
        if (!registrySettled) return Resolution(State.WAITING)
        if (!registryLoaded) return Resolution(State.UNAVAILABLE)
        val eligible = availableEngines.filter { it.enabled }.map { it.name }.toSet()
        val selected = initialOrder.firstOrNull { it in eligible }
        return if (selected == null) Resolution(State.UNAVAILABLE) else Resolution(State.READY, selected)
    }
}
