package com.plasticbuild.ripple

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Coroutine/authority tests inject a closed result per call, never a shipping parser. */
class LocalTaskRouterTest {
    private val complex = AutomaticTaskDecision(AutomaticTaskTier.COMPLEX, AutomaticAppContext.NONE)
    private class FixedPolicy(private val allowed: Boolean = true,
        private val decision: AutomaticTaskDecision? = AutomaticTaskDecision(AutomaticTaskTier.COMPLEX, AutomaticAppContext.NONE),
    ) : TaskRoutingPolicy {
        override fun acceptable(question: String) = allowed
        override fun deterministic(question: String, hasHistory: Boolean): AutomaticTaskDecision? = null
        override fun decode(reply: String) = decision
    }

    @Test fun actualClassifierReceivesOriginalTextAndOnlyTheFixedBudget() = runBlocking<Unit> {
        val original = "Compare two approaches.\nPreserve İ and quoted 'SIMPLE|NONE'."
        var calls = 0
        val decision = LocalTaskRouter.routeWithin(original, LocalTaskRouter.DEADLINE_MILLIS, FixedPolicy()) { system, user, tokens ->
            calls++
            assertEquals(LocalTaskRouter.SYSTEM, system)
            assertEquals(original, user)
            assertEquals(32, tokens)
            "opaque reply supplied to boundary"
        }
        assertEquals(1, calls)
        assertEquals(complex, decision)
    }

    @Test fun rejectedBoundaryInputIsNotTruncatedOrSentToClassifier() = runBlocking<Unit> {
        var calls = 0
        assertNull(LocalTaskRouter.routeWithin("unchanged input", 100, FixedPolicy(allowed = false)) { _, _, _ ->
            calls++; "SIMPLE|NONE"
        })
        assertEquals(0, calls)
    }

    @Test fun absentOrWrongNativeLibraryUsesOrdinaryRouteWithoutClassifierAuthority() = runBlocking<Unit> {
        // The JVM deliberately has no Android JNI library. Grammar is tested in
        // Rust and through real JNI instrumentation, not duplicated in this VM.
        assertFalse(RustCoreNative.available)
        assertNull(LocalTaskRouter.deterministic("What is 12 + 3?"))
        assertNull(LocalTaskRouter.decode("SIMPLE|NONE"))
        var calls = 0
        assertNull(LocalTaskRouter.route("Explain a circuit") { _, _, _ -> calls++; "SIMPLE|NONE" })
        assertEquals(0, calls)
    }

    @Test fun rejectedOutputAndInferenceFailureUseOrdinaryRoute() = runBlocking<Unit> {
        assertNull(LocalTaskRouter.routeWithin("Explain a circuit", 100, FixedPolicy(decision = null)) { _, _, _ -> "untrusted output" })
        assertNull(LocalTaskRouter.routeWithin("Explain a circuit", 100, FixedPolicy()) { _, _, _ -> throw IOException("Unavailable") })
    }

    @Test fun deadlineCancelsOnlyTheClassifierAndFallsBack() = runBlocking<Unit> {
        var canceled = false
        val decision = LocalTaskRouter.routeWithin("Explain a circuit", 20, FixedPolicy()) { _, _, _ ->
            try { awaitCancellation() } finally { canceled = true }
        }
        assertNull(decision)
        assertTrue(canceled)
    }

