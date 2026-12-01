package com.plasticbuild.ripple

internal data class ActivationHealthSnapshot(
    val connected: Boolean = false,
    val configuredAreas: Int = 0,
    val matchingAreas: Int = 0,
    val attachedWindows: Int = 0,
    val captureSuppressed: Boolean = false,
    val screenAvailable: Boolean = true,
    val capturePending: Boolean = false,
)
internal enum class ReliabilityAction { NONE, ACCESSIBILITY, ACTIVATION, NETWORK, PROVIDERS }
internal data class ReliabilityFinding(val title: String, val detail: String, val action: ReliabilityAction = ReliabilityAction.NONE)

/** A read-only projection. Never reconnects services, changes preferences or launches a request. */
internal object ReliabilityStatus {
    fun activation(state: ActivationHealthSnapshot): ReliabilityFinding = when {
        !state.connected -> ReliabilityFinding("Accessibility disconnected", "Android has not connected Ripple's accessibility service. Open Accessibility settings and enable Ripple; if already enabled, turn it off and on.", ReliabilityAction.ACCESSIBILITY)
        !state.screenAvailable -> ReliabilityFinding("Activation paused for the screen", "Capture is unavailable while the screen is locked or its session is dismissed. Unlock the phone and return to the screen you want to capture.")
        state.capturePending -> ReliabilityFinding("Screen capture in progress", "Ripple is waiting for the current capture. Existing activation controls resume when it completes.")
        state.captureSuppressed -> ReliabilityFinding("Activation intentionally paused", "A capture, picker or other protected interaction owns the screen. Close it to use the activation area again.")
        state.configuredAreas == 0 -> ReliabilityFinding("No activation area", "Add an activation area to use the navigation-bar gesture.", ReliabilityAction.ACTIVATION)
        state.matchingAreas == 0 -> ReliabilityFinding("No area for this display", "Saved areas do not match the current display or orientation. Review activation-area placement.", ReliabilityAction.ACTIVATION)
        state.attachedWindows < state.matchingAreas -> ReliabilityFinding("Activation window missing", "Accessibility is connected, but an expected activation area is not attached. Reopen Ripple to request its existing recovery, then recheck status.", ReliabilityAction.ACTIVATION)
        else -> ReliabilityFinding("Activation areas attached", "${state.attachedWindows} activation area(s) are attached. This confirms window state; a physical gesture still checks touch behavior.")
    }
    fun network(state: ConnectivitySnapshot): ReliabilityFinding = when {
        state.internet == false -> ReliabilityFinding("Offline", "Android reports no internet-capable active connection. Installed local tools can still work.", ReliabilityAction.NETWORK)
        state.validated == true -> ReliabilityFinding("Network validated by Android", "A network is available. This does not confirm a particular agent's sign-in or service availability.")
        else -> ReliabilityFinding("Network not verified", "Android has not confirmed internet access. No probe or test request has been sent.", ReliabilityAction.NETWORK)
    }
}
