package com.plasticbuild.ripple

import java.lang.ref.WeakReference
import java.util.UUID

internal enum class BraveTextDelivery { GET, FORM }

/** Ripple policy only, not an asserted website URL limit. Includes all approved history/tool guidance. */
internal object BraveTextDeliveryPolicy {
    const val FORM_URL_BYTES = 7000
    fun choose(prompt: String, hasImage: Boolean): BraveTextDelivery =
        if (!hasImage && AskBraveBrowser.textUrl(prompt).toByteArray(Charsets.UTF_8).size >= FORM_URL_BYTES)
            BraveTextDelivery.FORM else BraveTextDelivery.GET
}

internal data class BraveTextFormRoundProof(val rounds: Int, val userBubbles: Int, val exactQuestions: Int,
    val nonemptyQuestions: Int, val visibleQuestions: Int, val documentMarked: Boolean,
    val uniqueOwnedRound: Boolean, val activationPresent: Boolean, val attachmentsAbsent: Boolean) {
    fun eligible(): Boolean = listOf(rounds, userBubbles, exactQuestions, nonemptyQuestions, visibleQuestions).all { it == 1 } &&
        documentMarked && uniqueOwnedRound && activationPresent && attachmentsAbsent
}

/** One request owns at most one possibly-submitting field mutation. It cannot rebind/replay a page. */
internal class BraveTextFormState {
    val documentMarker = "__rippleForm_" + UUID.randomUUID().toString().replace("-", "")
    private var bound = false
    private var owner = WeakReference<Any>(null)
    var fillClaimed = false; private set
    var fillAcknowledged = false; private set
    var exactFieldAcknowledged = false; private set
    var initiallyEmpty = false; private set
    var activated = false; private set
    var manualReadingOnly = false; private set
    fun owns(view: Any): Boolean = bound && owner.get() === view
    fun bind(view: Any): Boolean {
        if (bound) return owns(view)
        if (fillClaimed || activated) return false
        owner = WeakReference(view); bound = true; return true
    }
    fun claimFill(view: Any): Boolean {
        if (!owns(view) || fillClaimed || activated || manualReadingOnly) return false
        fillClaimed = true // BEFORE dispatch: a lost callback, cleared field or remount cannot revive the send.
        return true
    }
    fun acknowledgeFill(view: Any, roundsBefore: Int, bubblesBefore: Int, exact: Boolean): Boolean {
        if (!owns(view) || !fillClaimed || fillAcknowledged || activated || manualReadingOnly || roundsBefore != 0 || bubblesBefore != 0) return false
        fillAcknowledged = true; exactFieldAcknowledged = exact; initiallyEmpty = true; return true
    }
    fun canActivate(view: Any, proof: BraveTextFormRoundProof): Boolean = owns(view) && fillClaimed &&
        fillAcknowledged && exactFieldAcknowledged && initiallyEmpty && !activated && !manualReadingOnly && proof.eligible()
    fun activate(view: Any, proof: BraveTextFormRoundProof): Boolean {
        if (!canActivate(view, proof)) return false
        activated = true; return true
    }
    fun useManualReadingOnly() { manualReadingOnly = true }
    fun canRead(view: Any): Boolean = activated && owns(view)
}
