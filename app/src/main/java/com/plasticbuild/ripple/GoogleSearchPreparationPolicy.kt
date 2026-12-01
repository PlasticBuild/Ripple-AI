package com.plasticbuild.ripple

/** Hidden Google work uses the explicit screen-preparation permission, never a prior tab selection. */
internal object GoogleSearchPreparationPolicy {
    data class State(
        val enabled: Boolean, val localOnly: Boolean, val ghost: Boolean, val passiveAllowed: Boolean,
        val resumed: Boolean, val expanded: Boolean, val typing: Boolean, val linkedPage: Boolean,
        val settling: Boolean, val selectionCurrent: Boolean, val googleEnabled: Boolean, val consented: Boolean,
    )
    fun allowsBackground(value: State): Boolean = value.enabled && !value.localOnly && !value.ghost && value.passiveAllowed &&
        value.resumed && value.expanded && !value.typing && !value.linkedPage && !value.settling &&
        value.selectionCurrent && value.googleEnabled && value.consented

    /** The selected ordinary browser remains interactive; only an owned Google page may prepare while hidden. */
    fun mayUseView(selected: Boolean, google: Boolean, ownerCurrent: Boolean, backgroundAllowed: Boolean): Boolean =
        if (google) ownerCurrent && (selected || backgroundAllowed) else selected
}
