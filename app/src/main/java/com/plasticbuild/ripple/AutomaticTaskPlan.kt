package com.plasticbuild.ripple

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Explicit ABI codes, never enum ordinals or model/file identifiers. */
internal enum class AutomaticModelMode(val wireCode: Int) {
    AUTOMATIC(1), FUSION(2), MANUAL(3), IMPORTED(4), ONLINE(5)
}
internal enum class AutomaticRequestRole(val wireCode: Int) {
    PRIMARY_ANSWER(1), FINAL_ANSWER(2), HELPER(3), INTERNAL_DECISION(4), PRELOAD(5)
}
internal data class AutomaticTaskScope(
    val mode: AutomaticModelMode, val role: AutomaticRequestRole, val enabled: Boolean,
    val deferredMainChat: Boolean, val hasLatestUser: Boolean, val visual: Boolean,
    val historyHasAttachments: Boolean, val historyHasSelectedReference: Boolean,
) {
    internal fun wireFlags(): Int = (if (enabled) 1 else 0) or
        (if (deferredMainChat) 2 else 0) or (if (hasLatestUser) 4 else 0) or
        (if (visual) 8 else 0) or (if (historyHasAttachments) 16 else 0) or
        (if (historyHasSelectedReference) 32 else 0)

    companion object {
        /** Observe the complete prepared history, not only its last user turn. */
        fun fromHistory(mode: AutomaticModelMode, role: AutomaticRequestRole, enabled: Boolean,
            deferredMainChat: Boolean, visual: Boolean, history: List<LumoMessage>) = AutomaticTaskScope(
            mode, role, enabled, deferredMainChat, history.lastOrNull()?.role == "user", visual,
            history.any { it.attachments.isNotEmpty() }, history.any(SelectedTextSearch::isReference))
    }
}
internal data class AutomaticCapabilitySelection(val documents: Boolean, val objects: Boolean, val voice: Boolean) {
    companion object { val NONE = AutomaticCapabilitySelection(false, false, false) }
}
internal data class AutomaticTaskPlan(val eligible: Boolean, val useInstalledFast: Boolean,
    val capabilities: AutomaticCapabilitySelection) {
    companion object { val ORDINARY = AutomaticTaskPlan(false, false, AutomaticCapabilitySelection.NONE) }
}

/** Integer transport validation only; application policy lives in ripple-core. */
internal object AutomaticTaskPlanCodec {
    fun decisionCode(decision: AutomaticTaskDecision?): Int {
        if (decision == null) return 0
        val context = when (decision.context) {
            AutomaticAppContext.NONE -> 1; AutomaticAppContext.DOCUMENTS -> 2
            AutomaticAppContext.OBJECTS -> 3; AutomaticAppContext.VOICE -> 4; AutomaticAppContext.ALL -> 5
        }
        return context + if (decision.tier == AutomaticTaskTier.COMPLEX) 5 else 0
    }
    fun decode(result: Int): AutomaticTaskPlan {
        if (result < 0 || (result and 31.inv()) != 0 || (result != 0 && (result and 1) == 0))
            return AutomaticTaskPlan.ORDINARY
        return AutomaticTaskPlan(result and 1 != 0, result and 2 != 0,
            AutomaticCapabilitySelection(result and 4 != 0, result and 8 != 0, result and 16 != 0))
    }
    internal inline fun nativeResult(call: () -> Int): AutomaticTaskPlan =
        try { decode(call()) } catch (_: LinkageError) { AutomaticTaskPlan.ORDINARY }
}
internal fun interface AutomaticTaskPlanPolicy {
    fun plan(scope: AutomaticTaskScope, decision: AutomaticTaskDecision?, fastInstalled: Boolean, fastAdmitted: Boolean): AutomaticTaskPlan
}
internal object RustAutomaticTaskPlanPolicy : AutomaticTaskPlanPolicy {
    override fun plan(scope: AutomaticTaskScope, decision: AutomaticTaskDecision?, fastInstalled: Boolean,
        fastAdmitted: Boolean): AutomaticTaskPlan {
        if (!RustCoreNative.available) return AutomaticTaskPlan.ORDINARY
        return AutomaticTaskPlanCodec.nativeResult {
            RustCoreNative.planV1(scope.mode.wireCode, scope.role.wireCode, scope.wireFlags(),
                AutomaticTaskPlanCodec.decisionCode(decision), (if (fastInstalled) 1 else 0) or (if (fastAdmitted) 2 else 0))
        }
    }
}
internal object AutomaticTaskPlans {
    /** Parent cancellation remains Android-owned before and after the bounded pure call. */
    suspend fun evaluate(scope: AutomaticTaskScope, decision: AutomaticTaskDecision? = null,
        fastInstalled: Boolean = false, fastAdmitted: Boolean = false,
        policy: AutomaticTaskPlanPolicy = RustAutomaticTaskPlanPolicy): AutomaticTaskPlan {
        currentCoroutineContext().ensureActive()
        val result = policy.plan(scope, decision, fastInstalled, fastAdmitted)
        currentCoroutineContext().ensureActive()
        return result
    }
}
