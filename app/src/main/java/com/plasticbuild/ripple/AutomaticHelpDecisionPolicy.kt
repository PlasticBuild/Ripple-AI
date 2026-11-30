package com.plasticbuild.ripple

/** A primary help decision may still answer the user. Reuse ordinary Automatic
 * tasking without admitting helpers, final rewrites or any previously excluded input.
 * The Rust plan retains all flag/resource checks; no prompt or history is rewritten here.
 */
internal object AutomaticHelpDecisionPolicy {
    fun forRouting(scope: AutomaticTaskScope, primary: ChatProvider, invoked: ChatProvider,
        phase: AssistantHelpPhase): AutomaticTaskScope =
        if (primary == ChatProvider.LOCAL && invoked == primary && phase == AssistantHelpPhase.DECISION &&
            scope.mode == AutomaticModelMode.AUTOMATIC && scope.role == AutomaticRequestRole.INTERNAL_DECISION)
            scope.copy(role = AutomaticRequestRole.PRIMARY_ANSWER)
        else scope

    /** A website helper is query-only research, never an answer/tool-proposal request. */
    fun websitePurpose(phase: AssistantHelpPhase): BraveWebsitePurpose =
        if (phase == AssistantHelpPhase.HELPER) BraveWebsitePurpose.RESEARCH else BraveWebsitePurpose.ANSWER
}
