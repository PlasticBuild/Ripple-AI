package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Cancellation survives the gap before any client has an active native RequestOwner. */
internal class AutomaticVulkanRevocation(private val cancelOwner: () -> Unit,
    private val cancelClients: () -> Unit) {
    private val revoked = AtomicBoolean(false)
    fun revoke() {
        revoked.set(true)
        try { cancelOwner() } finally { cancelClients() }
    }
    fun check() { if (revoked.get()) throw CancellationException("The exact optional serving owner was revoked") }
}

/** Retained until GENERATE and its failure retirement finish, even when no deltas arrive. */
internal class AutomaticVulkanServingGuard(private val settings: AutoCloseable,
    private val visibility: AutoCloseable, private val checkCurrent: () -> Unit,
    private val admitResident: (Boolean) -> Unit) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    fun check() { check(!closed.get()) { "The optional serving owner was closed" }; checkCurrent() }
    fun admit(authenticatedResident: Boolean) {
        check()
        check(authenticatedResident) { "The exact prepared GPU residency changed" }
        admitResident(true)
    }
    override fun close() {
        if (closed.compareAndSet(false, true)) try { settings.close() } finally { visibility.close() }
    }
}

/** Same policies at cold and authenticated warm phases; no memory or file I/O per output delta. */
internal object AutomaticVulkanResources {
    fun accepts(profile: LocalModelProfile, task: LocalModelTask, hasImages: Boolean,
        actual: LocalDeviceResources, additionalBytes: Long, authenticatedResident: Boolean): Boolean {
        if (actual.lowMemory || !actual.interactive || actual.thermalStatus >= 3 ||
            actual.availableBytes == null || actual.availableBytes <= 0 || additionalBytes < 0) return false
        val required: Long
        val admitted: Boolean
        if (profile.supportsImages) {
            if (LocalModelCatalog.fusionCandidates.none { it === profile }) return false
            val actualTask = if (task == LocalModelTask.CHAT && !hasImages) LocalModelTask.CHAT else LocalModelTask.VISION
            // Existing photo policy deliberately grants warm credit only to text chat, not projector/image work.
            required = LocalFusionPolicy.requiredBytes(profile.id, actualTask,
                profile.id.takeIf { authenticatedResident && actualTask == LocalModelTask.CHAT }) ?: return false
            admitted = LocalFusionAdmission.photoDispatch(profile, task, hasImages, actual, authenticatedResident).choice != null
        } else {
            val decision = LocalTextModelAdmission.evaluate(profile, LocalModelTask.CHAT, actual, authenticatedResident)
            required = decision.requiredBytes ?: return false
            admitted = decision.accepted
        }
        return admitted && required > 0 && required <= Long.MAX_VALUE - additionalBytes &&
            actual.availableBytes >= required + additionalBytes
    }
}

/** Quota only, never request authority or a compute winner. Every serving turn is accepted normally. */
internal class AutomaticVulkanExplorationQuota {
    companion object {
        const val COOLDOWN_MS = 30L * 60 * 1000
        const val BLOCK_MS = 10L * 60 * 1000
        const val LOAD_MS = 15_000L
        const val RETIRE_MS = 15_000L // Existing answer-client close is bounded below this reserve.
    }
    data class Claim internal constructor(val key: String, val conversation: Any, val epoch: Long,
        val cold: Boolean, val beganMs: Long, internal val block: Any)
    private class Block(val key: String, val conversation: Any, val epoch: Long, val expiresMs: Long) {
        var remaining = 3 // The first accepted cold serving trial was already consumed.
        var resident: Any? = null
    }
    private var nextProbeMs: Long? = null
    private var usedEpoch = -1L
    private var block: Block? = null

    /** Restart cannot refund a recent attempt: a new process first waits a full cooldown. */
    @Synchronized fun foregroundObserved(nowMs: Long) {
        if (nextProbeMs == null) nextProbeMs = nowMs + COOLDOWN_MS
    }
    @Synchronized fun park() { block = null }

    @Synchronized fun claimCold(key: String, conversation: Any, epoch: Long, nowMs: Long,
        visible: Boolean, naturallyEmpty: Boolean, cpuBaselineReady: Boolean, qualifiedAndSafe: Boolean,
        budgetReady: Boolean): Claim? {
        if (!visible || epoch <= 0 || !naturallyEmpty || !cpuBaselineReady || !qualifiedAndSafe || !budgetReady ||
            epoch == usedEpoch || nextProbeMs?.let { nowMs < it } != false) return null
        usedEpoch = epoch
        nextProbeMs = nowMs + COOLDOWN_MS // Consumed before client creation; failure/cancel never refunds it.
        val held = Block(key, conversation, epoch, nowMs + BLOCK_MS)
        block = held
        return Claim(key, conversation, epoch, true, nowMs, held)
    }

