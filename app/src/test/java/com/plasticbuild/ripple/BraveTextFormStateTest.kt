package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class BraveTextFormStateTest {
    private fun proof() = BraveTextFormRoundProof(1, 1, 1, 1, 1, true, true, true, true)
    private fun claimed(view: Any) = BraveTextFormState().apply { assertTrue(bind(view)); assertTrue(claimFill(view)) }

    @Test fun thresholdUsesFullEncodedUrlInclusiveBoundaryAndLeavesImagesOnTheirExistingPath() {
        val overhead = AskBraveBrowser.textUrl("").toByteArray(Charsets.UTF_8).size
        val at = "x".repeat(7000 - overhead)
        assertEquals(BraveTextDelivery.GET, BraveTextDeliveryPolicy.choose(at.dropLast(1), false))
        assertEquals(BraveTextDelivery.FORM, BraveTextDeliveryPolicy.choose(at, false))
        assertEquals(BraveTextDelivery.FORM, BraveTextDeliveryPolicy.choose(at + "x", false))
        assertEquals(BraveTextDelivery.GET, BraveTextDeliveryPolicy.choose(at + "x", true))
        val unicode = "é".repeat(1200)
        assertTrue(unicode.toByteArray(Charsets.UTF_8).size < 7000)
        assertEquals(BraveTextDelivery.FORM, BraveTextDeliveryPolicy.choose(unicode, false))
    }

    @Test fun approvalUsesThePreparedPromptAndDoesNotClaimOrActivateAWebsiteSend() {
        val request = BraveWebsiteBroker.Request("Short latest question", emptyList(), BraveWebsitePurpose.ANSWER, emptySet(), {})
        assertNull(request.prompt)
        val prepared = "Synthetic approved guidance and history: " + "&".repeat(2400)
        request.approved(prepared, "synthetic-session")
        assertEquals(prepared, request.prompt); assertEquals(BraveTextDelivery.FORM, request.textDelivery)
        assertFalse(request.textForm.fillClaimed); assertFalse(request.textForm.activated)
    }

    @Test fun anUnacknowledgedOrNonexactFillNeverActivatesOrGrantsAnotherFill() {
        val view = Any(); val state = claimed(view)
        assertFalse(state.claimFill(view)); assertFalse(state.canActivate(view, proof()))
        assertTrue(state.acknowledgeFill(view, 0, 0, false))
        assertFalse(state.canActivate(view, proof())); assertFalse(state.acknowledgeFill(view, 0, 0, true))
        assertFalse(state.claimFill(view)); assertFalse(state.bind(Any()))
    }

    @Test fun acknowledgementRequiresPriorClaimEmptyPageAndTheSameView() {
        val view = Any(); val other = Any(); val state = BraveTextFormState()
        assertTrue(state.bind(view)); assertFalse(state.acknowledgeFill(view, 0, 0, true))
        assertTrue(state.claimFill(view)); assertFalse(state.acknowledgeFill(other, 0, 0, true))
        assertFalse(state.acknowledgeFill(view, 1, 0, true)); assertFalse(state.acknowledgeFill(view, 0, 1, true))
        assertTrue(state.acknowledgeFill(view, 0, 0, true)); assertFalse(state.acknowledgeFill(view, 0, 0, true))
    }

    @Test fun onlyExactVisibleActivatedOwnedDocumentProofCanActivateOnce() {
        val view = Any(); val state = claimed(view); assertTrue(state.acknowledgeFill(view, 0, 0, true))
        val good = proof()
        for (bad in listOf(good.copy(rounds = 2), good.copy(userBubbles = 2), good.copy(exactQuestions = 0),
            good.copy(nonemptyQuestions = 0), good.copy(visibleQuestions = 0), good.copy(documentMarked = false),
            good.copy(uniqueOwnedRound = false), good.copy(activationPresent = false), good.copy(attachmentsAbsent = false))) {
            assertFalse(state.canActivate(view, bad))
        }
        assertFalse(state.canActivate(Any(), good)); assertTrue(state.activate(view, good))
        assertFalse(state.activate(view, good)); assertFalse(state.claimFill(view))
        assertTrue(state.canRead(view)); assertFalse(state.canRead(Any()))
    }

    @Test fun manualOpeningPermanentlyRetiresPreparationButKeepsAnAlreadyActivatedPageReadable() {
        val view = Any(); val idle = BraveTextFormState(); idle.useManualReadingOnly()
        assertTrue(idle.bind(view)); assertFalse(idle.claimFill(view)); assertFalse(idle.canRead(view))
        val ready = claimed(view); ready.acknowledgeFill(view, 0, 0, true); ready.useManualReadingOnly()
        assertFalse(ready.canActivate(view, proof())); assertFalse(ready.claimFill(view))
        val active = claimed(view); active.acknowledgeFill(view, 0, 0, true); active.activate(view, proof())
        active.useManualReadingOnly(); assertTrue(active.canRead(view)); assertFalse(active.claimFill(view))
    }

    @Test fun replacementViewsCannotRebindEvenBeforeTheFirstFill() {
        val state = BraveTextFormState(); val original = Any(); val replacement = Any()
        assertTrue(state.bind(original)); assertTrue(state.bind(original)); assertFalse(state.bind(replacement))
        assertFalse(state.claimFill(replacement)); assertTrue(state.claimFill(original))
    }

    @Test fun collectedOldPageCannotBeMistakenForAnUnboundRequest() {
        val state = BraveTextFormState(); val original = Any(); state.bind(original)
        val field = BraveTextFormState::class.java.getDeclaredField("owner").apply { isAccessible = true }
        (field.get(state) as java.lang.ref.Reference<*>).clear()
        assertFalse(state.bind(Any())); assertFalse(state.claimFill(original)); assertFalse(state.canRead(original))
    }
}
