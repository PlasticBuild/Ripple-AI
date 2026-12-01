package com.plasticbuild.ripple

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Explicit, cancellable one-time preparation. No inference is dispatched by this adapter. */
internal class DirectOrcaPreparation(
    private val storage: Storage,
    private val native: Converter,
    private val approvedPins: () -> Pins? = { null },
) {
    data class Identity(val bytes: Long, val sha256: String) {
        init { require(bytes > 0 && sha256.matches(Regex("[0-9a-f]{64}"))) }
    }
    data class Pins(val original: Identity, val derived: Identity, val version: Int = 1) {
        init { require(original == ORIGINAL && version == 1 && derived.bytes <= 12L * 1024 * 1024 * 1024) }
    }
    /** Captured from the actual installed catalog store; never from a chat/intent path. */
    data class Original(val path: String, val installationRevision: String)
    data class Prepared(val original: Original, val derivedPath: String, val pins: Pins)
    enum class Phase { IDLE, PREPARING, READY, STOPPING, ERROR }
    data class State(val phase: Phase = Phase.IDLE) {
        val label: String? get() = when (phase) {
            Phase.IDLE -> null
            Phase.PREPARING -> "Preparing this model for the first time…"
            Phase.READY -> "Model prepared"
            Phase.STOPPING -> "Stopping model preparation…"
            Phase.ERROR -> "Could not prepare this model. Try again."
        }
    }
    interface Handle : Closeable { val fd: Int }
    interface Pending : Handle
    data class NativeResult(val completed: Boolean, val ownDuplicateFdsClosed: Boolean,
                            val everyOutputByteReadBack: Boolean, val restartRequired: Boolean,
                            val sourceBytes: Long, val targetBytes: Long)
    interface Storage {
        // Implementations use fixed own-files paths and no-follow ancestor/FD checks.
        // Every partial acquisition must close on failure before returning/throwing.
        fun openVerifiedOriginal(original: Original, pins: Pins, current: () -> Unit): Handle
        fun verifiedCache(original: Original, source: Handle, pins: Pins, current: () -> Unit): Prepared?
        fun freshPending(pins: Pins, current: () -> Unit): Pending
        // Called ONLY after real native retirement. Rehash original+derived against
        // pins, fsync, then same-directory atomic target+receipt publication. A cache
        // target without its final receipt is ineligible. Never changes original.
        fun verifyAndPublish(original: Original, source: Handle, pending: Pending, pins: Pins, current: () -> Unit): Prepared
        fun discardUnpublished(pending: Pending)
        // Fixed Orca-owned derived versions/receipts/known temps only, no symlinks;
        // no original download, other model, history, settings or broad cache deletion.
        fun deleteOnlyOrcaDerivedCache()
    }
    interface Lease {
        // Persistent exact-owner latch: run must not clear a cancel that arrived
        // between reserve publication and native dispatch.
        fun cancel()
        // run must register cancellation with its actual private-worker transport,
        // using the existing hard watchdog; no JNI work in the app/UI process.
        suspend fun run(source: Handle, pending: Pending, pins: Pins, current: () -> Unit): NativeResult
        // True only for this exact task joined or its exact private process proven
        // dead. No successful/failed callback or cancel acknowledgment substitutes.
        suspend fun retire(): Boolean
    }
    interface Converter {
        // Publishes a handle BEFORE any native dispatch. Failure here has no native
        // side effect. No hidden inference, model load or changed LOAD watchdog.
        fun reserve(id: Long): Lease
    }
    private class Owner(val id: Long, val epoch: Long) {
        val cancelled = AtomicBoolean(false)
        @Volatile var lease: Lease? = null
        var source: Handle? = null
        var pending: Pending? = null
        var nativeRetired = false
        var published = false
    }
    private val mutex = Mutex()
    private val guard = Any()
    private val ids = AtomicLong()
    private var revision = 0L
    private var deleting = false
    private var active: Owner? = null // Also strongly retains FDs on uncertain retirement.
    private val changes = MutableStateFlow(State())
    val state = changes.asStateFlow()

    private fun cancel(owner: Owner) {
        owner.cancelled.set(true)
        try { owner.lease?.cancel() } catch (_: Exception) { /* retain owner until real retirement */ }
    }
    fun cancel() {
        val owner = synchronized(guard) {
            active?.also { changes.value = State(Phase.STOPPING) }
        }
        if (owner != null) cancel(owner)
    }
    private fun publish(owner: Owner, value: State) = synchronized(guard) {
        if (active === owner && revision == owner.epoch && !deleting) changes.value = value
    }
    private suspend fun retire(owner: Owner): Boolean {
        if (owner.nativeRetired) return true
        val lease = owner.lease ?: return true // reserve has no side effects before publishing a lease
        val joined = withContext(NonCancellable) {
            withTimeoutOrNull(5_000L) { try { lease.retire() } catch (_: Exception) { false } } == true
        }
        if (joined) owner.nativeRetired = true
        return joined
    }
    private fun closeRetired(owner: Owner) {
        check(owner.lease == null || owner.nativeRetired)
        // Leave the owner installed if cleanup fails; never allow another native
        // task or model deletion to race unresolved resources.
        owner.pending?.let { pending ->
            if (!owner.published) storage.discardUnpublished(pending)
            pending.close(); owner.pending = null
        }
        owner.source?.close(); owner.source = null
        synchronized(guard) { if (active === owner) active = null }
    }

    /** Explicit model-install/selection preparation ONLY, before inference reservation/LOAD. */
    suspend fun prepare(original: Original, stillInstalledAndSelected: () -> Unit): Prepared {
        return withContext(Dispatchers.IO) { prepareOnIo(original, stillInstalledAndSelected) }
    }
    private suspend fun prepareOnIo(original: Original, stillInstalledAndSelected: () -> Unit): Prepared {
        val at = synchronized(guard) { check(!deleting); revision }
        return mutex.withLock {
            // A previous failed cleanup may finish asynchronously through exact
            // Binder death. A user retry can retire that retained owner; it never
            // replaces it or closes its descriptors without the real join proof.
            val retained = synchronized(guard) { active }
            if (retained != null) {
                cancel(retained)
                if (!retire(retained)) throw IOException("Model preparation is still stopping")
                closeRetired(retained)
            }
            val pins = checkNotNull(approvedPins()) { "Verified Orca preparation is unavailable" }
            val context = currentCoroutineContext()
            val owner = synchronized(guard) {
                check(!deleting && revision == at && active == null)
                Owner(ids.incrementAndGet().also { check(it > 0) }, ++revision).also {
                    active = it; changes.value = State(Phase.PREPARING)
                }
            }
            fun current() {
                context.ensureActive()
                if (owner.cancelled.get()) throw CancellationException("Model preparation stopped")
                synchronized(guard) { check(!deleting && active === owner && revision == owner.epoch) }
                stillInstalledAndSelected()
            }
            try {
                current(); owner.source = storage.openVerifiedOriginal(original, pins, ::current); current()
                val source = checkNotNull(owner.source)
                storage.verifiedCache(original, source, pins, ::current)?.let { cached ->
                    current(); check(cached.original == original && cached.pins == pins)
                    publish(owner, State(Phase.READY)); return@withLock cached
                }
                owner.pending = storage.freshPending(pins, ::current); current()
                owner.lease = native.reserve(owner.id)
                // Persistent owner cancellation closes the before-publication gap:
                // a cancel that found no lease still prevents the future dispatch.
                current()
                val result = checkNotNull(owner.lease).run(source, checkNotNull(owner.pending), pins, ::current)
                current()
                check(result.completed && !result.restartRequired && result.ownDuplicateFdsClosed && result.everyOutputByteReadBack &&
                    result.sourceBytes == pins.original.bytes && result.targetBytes == pins.derived.bytes)
                check(retire(owner)) { "Model preparation did not retire" }; current()
                val ready = storage.verifyAndPublish(original, source, checkNotNull(owner.pending), pins, ::current)
                owner.published = true
                current(); check(ready.original == original && ready.pins == pins)
                publish(owner, State(Phase.READY)); ready
            } catch (cancelled: CancellationException) {
                publish(owner, State()); throw cancelled
            } catch (failure: Exception) {
                publish(owner, State(Phase.ERROR)); throw failure
            } finally {
                withContext(NonCancellable) {
                    if (owner.lease != null && !owner.nativeRetired) cancel(owner)
                    if (retire(owner)) {
                        try { closeRetired(owner) }
                        catch (failure: Exception) { publish(owner, State(Phase.ERROR)); throw failure }
                    }
                    else publish(owner, State(Phase.ERROR)) // active retains lease+FDs; no cleanup/reuse assertion
                }
            }
        }
    }

    /** Call from LocalModelManager.delete. The deletion fence includes original-file removal. */
    suspend fun deleteAfterPreparationRetires(
        deleteUnderInferenceRetirement: suspend (removeDerived: () -> Unit) -> Unit,
    ) {
        val owner = synchronized(guard) { check(!deleting); deleting = true; ++revision; active }
        if (owner != null) cancel(owner)
        try {
            withContext(Dispatchers.IO + NonCancellable) { mutex.withLock {
                val retained = synchronized(guard) { active }
                if (retained != null) {
                    if (!retire(retained)) throw IOException("Model preparation is still stopping")
                    closeRetired(retained)
                }
                var removed = false
                // Caller retains the EXISTING inference-worker retirement/mutex
                // around BOTH derived cleanup and original modelStore.delete().
                deleteUnderInferenceRetirement {
                    check(!removed); storage.deleteOnlyOrcaDerivedCache(); removed = true
                }
                check(removed)
                changes.value = State()
            } }
        } finally { synchronized(guard) { deleting = false } }
    }

    companion object {
        const val PROFILE = "text_orcamini3_7b_q5"
        val ORIGINAL = Identity(4_651_691_712L, "e37d1123d05ea57f82033200a8ca42a11c708d5c3bb4706c0e931c18b2ea1793")
    }
}
