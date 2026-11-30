package com.plasticbuild.ripple

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Present only during one owned recovery HELPER call. It never grants online permission. */
internal class AssistantRecoveryTransportCheck(private val recheck: () -> Unit) :
    AbstractCoroutineContextElement(Key) {
    fun check() = recheck()
    companion object Key : CoroutineContext.Key<AssistantRecoveryTransportCheck>
}

internal suspend fun checkAssistantRecoveryTransport() {
    val context = currentCoroutineContext()
    context.ensureActive()
    context[AssistantRecoveryTransportCheck]?.check()
}

/** A matching joined local failure can use the configured helper once, through its normal
 * backend. Admission is captured before local work, not reconstructed after a failure.
 * The caller scopes the shared budget only around builtin local ANSWER/DECISION dispatch.
 * Preparation consumes that clock; the worker alone can establish retirement proof. */
internal object AssistantPrimaryRecovery {
    const val LOCAL_BUDGET_MS = 30_000L
    const val OFFLINE_LOCAL_BUDGET_MS = 120_000L

    // A user-owned LAN/VPN server does not require Android Internet capability.
    // Public web/API helpers use the same known-offline rule as requireOnline.
    fun canReachRecovery(state: ConnectivitySnapshot, helperKind: ProviderKind?): Boolean =
        helperKind == ProviderKind.LM_STUDIO || state.internet != false

    fun budgetedPhase(provider: ChatProvider, phase: AssistantHelpPhase): Boolean =
        provider == ChatProvider.LOCAL && phase in setOf(AssistantHelpPhase.ANSWER, AssistantHelpPhase.DECISION)

    // The same local ANSWER/DECISION scope carries identity even when Thinking has no short budget.
    suspend fun <T> localPhase(primaryProvider: ChatProvider, invocationProvider: ChatProvider,
        phase: AssistantHelpPhase, budget: LocalInferenceBudget?, block: suspend () -> T): T {
        val localPhase = budgetedPhase(invocationProvider, phase)
        val scopedBudget = budget?.takeIf { localPhase }
        val owner = currentCoroutineContext()[AssistantRecoveryOwner]
            ?.takeIf { primaryProvider == ChatProvider.LOCAL && localPhase }
        val turn = owner?.current?.invoke()?.takeIf { it.ownerCurrent && it.requestId == owner.turnId }
            ?.let { LocalInferenceTurn(it.requestId) }
        val scope = (scopedBudget ?: kotlin.coroutines.EmptyCoroutineContext) +
            (turn ?: kotlin.coroutines.EmptyCoroutineContext)
        return withContext(scope) { block() }
    }

    suspend fun complete(
        provider: ChatProvider, owner: AssistantRecoveryOwner?, recoveryAllowed: Boolean,
        history: List<LumoMessage>, stopped: () -> Boolean, helperAlreadyUsed: () -> Boolean,
        backend: AssistantHelpRecoveryBackend, update: (String) -> Unit,
        primary: suspend (LocalInferenceBudget?) -> String,
        localBudgetMs: Long = LOCAL_BUDGET_MS, boundedLocalReply: Boolean = true,
        recoveryReachable: (ChatProvider) -> Boolean = { true },
    ): String {
        require(localBudgetMs in 1..LOCAL_BUDGET_MS)
        val context = currentCoroutineContext()
        context.ensureActive()
        // A local deadline does not grant online recovery. Normal replies remain bounded
        // even with helpers off, Local only on, or no eligible online destination.
        val localOwner = owner?.let { candidate ->
            candidate.takeIf { provider == ChatProvider.LOCAL && !stopped() }
                ?.current?.invoke()?.takeIf { it.ownerCurrent && it.requestId == candidate.turnId }
        }
        // A configured destination is not a usable text recovery for an image-only
        // turn or an invalid visible question. Do not shorten local work for it.
        val admitted = localOwner?.takeIf { recoveryAllowed && it.eligible &&
            AssistantHelperInput.recoverySource(history, it.helper) != null && recoveryReachable(it.helper) }
        // Capture availability once, before preparation/tasking. A configured fresh
        // helper keeps the short recovery deadline; unavailable/spent recovery leaves
        // ordinary local work two minutes. The caller uses Android's capability
        // snapshot, never a server probe; later connectivity cannot reset this clock.
        val workerBudgetMs = if (admitted != null && !helperAlreadyUsed()) localBudgetMs
            else OFFLINE_LOCAL_BUDGET_MS
        // Thinking preserves the existing longer worker limit captured for this reply.
        val budget = localOwner?.takeIf { boundedLocalReply }
            ?.let { LocalInferenceBudget(it.requestId, workerBudgetMs) }
        try {
            return primary(budget)
        } catch (failure: LocalInferenceFailure) {
            context.ensureActive()
            if (owner == null || admitted == null || !failure.hasJoinedRecoverableFailure ||
                failure.acceptedTurnId != owner.turnId || helperAlreadyUsed() || stopped()) throw failure
            fun current(): AssistantHelpRecoverySnapshot {
                val latest = owner.current()
                return latest.copy(ownerCurrent = latest.ownerCurrent && latest == admitted && !stopped())
            }
            val kind = when (failure.kind) {
                RustInferenceFailureKind.DEADLINE -> AssistantLocalFailureKind.DEADLINE
                RustInferenceFailureKind.INFERENCE_FAILURE -> AssistantLocalFailureKind.INFERENCE_FAILURE
                else -> throw failure
            }
            // Display-only: completed guarded sentences stay visible only while this admitted helper runs.
            val preview = context[LocalRecoveryPreview]
            preview?.publish()
            val result = try {
                AssistantHelpRecovery().recover(
                    AssistantLocalFailureEvidence(kind, owner.turnId, failure.retiredConfirmed),
                    history, ::current, backend, update,
                ) ?: throw failure
            } catch (_: OnlineHelpNotApproved) {
                // Declining a fresh helper is not a second local failure. Retain its
                // authenticated type/proof, but let Stop or policy revocation win.
                context.ensureActive()
                if (current() != admitted)
                    throw kotlinx.coroutines.CancellationException("Assistant help ownership or permission changed. Nothing more was sent.")
                throw failure.withOnlineHelpNotApproved()
            } finally {
                // After the verified helper answer was published, or on any failure/cancellation.
                preview?.clear()
            }
            context.ensureActive()
            return result.text
        }
    }
}