    @Synchronized fun claimWarm(key: String, conversation: Any, epoch: Long, nowMs: Long,
        visible: Boolean, exactResident: Any?, currentAndSafe: Boolean): Claim? {
        val held = block ?: return null
        if (!visible || !currentAndSafe || nowMs >= held.expiresMs || held.key != key ||
            held.conversation !== conversation || held.epoch != epoch || held.remaining <= 0 ||
            exactResident == null || held.resident !== exactResident) { block = null; return null }
        held.remaining-- // A new real accepted user request, consumed before any dispatch.
        return Claim(key, conversation, epoch, false, nowMs, held)
    }

    @Synchronized fun succeeded(claim: Claim, resident: Any) {
        val held = block ?: return
        if (held === claim.block) held.resident = resident
    }
    @Synchronized fun failed(claim: Claim) { if (block === claim.block) block = null }
}

/** One immutable attempted serving request. Zero visible output cannot reset this latch. */
internal class AutomaticVulkanAttempt(val cold: Boolean, val beganMs: Long) {
    var generateAttempted = false
        private set
    fun beforeGenerate() {
        check(!generateAttempted) { "This accepted turn already attempted generation" }
        generateAttempted = true // Set before encoding, transport or GENERATE can throw.
    }
}

/** Real caller implementation plus a fakeable setup boundary; never sends a prompt itself. */
internal object AutomaticVulkanSetup {
    interface Port {
        fun checkCurrent()
        fun remainingMs(): Long
        val cpuReserveMs: Long
        suspend fun probe(timeoutMs: Long): RustInferenceVulkanCapability
        suspend fun prepare(timeoutMs: Long)
        suspend fun retireOwned(timeoutMs: Long)
        fun freshCpuResourcesSafe(): Boolean
    }
    private class Unavailable : Exception("Optional Vulkan capability unavailable")
    private class OptionalBudgetExhausted : Exception("No optional GPU setup budget remains")

    suspend fun prepare(attempt: AutomaticVulkanAttempt, port: Port): Boolean {
        check(!attempt.generateAttempted)
        try {
            port.checkCurrent()
            if (!attempt.cold) return true // Exact surviving GPU residency was proved by the caller.
            val probeBudget = minOf(RustInferenceVulkanCapabilityProtocol.MAX_TOTAL_MS,
                port.remainingMs() - port.cpuReserveMs - AutomaticVulkanExplorationQuota.RETIRE_MS)
            if (probeBudget <= RustInferenceVulkanCapabilityProtocol.CLEANUP_RESERVE_MS) throw OptionalBudgetExhausted()
            if (port.probe(probeBudget) != RustInferenceVulkanCapability.AVAILABLE) throw Unavailable()
            port.checkCurrent()
            val loadBudget = minOf(AutomaticVulkanExplorationQuota.LOAD_MS,
                port.remainingMs() - port.cpuReserveMs - AutomaticVulkanExplorationQuota.RETIRE_MS)
            if (loadBudget <= 0) throw OptionalBudgetExhausted()
            port.prepare(loadBudget)
            port.checkCurrent()
            return true
        } catch (failure: Throwable) {
            // Cleanup is not success and does not reset the original reply budget.
            try {
                val remaining = port.remainingMs()
                check(remaining > 0) { "No original cleanup budget remains" }
                port.retireOwned(minOf(AutomaticVulkanExplorationQuota.RETIRE_MS, remaining))
            } catch (retirement: Throwable) {
                if (retirement !== failure) failure.addSuppressed(retirement)
                throw failure // Uncertain native owner remains retained by the runtime.
            }
            val setupFailure = failure is Unavailable || failure is OptionalBudgetExhausted || failure is InferenceOwnDeadline ||
                failure is RustInferenceWorkerFailure && failure.kind in setOf(RustInferenceFailureKind.DEADLINE,
                    RustInferenceFailureKind.INFERENCE_FAILURE, RustInferenceFailureKind.CONNECTION_FAILED)
            if (failure is CancellationException || !setupFailure || attempt.generateAttempted) throw failure
            port.checkCurrent()
            if (port.remainingMs() <= port.cpuReserveMs || !port.freshCpuResourcesSafe()) throw failure
            return false // Same request/model, before any GENERATE, after actual owned retirement.
        }
    }
}
