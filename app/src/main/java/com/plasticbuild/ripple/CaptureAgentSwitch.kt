package com.plasticbuild.ripple

/** A pending switch is tied to one visible source and one immutable capture revision.
 * Prepared initial answers do not count as user conversation and need no transfer choice.
 */
internal data class CaptureAgentSwitch(val sourceUrl: String?, val sourceEngine: String,
    val targetEngine: String, val captureRevision: Int,
    val nativeHold: LumoConversation.AgentSwitchHold? = null,
    val googleHold: GoogleAiSearchState.SwitchHold? = null) {
    fun current(url: String?, engine: String, revision: Int): Boolean =
        sourceUrl == url && sourceEngine == engine && captureRevision == revision
}

internal object CaptureAgentSwitchPolicy {
    fun requiresChoice(sourceEngine: String, targetEngine: String, hasFollowup: Boolean): Boolean =
        sourceEngine != targetEngine && hasFollowup
}
