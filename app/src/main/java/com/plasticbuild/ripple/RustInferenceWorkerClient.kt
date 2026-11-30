package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import android.system.OsConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One explicit app-owned connection. Caller forwards foreground loss and model deletion. */
internal class RustInferenceWorkerClient private constructor(context: Context,
    private val endpoint: RustInferenceWorkerEndpoint, private val requireProcessDeath: Boolean) {
    constructor(context: Context) : this(context, RustInferenceWorkerEndpoint.ANSWER, false)
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val mutex = Mutex()
    private val epoch = (SecureRandom().nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)
    private val component = endpoint.component(app)
    private val processDeath = CompletableDeferred<Unit>()
    @Volatile private var observedPid: Int? = null
    private var remote: Messenger? = null
    private var ready: CompletableDeferred<Unit>? = null
    private val closedAck = CompletableDeferred<Unit>()
    private val closeReady = CompletableDeferred<Unit>()
    private var bound = false
    // An accepted bind may already have forked the child before its callback.
    // Only explicit bind refusal, CLOSED or Binder death can release tracking.
    private var retirementRequired = false
    @Volatile private var closed = false
    @Volatile private var poisoned = false
    @Volatile private var active: Call? = null
    @Volatile private var preparing: RequestOwner? = null
    @Volatile private var residentModel: RustInferenceWorkerModel? = null
    // Valid only with residentModel; assigned by an authenticated joined terminal.
    @Volatile private var residentOwnerToken: Long = 0L
    private data class DirectResident(val identity: DirectHexagonRetainedIdentity, val owner: RequestOwner,
        val pid: Int, val binder: IBinder)
    private val directResident = AtomicReference<DirectResident?>()
    private var directReadyPid: Int? = null
    private var directReadyBinder: IBinder? = null
    private var remoteDeath: IBinder.DeathRecipient? = null
    private class RequestOwner(val token: Long) { val cancelled = AtomicBoolean(false) }
    private sealed interface Completion {
        data class Generated(val result: RustInferenceWorkerResult) : Completion
        data object Prepared : Completion
        data class VulkanCapability(val value: RustInferenceVulkanCapability) : Completion
    }
    private class Call(val id: Long, val owner: RequestOwner, val onDelta: (Int, String) -> Unit,
        val onObservation: ((RustInferenceWorkerObservation) -> Unit)?, val prepareOnly: Boolean) {
        var capabilityOnly = false
        var cleanupDeadlineMs: Long? = null
        var latencyToken = 0L // Set before dispatch; does not alter the reflected Call constructor.
        var model: RustInferenceWorkerModel? = null
        val result = CompletableDeferred<Completion>()
        val retired = CompletableDeferred<Unit>()
        val answer = StringBuilder()
        val thinking = StringBuilder()
        var bytes = 0
        var sequence = 0
        var failure: Throwable? = null
        var cancellationSent = false
        var retirementProof: RustInferenceRetirementProof? = null
        var terminalCode: Int? = null
        var modelRetained = false
        var directResident: DirectResident? = null
        var invalidResponse = false
    }

    private val reply = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            if (message.sendingUid != Process.myUid()) return
            try {
                val data = message.data
                if (data.getInt("version") != RustInferenceWorkerProtocol.VERSION || data.getLong("epoch") != epoch) return
                val id = data.getLong("request")
                if (id == 0L) {
                    if (message.what == RustInferenceWorkerProtocol.READY) {
                        if (requireProcessDeath) {
                            require(data.getString("endpoint") == endpoint.wire && data.getBoolean("requiresProcessDeath"))
                            val pid = data.getInt("pid")
                            require(pid > 0 && pid != Process.myPid() && (observedPid == null || observedPid == pid))
                            observedPid = pid
                        }
                        // Separate from experimental observedPid and legacy RAM credit.
                        // Old CPU/Vulkan READY fixtures remain compatible; missing/invalid
                        // typed identity can never authenticate Direct residency.
                        val directPid = data.get("pid") as? Int
                        val binder = remote?.binder
                        if (data.get("endpoint") == endpoint.wire && data.get("requiresProcessDeath") == requireProcessDeath &&
                            directPid != null && directPid > 0 && directPid != Process.myPid() && binder?.isBinderAlive == true &&
                            (directReadyPid == null || directReadyPid == directPid)) {
                            directReadyPid = directPid; directReadyBinder = binder
                        } else {
                            directResident.set(null); directReadyPid = null; directReadyBinder = null
                        }
                        closeReady.complete(Unit)
                        ready?.complete(Unit)
                        if (closed && active == null) send(RustInferenceWorkerProtocol.CLOSE, 0, Bundle())
                    }
                    else if (message.what == RustInferenceWorkerProtocol.CLOSED && data.getBoolean("retired") && !requireProcessDeath) closedAck.complete(Unit)
                    else if (message.what == RustInferenceWorkerProtocol.TERMINAL) {
                        directResident.set(null)
                        poisoned = true
                        ready?.completeExceptionally(IllegalStateException("Inference worker unavailable"))
                    }
                    return
                }
                val call = active?.takeIf { it.id == id } ?: return
                when (message.what) {
                    RustInferenceWorkerProtocol.OBSERVATION -> {
                        require(!call.capabilityOnly) { "Capability requests cannot emit inference observations" }
                        if (call.owner.cancelled.get() || call.cancellationSent || call.result.isCompleted) return
                        val observation = RustInferenceWorkerObservation.decode(data)
                        // Optional diagnostics must not fail or cancel a valid inference.
                        try { call.onObservation?.invoke(observation) } catch (_: Exception) { }
                    }
                    RustInferenceWorkerProtocol.DELTA -> {
                        val receivedAt = if (call.latencyToken != 0L) SystemClock.elapsedRealtimeNanos() else 0L
                        require(!call.prepareOnly) { "A load-only request cannot generate text" }
                        if (call.owner.cancelled.get() || call.cancellationSent || call.result.isCompleted) return
                        val channel = data.getInt("channel", -1)
                        val piece = data.getByteArray("piece") ?: error("Missing inference piece")
                        try {
                            require(channel in 0..1 && piece.size in 1..RustInferenceWorkerProtocol.MAX_PIECE_BYTES)
                            require(data.getInt("sequence") == call.sequence + 1 && call.sequence < 8192)
                            require(call.bytes.toLong() + piece.size <= RustInferenceWorkerProtocol.MAX_RESPONSE_BYTES)
                            val text = RustInferenceWorkerProtocol.text(piece)
                            call.sequence++; call.bytes += piece.size
                            (if (channel == 0) call.answer else call.thinking).append(text)
                            if (channel == 0 && call.latencyToken != 0L && data.getLong("qaLatencyRun") == call.latencyToken)
                                QaLocalAnswerLatency.worker(call.latencyToken, data.getInt("qaLatencyPid"),
                                    data.getLong("qaLoadStartNs"), data.getLong("qaLoadEndNs"), data.getLong("qaGenerateStartNs"),
                                    data.getLong("qaFirstCallbackNs"), receivedAt)
                            try { call.onDelta(channel, text) }
                            catch (rejected: Exception) {
                                // Preserve only closed app metadata. A callback's raw error,
                                // rejected answer and prompt must never enter diagnostics.
                                if (call.failure == null) call.failure = RustInferenceWorkerFailure(call.id, call.owner.token,
                                    RustInferenceFailureKind.INVALID_RESPONSE, call.terminalCode, call.retirementProof,
                                    RustInferenceFailureOrigin.CALLBACK, (rejected as? LocalAnswerRejected)?.rejection)
                                throw rejected
                            }
                        } finally { piece.fill(0) }
                    }
                    RustInferenceWorkerProtocol.TERMINAL -> {
                        residentModel = null; directResident.set(null)
                        require(data.get("retired") == true && data.get("code") is Int)
                        val code = data.getInt("code")
                        require(code in RustInferenceWorkerProtocol.OK..RustInferenceWorkerProtocol.CONNECTION_FAILED)
                        if (call.capabilityOnly) require(!data.containsKey("modelRetained"))
                        if (call.capabilityOnly) require(DirectHexagonRetainedIdentity.TERMINAL_FIELDS.none(data::containsKey))
                        val retained = if (data.containsKey("modelRetained")) {
                            require(data.get("modelRetained") is Boolean); data.getBoolean("modelRetained")
                        } else null
                        val completion = if (code == RustInferenceWorkerProtocol.OK || retained == true)
                            terminalCompletion(call, data, code != RustInferenceWorkerProtocol.OK) else null
                        if (retained == true) {
                            require(code in setOf(RustInferenceWorkerProtocol.OK, RustInferenceWorkerProtocol.CANCELLED,
                                RustInferenceWorkerProtocol.TIMEOUT, RustInferenceWorkerProtocol.NATIVE_FAILED))
                            require(!requireProcessDeath && endpoint == RustInferenceWorkerEndpoint.ANSWER &&
                                call.model?.backend in setOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.VULKAN))
                            require(completion !is Completion.Generated || !completion.result.needsReload)
                        }
                        val cancelled = call.owner.cancelled.get() || call.cancellationSent
                        call.directResident = readDirectResident(call, data, code, completion)?.takeIf {
                            !cancelled && call.failure == null && !call.invalidResponse
                        }
                        call.modelRetained = !call.invalidResponse && (retained == true ||
                            retained == null && code == RustInferenceWorkerProtocol.OK && !cancelled &&
                            (completion == Completion.Prepared || completion is Completion.Generated && !completion.result.needsReload))
                        call.terminalCode = code
                        call.retirementProof = RustInferenceRetirementProof.TERMINAL
                        call.retired.complete(Unit)
                        val failure = call.failure
                        if (failure != null) call.result.completeExceptionally(failure)
                        else if (code != RustInferenceWorkerProtocol.OK || cancelled) {
                            call.result.completeExceptionally(RustInferenceWorkerFailure.terminal(
                                call.id, call.owner.token, code, cancelled))
                        } else {
                            call.result.complete(requireNotNull(completion))
                        }
                        call.answer.setLength(0); call.thinking.setLength(0)
                    }
                }
            } catch (_: Exception) {
                residentModel = null; directResident.set(null)
                active?.let { call ->
                    call.invalidResponse = true; call.modelRetained = false
                    if (call.failure == null) call.failure = RustInferenceWorkerFailure(call.id, call.owner.token,
                        RustInferenceFailureKind.INVALID_RESPONSE, call.terminalCode, call.retirementProof,
                        RustInferenceFailureOrigin.PROTOCOL)
                    if (call.retired.isCompleted) call.result.completeExceptionally(requireNotNull(call.failure))
                    else sendCancel(call)
                }
            }
        }
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (name != component || !retirementRequired || closedAck.isCompleted) {
                if (!retirementRequired || closedAck.isCompleted) unbind() else connectionLost()
                return
            }
            if (remote?.binder?.let { it != binder } == true) { connectionLost(); return }
            retirementRequired = true
            remote = Messenger(binder)
            directResident.set(null); directReadyPid = null; directReadyBinder = null
            val death = IBinder.DeathRecipient { main.post { processDied(binder) } }
            remoteDeath = death
            try {
                binder.linkToDeath(death, 0)
                send(RustInferenceWorkerProtocol.HELLO, 0, Bundle().apply {
                    putString("endpoint", endpoint.wire); putBoolean("requireProcessDeath", requireProcessDeath)
                })
            } catch (_: Exception) {
                if (!binder.isBinderAlive) processDied(binder) else connectionLost()
            }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            val binder = remote?.binder
            if (binder != null && !binder.isBinderAlive) processDied(binder)
            else connectionLost()
        }
        override fun onBindingDied(name: ComponentName) { connectionLost() }
        override fun onNullBinding(name: ComponentName) {
            poisoned = true
            ready?.completeExceptionally(IllegalStateException("Inference service unavailable"))
            if (!retirementRequired || closedAck.isCompleted) unbind() else connectionLost()
        }
    }

    /** Returns a capability value only after this dedicated no-model process is proven dead.
     * A failed cleanup retains tracking; the future Auto caller must retain this client/reservation.
     * No runtime caller is added by this patch. timeoutMs includes connection, probe and cleanup. */
    suspend fun probeVulkanCapability(timeoutMs: Long, ownerToken: Long): RustInferenceVulkanCapability = mutex.withLock {
        require(endpoint == RustInferenceWorkerEndpoint.VULKAN_CAPABILITY && requireProcessDeath)
        require(timeoutMs in (RustInferenceVulkanCapabilityProtocol.CLEANUP_RESERVE_MS + 1)..RustInferenceVulkanCapabilityProtocol.MAX_TOTAL_MS)
        require(ownerToken > 0 && !closed && !poisoned && ready == null && active == null)
        val ownership = RequestOwner(ownerToken)
        preparing = ownership
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val operationDeadline = deadline - RustInferenceVulkanCapabilityProtocol.CLEANUP_RESERVE_MS
        try {
            var initiatingFailure: Throwable? = null
            val value = try {
                withContext(Dispatchers.Main.immediate) {
                    val wait = ensureBound()
                    withTimeout(RustInferenceVulkanCapabilityProtocol.remaining(operationDeadline, SystemClock.elapsedRealtime())) { wait.await() }
                    check(!closed && !poisoned && active == null && !ownership.cancelled.get())
                    val id = ids.incrementAndGet().also { check(it > 0) }
                    val call = Call(id, ownership, { _, _ -> error("Capability emitted text") }, null, true).also {
                        it.capabilityOnly = true; it.cleanupDeadlineMs = deadline
                    }
                    active = call
                    val completion = runCall(call, operationDeadline) { remaining ->
                        send(RustInferenceWorkerProtocol.VULKAN_CAPABILITIES, id, Bundle().apply { putLong("timeoutMs", remaining) })
                    }
                    (completion as Completion.VulkanCapability).value
                }
            } catch (failure: Throwable) {
                initiatingFailure = failure
                throw failure
            } finally {
                try { closeCapabilityBefore(deadline) }
                catch (cleanup: Throwable) {
                    val original = initiatingFailure
                    if (original != null) { if (original !== cleanup) original.addSuppressed(cleanup) } else throw cleanup
                }
            }
            // Keep the preparing owner reachable through death/PID cleanup. A terminal
            // value is not permission to publish after Stop or foreground revocation.
            return@withLock withContext(Dispatchers.Main.immediate) {
                currentCoroutineContext().ensureActive()
                if (ownership.cancelled.get()) throw CancellationException("Capability owner cancelled")
                value
            }
        } finally { if (preparing === ownership) preparing = null }
    }

    /** Never treats CLOSED, connection loss, elapsed time or cancelling a Future as process death. */
    private suspend fun closeCapabilityBefore(deadline: Long) = withContext(Dispatchers.Main.immediate + NonCancellable) {
        check(endpoint == RustInferenceWorkerEndpoint.VULKAN_CAPABILITY && requireProcessDeath)
        closed = true; residentModel = null; directResident.set(null) // Normal close is not external owner revocation.
        fun remaining() = RustInferenceVulkanCapabilityProtocol.remaining(deadline, SystemClock.elapsedRealtime())
        try {
            active?.let { call ->
                sendCancel(call)
                withTimeout(remaining()) { call.retired.await() }
            }
            if (!retirementRequired) { unbind(); return@withContext }
            if (!processDeath.isCompleted) {
                withTimeout(remaining()) { closeReady.await() }
                if (!processDeath.isCompleted) send(RustInferenceWorkerProtocol.CLOSE, 0, Bundle())
                withTimeout(remaining()) { processDeath.await() }
            }
            val pid = requireNotNull(observedPid) { "Capability process identity is unconfirmed" }
            withTimeout(remaining()) {
                while (true) {
                    val alive = try { android.system.Os.kill(pid, 0); true }
                    catch (failure: android.system.ErrnoException) {
                        when (failure.errno) {
                            OsConstants.ESRCH -> false
                            OsConstants.EPERM -> true
                            else -> throw failure
                        }
                    }
                    if (!alive) break
                    kotlinx.coroutines.delay(10)
                }
            }
            unbind()
        } catch (failure: Throwable) {
            poisoned = true // Retain the exact remote/death tracking while cleanup is unconfirmed.
            throw failure
        }
    }

    /** Cleanup-only retry of this retained capability owner; never binds or loads a model. */
    internal suspend fun retireVulkanCapabilityWithin(timeoutMs: Long) {
        require(timeoutMs in 1..RustInferenceVulkanCapabilityProtocol.MAX_TOTAL_MS)
        closeCapabilityBefore(SystemClock.elapsedRealtime() + timeoutMs)
    }

    suspend fun generate(request: RustInferenceWorkerRequest, timeoutMs: Long, ownerToken: Long = 0L,
                         onObservation: ((RustInferenceWorkerObservation) -> Unit)? = null,
                         admitModel: ((Boolean) -> Unit)? = null,
                         expectedResidentOwner: Long? = null,
                         onDelta: (channel: Int, text: String) -> Unit): RustInferenceWorkerResult =
        (execute(timeoutMs, ownerToken, false, RustInferenceWorkerModel.from(request), { RustInferenceWorkerProtocol.plan(request) }, onObservation, admitModel, expectedResidentOwner, null, onDelta)
            as Completion.Generated).result

    /** Named Direct admission overload; preserve all old positional/trailing-lambda calls. */
    suspend fun generate(request: RustInferenceWorkerRequest, timeoutMs: Long, ownerToken: Long = 0L,
                         onObservation: ((RustInferenceWorkerObservation) -> Unit)? = null,
                         admitModel: ((Boolean) -> Unit)? = null,
                         expectedResidentOwner: Long? = null,
                         admitDirectModel: ((Boolean) -> Unit)?,
                         onDelta: (channel: Int, text: String) -> Unit): RustInferenceWorkerResult =
        (execute(timeoutMs, ownerToken, false, RustInferenceWorkerModel.from(request), { RustInferenceWorkerProtocol.plan(request) },
            onObservation, admitModel, expectedResidentOwner, admitDirectModel, onDelta) as Completion.Generated).result

    suspend fun prepare(model: RustInferenceWorkerModel, timeoutMs: Long, ownerToken: Long,
        admitModel: ((Boolean) -> Unit)? = null, expectedResidentOwner: Long? = null,
        admitDirectModel: ((Boolean) -> Unit)? = null) {
        check(execute(timeoutMs, ownerToken, true, model, { RustInferenceWorkerProtocol.planPrepare(model) }, null, admitModel, expectedResidentOwner, admitDirectModel) { _, _ -> }
            === Completion.Prepared)
    }

    private suspend fun execute(timeoutMs: Long, ownerToken: Long, prepareOnly: Boolean, model: RustInferenceWorkerModel, encode: () -> RustInferenceWorkerProtocol.WirePlan,
        onObservation: ((RustInferenceWorkerObservation) -> Unit)?, admitModel: ((Boolean) -> Unit)?,
        expectedResidentOwner: Long?, admitDirectModel: ((Boolean) -> Unit)?, onDelta: (Int, String) -> Unit): Completion = mutex.withLock {
        require(timeoutMs in 1..RustInferenceWorkerProtocol.MAX_TIMEOUT_MS)
        require(ownerToken >= 0L)
        require(expectedResidentOwner == null || expectedResidentOwner >= 0L)
        val ownership = RequestOwner(ownerToken)
        preparing = ownership
        try {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        // Bounded preparation must return its descriptor for finally-close even when the caller cancels.
        val memory = withContext(Dispatchers.IO + NonCancellable) {
            if (ownership.cancelled.get()) throw CancellationException("Inference owner cancelled")
            val plan = encode()
            val shared = SharedMemory.create("Ripple inference request", plan.size)
            try {
                val mapped = shared.mapReadWrite()
                try { plan.writeTo(mapped) } finally { SharedMemory.unmap(mapped) }
                check(shared.setProtect(OsConstants.PROT_READ))
                shared
            } catch (failure: Throwable) { shared.close(); throw failure }
        }
        // The Binder transaction dups the descriptor into the worker, so after a
        // successful dispatch the client copy only pins the request region (prompt +
        // images) for the whole generation. Close it right after send() returns; the
        // worker closes its own dup after copying the bytes out, which frees the region.
        var dispatched = false
        try {
            withContext(Dispatchers.Main.immediate) {
                check(!closed && !poisoned && active == null)
                if (ownership.cancelled.get()) throw CancellationException("Inference owner cancelled")
                val wait = ensureBound()
                try {
                    withTimeout((deadline - SystemClock.elapsedRealtime()).coerceAtMost(10_000L).coerceAtLeast(1L)) { wait.await() }
                } catch (failure: Throwable) {
                    poisoned = true
                    if (!retirementRequired || closedAck.isCompleted) unbind()
                    throw failure
                }
                // closeAndJoin can retire the connection while the READY handshake is suspended.
                check(!closed && !poisoned && active == null)
                if (ownership.cancelled.get()) throw CancellationException("Inference owner cancelled")
                // A replacement/dead worker cannot inherit preflight warm-memory credit.
                admitModel?.invoke(residentMatches(model, expectedResidentOwner))
                if (ownership.cancelled.get()) throw CancellationException("Inference owner cancelled")
                // QA Direct reserve admission is a separate callback, freshly
                // authenticated after READY. Legacy residentMatches stays CPU/Vulkan.
                admitDirectModel?.invoke(directResidentMatches(model, expectedResidentOwner))
                if (ownership.cancelled.get()) throw CancellationException("Inference owner cancelled")
                residentModel = null; directResident.set(null)
                val id = ids.incrementAndGet().also { check(it > 0) }
                val call = Call(id, ownership, onDelta, onObservation, prepareOnly).also {
                    it.model = model
                    if (!prepareOnly && endpoint == RustInferenceWorkerEndpoint.ANSWER && !requireProcessDeath)
                        it.latencyToken = QaLocalAnswerLatency.claimClient()
                }
                active = call
                runCall(call, deadline) { remaining ->
                    send(if (prepareOnly) RustInferenceWorkerProtocol.PREPARE else RustInferenceWorkerProtocol.GENERATE, id, Bundle().apply {
                        putParcelable("memory", memory); putLong("timeoutMs", remaining)
                        putBoolean("observe", onObservation != null)
                        if (call.latencyToken != 0L) putLong("qaLatencyRun", call.latencyToken)
                    })
                    memory.close()
                    dispatched = true
                }
            }
        } finally { if (!dispatched) memory.close() }
        } catch (failure: Throwable) { directResident.set(null); throw failure }
        finally { if (preparing === ownership) preparing = null }
    }

    /** Shared dispatch/retirement boundary; transport setup and SharedMemory stay caller-owned. */
    private suspend fun runCall(call: Call, deadline: Long, dispatch: (Long) -> Unit): Completion {
        try {
            val remaining = deadline - SystemClock.elapsedRealtime()
            check(remaining > 0)
            dispatch(remaining)
            return awaitInferenceOwnDeadline(remaining) { call.result.await() }
        } catch (failure: Throwable) {
            residentModel = null; directResident.set(null)
            // A callback may already have rejected a DELTA and requested cancellation
            // before this await expires. Preserve that first closed failure category.
            val initiatingFailure = call.failure ?: failure
            call.failure = initiatingFailure
            val cancelReason = if (failure is InferenceOwnDeadline &&
                currentCoroutineContext().isActive && !call.owner.cancelled.get())
                RustInferenceCancelReason.OWN_DEADLINE else RustInferenceCancelReason.OWNER_CANCELLED
            // Await actual join or process death even after coroutine cancellation.
            withContext(NonCancellable) {
                sendCancel(call, cancelReason)
                val retirementMs = call.cleanupDeadlineMs?.let {
                    (it - SystemClock.elapsedRealtime()).coerceIn(0L, 2_000L)
                } ?: 2_000L
                if (retirementMs == 0L || !awaitInferenceRetirement(call.retired, retirementMs)) poisoned = true
            }
            // Outer cancellation/Stop always wins, even if a terminal races the join wait.
            currentCoroutineContext().ensureActive()
            if (call.owner.cancelled.get()) throw RustInferenceWorkerFailure(call.id, call.owner.token,
                RustInferenceFailureKind.CANCELLED, call.terminalCode, call.retirementProof)
            if (initiatingFailure is InferenceOwnDeadline || initiatingFailure is RustInferenceWorkerFailure) {
                val kind = when {
                    // A failed DELTA/callback can initiate cleanup itself. Its cancellation
                    // acknowledgment proves retirement, not a new user cancellation cause.
                    initiatingFailure is RustInferenceWorkerFailure -> initiatingFailure.kind
                    call.terminalCode == RustInferenceWorkerProtocol.CANCELLED -> RustInferenceFailureKind.CANCELLED
                    call.terminalCode != null && call.terminalCode !in setOf(RustInferenceWorkerProtocol.OK,
                        RustInferenceWorkerProtocol.TIMEOUT, RustInferenceWorkerProtocol.NATIVE_FAILED) -> RustInferenceFailureKind.REQUEST_REJECTED
                    else -> RustInferenceFailureKind.DEADLINE
                }
                throw RustInferenceWorkerFailure(call.id, call.owner.token, kind,
                    call.terminalCode, call.retirementProof,
                    (initiatingFailure as? RustInferenceWorkerFailure)?.origin,
                    (initiatingFailure as? RustInferenceWorkerFailure)?.answerRejection)
            }
            throw initiatingFailure
        } finally {
            finishCall(call)
        }
    }

    private fun terminalCompletion(call: Call, data: Bundle, allowEmpty: Boolean): Completion? {
        if (call.capabilityOnly) {
            require(!allowEmpty && call.model == null && call.sequence == 0 && call.bytes == 0 &&
                call.answer.isEmpty() && call.thinking.isEmpty() && !call.invalidResponse)
            return Completion.VulkanCapability(RustInferenceVulkanCapabilityProtocol.fromTerminal(data))
        }
        val directFields = if (call.model?.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON &&
            DirectHexagonRetainedIdentity.TERMINAL_FIELDS.any(data::containsKey)) {
            require(DirectHexagonRetainedIdentity.TERMINAL_FIELDS.all(data::containsKey))
            DirectHexagonRetainedIdentity.TERMINAL_FIELDS
        } else emptySet()
        val keys = data.keySet() - "modelRetained" - directFields
        val base = setOf("version", "epoch", "request", "code", "retired")
        if (allowEmpty && keys == base) return null
        if (call.prepareOnly) {
            require(data.get("prepared") is Boolean)
            RustInferenceWorkerProtocol.validatePreparedTerminal(keys, data.getBoolean("prepared"))
            return Completion.Prepared
        }
        require(keys == base + setOf("finishReason", "promptTokens", "outputTokens", "needsReload"))
        require(data.get("finishReason") is String && data.get("promptTokens") is Int &&
            data.get("outputTokens") is Int && data.get("needsReload") is Boolean)
        val reason = requireNotNull(data.getString("finishReason"))
        require(reason.length in 1..64 && reason.all { it.code in 32..126 })
        val model = requireNotNull(call.model)
        require(LiteRtNpuPolicy.finishReasonAdmitted(reason, model.profile, model.backend))
        require(data.getInt("promptTokens") in 0..4096 && data.getInt("outputTokens") in 0..1024)
        return Completion.Generated(RustInferenceWorkerResult(call.answer.toString(), call.thinking.toString(), reason,
            data.getInt("promptTokens"), data.getInt("outputTokens"), data.getBoolean("needsReload")))
    }

    private fun readDirectResident(call: Call, data: Bundle, code: Int, completion: Completion?): DirectResident? {
        if (DirectHexagonRetainedIdentity.TERMINAL_FIELDS.none(data::containsKey)) return null
        require(DirectHexagonRetainedIdentity.TERMINAL_FIELDS.all(data::containsKey) &&
            !call.capabilityOnly && !requireProcessDeath && endpoint == RustInferenceWorkerEndpoint.ANSWER &&
            code == RustInferenceWorkerProtocol.OK &&
            (completion == Completion.Prepared || completion is Completion.Generated && !completion.result.needsReload))
        val model = requireNotNull(call.model)
        require(model.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
        val binder = requireNotNull(remote?.binder)
        require(bound && retirementRequired && closeReady.isCompleted && binder.isBinderAlive && directReadyBinder === binder)
        val pid = data.get(DirectHexagonRetainedIdentity.PID_KEY) as? Int ?: error("Missing Direct worker PID")
        require(pid > 0 && pid != Process.myPid() && pid == directReadyPid)
        val fields = data.get(DirectHexagonRetainedIdentity.TERMINAL_KEY) as? Bundle ?: error("Missing Direct retained descriptor")
        val expected = DirectHexagonRetainedIdentity.expected(model, app.noBackupFilesDir.canonicalPath)
        require(fields.keySet() == expected.fields().keys)
        val identity = DirectHexagonRetainedIdentity.decode(fields.keySet().associateWith { fields.get(it) },
            model, app.noBackupFilesDir.canonicalPath)
        return DirectResident(identity, call.owner, pid, binder)
    }

    private fun finishCall(call: Call) {
        residentModel = null; directResident.set(null)
        if (call.retired.isCompleted && active === call) {
            active = null
            val model = call.model
            if (call.retirementProof == RustInferenceRetirementProof.TERMINAL && call.modelRetained && !call.invalidResponse &&
                !requireProcessDeath && endpoint == RustInferenceWorkerEndpoint.ANSWER && model != null &&
                model.backend in setOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.VULKAN) &&
                reusable() && bound && retirementRequired && closeReady.isCompleted && remote?.binder?.isBinderAlive == true) {
                residentOwnerToken = call.owner.token
                residentModel = model
            }
            call.directResident?.takeIf { candidate ->
                call.retirementProof == RustInferenceRetirementProof.TERMINAL &&
                    call.terminalCode == RustInferenceWorkerProtocol.OK && call.failure == null && !call.invalidResponse &&
                    !call.cancellationSent && !call.owner.cancelled.get() && model != null &&
                    directCandidateMatches(candidate, model)
            }?.let {
                directResident.set(it)
                if (it.owner.cancelled.get()) directResident.compareAndSet(it, null)
            }
        } else poisoned = true
        call.answer.setLength(0); call.thinking.setLength(0)
    }

    /** Nonblocking signal. Existing runtime integration decides permitted background work. */
    fun cancelActive() {
        directResident.set(null)
        val ownership = preparing ?: active?.owner ?: return
        cancelOwner(ownership)
    }
    /** Model deletion cancels only the exact captured owner, including request preparation. */
    fun cancelRequest(ownerToken: Long) {
        directResident.get()?.takeIf { it.owner.token == ownerToken }?.let { directResident.compareAndSet(it, null) }
        val ownership = preparing ?: active?.owner ?: return
        if (ownership.token == ownerToken) cancelOwner(ownership)
    }
    private fun cancelOwner(ownership: RequestOwner) {
        residentModel = null
        ownership.cancelled.set(true)
        directResident.set(null)
        main.post { active?.takeIf { it.owner === ownership }?.let { sendCancel(it) } }
    }
    fun onForegroundLost() = cancelActive()
    fun reusable(): Boolean = !closed && !poisoned
    fun canStart(): Boolean = reusable() && active == null && preparing == null

    /** Only an authenticated joined terminal supplies exact same-worker Rust reuse credit. */
    internal suspend fun hasResidentModel(model: RustInferenceWorkerModel, expectedOwner: Long? = null): Boolean = withContext(Dispatchers.Main.immediate) {
        canStart() && residentMatches(model, expectedOwner)
    }
    /** Authenticated Direct warmth only; never legacy CPU/Vulkan reuse or passive RAM credit. */
    internal suspend fun hasDirectResidentModel(model: RustInferenceWorkerModel, expectedOwner: Long? = null): Boolean =
        withContext(Dispatchers.Main.immediate) { canStart() && directResidentMatches(model, expectedOwner) }

    private fun directResidentMatches(model: RustInferenceWorkerModel, expectedOwner: Long? = null): Boolean {
        val value = directResident.get() ?: return false
        return directCandidateMatches(value, model, expectedOwner) && directResident.get() === value
    }
    private fun directCandidateMatches(value: DirectResident, model: RustInferenceWorkerModel, expectedOwner: Long? = null): Boolean {
        if (requireProcessDeath || endpoint != RustInferenceWorkerEndpoint.ANSWER ||
            model.backend != RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON || value.owner.cancelled.get() ||
            !reusable() || !bound || !retirementRequired || !closeReady.isCompleted ||
            remote?.binder !== value.binder || directReadyBinder !== value.binder || !value.binder.isBinderAlive ||
            value.pid != directReadyPid || value.pid <= 0 || value.pid == Process.myPid() ||
            value.identity.original != model || expectedOwner != null && (expectedOwner <= 0 || value.owner.token != expectedOwner)) return false
        return try { value.identity == DirectHexagonRetainedIdentity.expected(model, app.noBackupFilesDir.canonicalPath) }
        catch (_: IllegalArgumentException) { false }
    }
    /** A refused dispatch must not relabel genuinely retained weights as the failed new generation. */
    internal suspend fun hasResidentGeneration(expectedOwner: Long, modelPath: String, projectorPath: String): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val model = residentModel ?: return@withContext false
            canStart() && model.model == modelPath && model.projector == projectorPath && residentMatches(model, expectedOwner)
        }

    private fun residentMatches(model: RustInferenceWorkerModel, expectedOwner: Long? = null): Boolean =
        !requireProcessDeath && endpoint == RustInferenceWorkerEndpoint.ANSWER &&
            (model.backend == RustInferenceWorkerBackend.CPU || model.backend == RustInferenceWorkerBackend.VULKAN) &&
            reusable() && bound && retirementRequired && closeReady.isCompleted && remote?.binder?.isBinderAlive == true && residentModel == model &&
            (expectedOwner == null || expectedOwner > 0L && residentOwnerToken == expectedOwner)

    /** Deletion/owner disposal waits for retirement before releasing this connection. */
    suspend fun closeAndJoin() = withContext(Dispatchers.Main.immediate + NonCancellable) {
        residentModel = null; directResident.set(null)
        closed = true
        preparing?.cancelled?.set(true)
        val call = active
        if (call != null) {
            sendCancel(call)
            try { withTimeout(2_000L) { call.retired.await() } }
            catch (_: Exception) { poisoned = true; throw IllegalStateException("Inference worker retirement unconfirmed") }
        }
        if (closedAck.isCompleted) {
            unbind()
        } else if (retirementRequired) {
            try {
                // A prior timed-out CLOSE may still complete; resending never
                // changes the proof requirement and keeps the death recipient.
                // Keep a pending bind alive through cancellation so its late owner can CLOSE.
                if (remote == null || requireProcessDeath) withTimeout(10_000L) { closeReady.await() }
                if (!closedAck.isCompleted) send(RustInferenceWorkerProtocol.CLOSE, 0, Bundle())
                withTimeout(2_000L) { closedAck.await() }
                unbind()
            } catch (_: Exception) {
                poisoned = true
                // Keep remote + death tracking. A second close cannot turn a
                // missing connection into a successful release acknowledgement.
                throw IllegalStateException("Inference model release unconfirmed")
            }
        } else {
            // No bind was dispatched, or Android explicitly refused it.
            unbind()
        }
    }

    /** Experimental endpoints cannot turn CLOSED/connection loss into process death. */
    suspend fun closeAndProveProcessDeath() = withContext(NonCancellable) {
        check(requireProcessDeath)
        closeAndJoin()
        check(!retirementRequired || processDeath.isCompleted) { "Experimental process death is unconfirmed" }
        check(!retirementRequired || observedPid != null) { "Experimental process identity is unconfirmed" }
        observedPid?.let { pid ->
            withTimeout(3_000L) {
                while (true) {
                    val alive = try { android.system.Os.kill(pid, 0); true }
                    catch (failure: android.system.ErrnoException) {
                        when (failure.errno) {
                            OsConstants.ESRCH -> false
                            OsConstants.EPERM -> true
                            else -> throw failure
                        }
                    }
                    if (!alive) break
                    kotlinx.coroutines.delay(10)
                }
            }
        }
    }

    /** DEBUG diagnostics repeat the existing death proof; they never release admission. */
    internal fun debugProcessDeathReceipt(): LocalExperimentDeathReceipt? {
        if (!BuildConfig.DEBUG || !requireProcessDeath || !processDeath.isCompleted) return null
        val pid = observedPid ?: return null
        val absent = try { android.system.Os.kill(pid, 0); false }
        catch (failure: android.system.ErrnoException) { failure.errno == OsConstants.ESRCH }
        return LocalExperimentDeathReceipt(pid, binderDeath = true, processAbsent = absent)
    }

    private fun ensureBound(): CompletableDeferred<Unit> {
        ready?.let { return it }
        val pending = CompletableDeferred<Unit>()
        ready = pending
        retirementRequired = true
        bound = app.bindService(Intent().setComponent(component), connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            retirementRequired = false
            poisoned = true
            pending.completeExceptionally(IllegalStateException("Inference service not registered"))
        }
        return pending
    }

    private fun sendCancel(call: Call, reason: RustInferenceCancelReason = RustInferenceCancelReason.OWNER_CANCELLED) {
        if (call.retired.isCompleted || call.cancellationSent) return
        call.cancellationSent = true
        try { send(RustInferenceWorkerProtocol.CANCEL, call.id, Bundle().apply { putInt("reason", reason.wireCode) }) }
        catch (_: Exception) { connectionLost() }
    }

    private fun send(what: Int, id: Long, data: Bundle) {
        data.putInt("version", RustInferenceWorkerProtocol.VERSION); data.putLong("epoch", epoch); data.putLong("request", id)
        (remote ?: error("Inference connection absent")).send(Message.obtain(null, what).apply { this.data = data; replyTo = reply })
    }

    private fun processDied(binder: IBinder) {
        if (remote?.binder != binder) return
        residentModel = null; directResident.set(null)
        ready?.completeExceptionally(IllegalStateException("Inference process ended"))
        active?.let {
            it.retirementProof = RustInferenceRetirementProof.BINDER_DEATH
            it.retired.complete(Unit)
            it.result.completeExceptionally(it.failure ?: RustInferenceWorkerFailure(it.id, it.owner.token,
                if (it.owner.cancelled.get()) RustInferenceFailureKind.CANCELLED else RustInferenceFailureKind.INFERENCE_FAILURE,
                it.terminalCode, it.retirementProof))
            it.answer.setLength(0); it.thinking.setLength(0)
        }
        processDeath.complete(Unit)
        closedAck.complete(Unit) // The hosting process died; its native weights cannot survive it.
        poisoned = true
        unbind()
    }

    private fun connectionLost() {
        residentModel = null; directResident.set(null)
        poisoned = true
        ready?.completeExceptionally(IllegalStateException("Inference connection lost"))
        // Binding loss alone is not join proof; keep the owner until terminal or Binder death.
        active?.let {
            if (it.failure == null) it.failure = RustInferenceWorkerFailure(it.id, it.owner.token,
                RustInferenceFailureKind.CONNECTION_FAILED, it.terminalCode, it.retirementProof)
            if (!it.cancellationSent) sendCancel(it)
        }
    }

    private fun unbind() {
        directResident.set(null); directReadyPid = null; directReadyBinder = null
        remoteDeath?.let { death -> try { remote?.binder?.unlinkToDeath(death, 0) } catch (_: Exception) { } }
        remoteDeath = null
        if (bound) { bound = false; try { app.unbindService(connection) } catch (_: IllegalArgumentException) { } }
        remote = null
    }

    companion object {
        internal fun vulkanCapabilities(context: Context) = RustInferenceWorkerClient(context, RustInferenceWorkerEndpoint.VULKAN_CAPABILITY, true)
        internal fun experimentTasker(context: Context) = RustInferenceWorkerClient(context, RustInferenceWorkerEndpoint.EXPERIMENT_TASKER, true)
        internal fun experimentAnswer(context: Context) = RustInferenceWorkerClient(context, RustInferenceWorkerEndpoint.ANSWER, true)
        // Binder request IDs belong to this main process; the child assigns separate native IDs.
        val ids = AtomicLong((SecureRandom().nextLong() and Long.MAX_VALUE) ushr 1)
    }
}
