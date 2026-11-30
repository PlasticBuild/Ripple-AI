package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

/** A dedicated document runtime is reused only after its previous storage clear actually finishes. */
internal class InlineDocumentRuntimeOwner {
    private val lock = Any()
    private var active: Lease? = null
    private var quarantined = false

    fun acquire(): Lease? = synchronized(lock) {
        if (quarantined || active != null) null else Lease().also { active = it }
    }

    val occupied: Boolean get() = synchronized(lock) { active != null }
    val unavailable: Boolean get() = synchronized(lock) { quarantined }

    inner class Lease internal constructor() {
        private var cleanupRegistered = false
        internal fun current(): Boolean = synchronized(lock) { active === this && !quarantined }

        internal fun clearStarted(completion: Deferred<Unit>, revocationSucceeded: Boolean) {
            synchronized(lock) {
                check(active === this && !cleanupRegistered)
                cleanupRegistered = true
                if (!revocationSucceeded) quarantined = true
            }
            // Timing out the caller must not release the lease or cancel this actual engine callback.
            completion.invokeOnCompletion { failure ->
                synchronized(lock) {
                    if (active === this) {
                        if (failure != null) quarantined = true
                        active = null
                    }
                }
            }
        }

        internal fun clearCouldNotStart() = synchronized(lock) {
            quarantined = true
            // No acknowledged cleanup exists. Keep this runtime unavailable until process restart.
        }
    }
}

/**
 * Ownership protocol for one inline, local document renderer. It contains no document bytes.
 * A server must acknowledge its terminal HTTP response before calling terminalAcknowledged;
 * merely receiving an upload/complete callback cannot publish a result.
 */