    @Test fun parentCancellationIsNotConvertedIntoAnAnswerFallback() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        var returned = false
        val request = async {
            LocalTaskRouter.routeWithin("Explain a circuit", 1000, FixedPolicy()) { _, _, _ -> entered.complete(Unit); awaitCancellation() }
            returned = true
        }
        entered.await()
        request.cancelAndJoin()
        assertTrue(request.isCancelled)
        assertFalse(returned)
    }

    @Test fun aRetiredParentNeverEntersThePolicyOrClassifier() = runBlocking<Unit> {
        var policyCalls = 0
        var classifierCalls = 0
        val policy = object : TaskRoutingPolicy {
            override fun acceptable(question: String): Boolean { policyCalls++; return true }
            override fun deterministic(question: String, hasHistory: Boolean): AutomaticTaskDecision? = null
            override fun decode(reply: String) = complex
        }
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            LocalTaskRouter.routeWithin("Explain a circuit", 100, policy) { _, _, _ -> classifierCalls++; "" }
        }
        request.join()
        assertTrue(request.isCancelled)
        assertEquals(0, policyCalls)
        assertEquals(0, classifierCalls)
    }

    private fun scope(history: List<LumoMessage> = listOf(LumoMessage("user", "unchanged"))) =
        AutomaticTaskScope.fromHistory(AutomaticModelMode.AUTOMATIC, AutomaticRequestRole.PRIMARY_ANSWER,
            enabled = true, deferredMainChat = true, visual = false, history = history)

    @Test fun scopeObservesOlderSelectedReferenceAndLatestUserIndependently() {
        val selected = LumoMessage("user", "reference", selectedTextReference = true)
        val history = listOf(selected, LumoMessage("assistant", "reply"), LumoMessage("user", "follow-up"))
        val observed = scope(history)
        assertTrue(observed.hasLatestUser); assertTrue(observed.historyHasSelectedReference)
        assertEquals(39, observed.wireFlags())
        assertFalse(scope(history + LumoMessage("assistant", "final")).hasLatestUser)
        assertFalse(scope(emptyList()).hasLatestUser)
    }
    @Test fun everyScopeFactHasAnExplicitIndependentWireBit() {
        val base = scope(); assertEquals(7, base.wireFlags())
        assertEquals(6, base.copy(enabled = false).wireFlags())
        assertEquals(5, base.copy(deferredMainChat = false).wireFlags())
        assertEquals(15, base.copy(visual = true).wireFlags())
        assertEquals(23, base.copy(historyHasAttachments = true).wireFlags())
        assertEquals(39, base.copy(historyHasSelectedReference = true).wireFlags())
    }
    @Test fun olderAttachmentsCannotDisappearFromLatestPlaintextScope() {
        val attachment = LumoAttachment("synthetic.txt", text = "attachment text is not policy input")
        val history = listOf(LumoMessage("user", "attached", attachments = listOf(attachment)),
            LumoMessage("assistant", "reply"), LumoMessage("user", "plain follow-up"))
        val observed = scope(history)
        assertTrue(observed.hasLatestUser); assertTrue(observed.historyHasAttachments)
        assertEquals(23, observed.wireFlags())
        assertEquals("attachment text is not policy input", attachment.text)
    }
    @Test fun stableModeRoleAndDecisionCodesDoNotDependOnEnumOrdinals() {
        assertEquals(listOf(1, 2, 3, 4, 5), AutomaticModelMode.entries.map { it.wireCode })
        assertEquals(listOf(1, 2, 3, 4, 5), AutomaticRequestRole.entries.map { it.wireCode })
        AutomaticTaskTier.entries.forEachIndexed { tierIndex, tier ->
            AutomaticAppContext.entries.forEachIndexed { contextIndex, context ->
                assertEquals(tierIndex * 5 + contextIndex + 1,
                    AutomaticTaskPlanCodec.decisionCode(AutomaticTaskDecision(tier, context)))
            }
        }
        assertEquals(0, AutomaticTaskPlanCodec.decisionCode(null))
    }
    @Test fun resultDecoderRejectsReservedBitsAndEffectsWithoutEligibility() {
        listOf(-1, 2, 4, 8, 16, 30, 32, 63, Int.MAX_VALUE).forEach {
            assertEquals(AutomaticTaskPlan.ORDINARY, AutomaticTaskPlanCodec.decode(it))
        }
        assertEquals(AutomaticTaskPlan.ORDINARY, AutomaticTaskPlanCodec.decode(0))
        assertEquals(AutomaticTaskPlan(true, true, AutomaticCapabilitySelection(true, true, true)),
            AutomaticTaskPlanCodec.decode(31))
        assertEquals(AutomaticTaskPlan(true, false, AutomaticCapabilitySelection.NONE), AutomaticTaskPlanCodec.decode(1))
    }
    @Test fun absentPackagedNativeUsesOrdinaryRouteWithoutOptionalModules() = runBlocking<Unit> {
        assertFalse(RustCoreNative.available)
        assertEquals(AutomaticTaskPlan.ORDINARY, AutomaticTaskPlans.evaluate(scope(),
            AutomaticTaskDecision(AutomaticTaskTier.SIMPLE, AutomaticAppContext.ALL), true, true))
    }
    @Test fun olderAbiOneLibraryMissingAdditivePlanExportFallsBackWithoutKotlinPolicyCopy() {
        assertEquals(AutomaticTaskPlan.ORDINARY, AutomaticTaskPlanCodec.nativeResult {
            throw UnsatisfiedLinkError("synthetic missing planV1 export")
        })
        assertEquals(AutomaticTaskPlan.ORDINARY, AutomaticTaskPlanCodec.nativeResult { 32 })
        assertTrue(AutomaticTaskPlanCodec.nativeResult { 1 }.eligible)
    }
    @Test fun adapterSuppliesExactlyTheOwnerFactsAndDoesNotRewriteHistory() = runBlocking<Unit> {
        val history = listOf(LumoMessage("user", "Keep İ and original text."))
        val original = history.toList(); val observed = scope(history)
        val decision = AutomaticTaskDecision(AutomaticTaskTier.COMPLEX, AutomaticAppContext.DOCUMENTS)
        var calls = 0
        val policy = AutomaticTaskPlanPolicy { actualScope, hint, installed, admitted ->
            calls++; assertEquals(observed, actualScope); assertEquals(decision, hint)
            assertTrue(installed); assertFalse(admitted)
            AutomaticTaskPlan(true, false, AutomaticCapabilitySelection(true, false, false))
        }
        assertTrue(AutomaticTaskPlans.evaluate(observed, decision, true, false, policy).capabilities.documents)
        assertEquals(1, calls); assertEquals(original, history)
    }
    @Test fun canceledParentNeverEntersNativePolicy() = runBlocking<Unit> {
        var calls = 0
        val policy = AutomaticTaskPlanPolicy { _, _, _, _ -> calls++; AutomaticTaskPlan.ORDINARY }
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            AutomaticTaskPlans.evaluate(scope(), policy = policy)
        }
        request.join(); assertTrue(request.isCancelled); assertEquals(0, calls)
    }
    @Test fun cancellationDuringPolicyIsNotReturnedAsOrdinaryAnswer() = runBlocking<Unit> {
        var returned = false
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            val ownContext = currentCoroutineContext()
            AutomaticTaskPlans.evaluate(scope(), policy = AutomaticTaskPlanPolicy { _, _, _, _ ->
                ownContext.cancel(); AutomaticTaskPlan.ORDINARY
            })
            returned = true
        }
        request.join(); assertTrue(request.isCancelled); assertFalse(returned)
    }
}