internal class InlineDocumentCoordinator(
    private val expectedReturnUrl: String,
    private val lease: InlineDocumentRuntimeOwner.Lease,
    private val resources: Resources,
    private val ownerAvailable: () -> Boolean,
    private val executionTimeoutMs: Long = 150_000,
    private val cleanupTimeoutMs: Long = 10_000,
) {
    interface Resources {
        // These three teardown hooks must be synchronous and nonblocking; all are attempted.
        /** Revoke the renderer's allowlist before closing its session or transport. */
        fun revokeNetwork()
        fun closeRenderer()
        fun closeTransport()
        /** Independent callback completion; must not be a child of the canceled document task. */
        fun clearStorage(): Deferred<Unit>
    }

    enum class Terminal { SUCCESS, ENGINE_FAILURE, USER_CANCELLED }
    enum class Cancellation { USER, OWNER_RETIRED, DEADLINE, PROTOCOL, RENDERER_CLOSED }
    sealed interface Outcome {
        data object Success : Outcome
        data object EngineFailure : Outcome
        data class Canceled(val reason: Cancellation) : Outcome
        /** Cleanup/containment failures must never be treated as conversion fallback eligibility. */
        data object CleanupBlocked : Outcome
    }

    private val lock = Any()
    private val resolution = CompletableDeferred<Outcome>()
    private var started = false
    private var retiring = false
    private var finished = false
    private var acknowledged: Terminal? = null
    private var returned = false
    private var cancellation: Cancellation? = null

    init {
        require(Regex("ripplejob[a-f0-9]{32}://result\\?nonce=[a-f0-9]{64}").matches(expectedReturnUrl))
        require(executionTimeoutMs > 0 && cleanupTimeoutMs > 0)
    }

    /** Recheck after any asynchronous extension/private-session handshake, immediately before load. */
    fun mayLoad(): Boolean = synchronized(lock) {
        started && !retiring && !finished && !resolution.isCompleted && lease.current() && available()
    }

    fun terminalAcknowledged(terminal: Terminal) = synchronized(lock) {
        if (!started || retiring || finished || resolution.isCompleted) return@synchronized
        if (acknowledged != null && acknowledged != terminal) {
            cancelLocked(Cancellation.PROTOCOL)
        } else {
            acknowledged = terminal
            // Acknowledged user cancellation remains cancellation even if the page closes before return.
            if (terminal == Terminal.USER_CANCELLED) cancelLocked(Cancellation.USER)
            else resolveTerminalLocked()
        }
    }

    /** The exact owned redirect is intercepted locally; it must never launch an external handler. */
    fun ownedReturn(url: String) = synchronized(lock) {
        if (!started || retiring || finished || resolution.isCompleted) return@synchronized
        if (url != expectedReturnUrl) {
            cancelLocked(Cancellation.PROTOCOL)
        } else if (!available()) {
            cancelLocked(Cancellation.OWNER_RETIRED)
        } else {
            // The renderer may observe flushed HTTP bytes before the server callback is scheduled.
            // Stage both facts independently; neither one alone can finish or start teardown.
            returned = true
            resolveTerminalLocked()
        }
    }

    private fun resolveTerminalLocked() {
        if (!returned || acknowledged == null) return
        if (!available()) cancelLocked(Cancellation.OWNER_RETIRED)
        else resolution.complete(when (acknowledged) {
            Terminal.SUCCESS -> Outcome.Success
            Terminal.ENGINE_FAILURE -> Outcome.EngineFailure
            Terminal.USER_CANCELLED -> Outcome.Canceled(Cancellation.USER)
            null -> error("Terminal acknowledgment required")
        })
    }

    fun cancel(reason: Cancellation = Cancellation.USER) = synchronized(lock) {
        if (!finished) cancelLocked(reason)
    }

    /** Ignore the close notification caused by our own teardown, but never an unexpected close. */
    fun rendererClosed() = synchronized(lock) {
        if (started && !retiring && !finished) cancelLocked(Cancellation.RENDERER_CLOSED)
    }

    fun rendererFailed() = synchronized(lock) {
        if (started && !retiring && !finished && !resolution.isCompleted) {
            resolution.complete(Outcome.EngineFailure)
        }
    }

    private fun cancelLocked(reason: Cancellation) {
        if (cancellation == null) cancellation = reason
        resolution.complete(Outcome.Canceled(requireNotNull(cancellation)))
    }

    private fun available(): Boolean = runCatching(ownerAvailable).getOrDefault(false)

    /**
     * The caller owns the task scope. Cancellation propagates after bounded teardown. A timeout
     * cannot interrupt synchronous engine code; the native host must also enforce its owner deadline.
     */
    suspend fun run(startRenderer: suspend (InlineDocumentCoordinator) -> Unit): Outcome {
        synchronized(lock) { check(!started); started = true }
        var candidate: Outcome = Outcome.Canceled(Cancellation.OWNER_RETIRED)
        var externallyCanceled: CancellationException? = null
        try {
            if (!mayLoad()) cancel(Cancellation.OWNER_RETIRED)
            candidate = withTimeoutOrNull(executionTimeoutMs) {
                if (!resolution.isCompleted) startRenderer(this@InlineDocumentCoordinator)
                resolution.await()
            } ?: kotlin.run {
                cancel(Cancellation.DEADLINE)
                Outcome.Canceled(Cancellation.DEADLINE)
            }
        } catch (canceled: CancellationException) {
            externallyCanceled = canceled
            cancel(Cancellation.OWNER_RETIRED)
        } catch (_: Exception) {
            // Explicit user/owner cancellation wins over a simultaneous renderer failure.
            candidate = synchronized(lock) { cancellation?.let { Outcome.Canceled(it) } ?: Outcome.EngineFailure }
        }

        val cleaned = withContext(NonCancellable) {
            synchronized(lock) { retiring = true }
            var revoked = true
            // Attempt every hook even if one fails, without exposing engine errors or filenames.
            for (close in listOf(resources::revokeNetwork, resources::closeRenderer, resources::closeTransport)) {
                try { close() } catch (_: Exception) { revoked = false }
            }
            val completion = try { resources.clearStorage() } catch (_: Exception) { null }
            if (completion == null) {
                lease.clearCouldNotStart()
                false
            } else {
                lease.clearStarted(completion, revoked)
                val acknowledgedClear = try {
                    withTimeoutOrNull(cleanupTimeoutMs) { completion.await(); true } == true
                } catch (_: Exception) { false }
                revoked && acknowledgedClear
            }
        }

        val result = synchronized(lock) {
            finished = true
            when {
                !cleaned -> Outcome.CleanupBlocked
                cancellation != null -> Outcome.Canceled(requireNotNull(cancellation))
                !available() -> Outcome.Canceled(Cancellation.OWNER_RETIRED)
                else -> candidate
            }
        }
        externallyCanceled?.let { throw it }
        // Cancellation may have arrived after execution resolved, while NonCancellable cleanup ran.
        coroutineContext.ensureActive()
        return result
    }
}
