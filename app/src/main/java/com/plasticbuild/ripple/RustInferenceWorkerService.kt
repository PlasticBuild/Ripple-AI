package com.plasticbuild.ripple

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Root integration must register this nonexported service with android:process=":inference". */
open class RustInferenceWorkerService : Service() {
    private val workerEndpoint get() = RustInferenceWorkerEndpoint.forService(javaClass)
    private fun expectedProcessName(): String? = workerEndpoint?.let { packageName + it.suffix }
    private var retirementDeathRequired = false
    private val main = Handler(Looper.getMainLooper())
    private val execution = Executors.newSingleThreadExecutor { r -> Thread(r, "RustInferenceExecution") }
    private val cancellation = Executors.newSingleThreadExecutor { r -> Thread(r, "RustInferenceCancel") }
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "RustInferenceWatchdog") }
    private val lock = Any()
    private var owner: Owner? = null
    private var closingOwner: Owner? = null
    private var active: Running? = null
    private var lastRequest = 0L
    private var lastNativeId = 0L
    private var idleRetiring = false
    @Volatile private var destroyed = false
    private var privateWorker = false
    private val endpoint = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) { receive(message) }
    })

    private data class Owner(val epoch: Long, val reply: Messenger, val death: IBinder.DeathRecipient)
    private class Running(val owner: Owner, val id: Long, val nativeId: Long, val deadline: Long, val observe: Boolean, val prepareOnly: Boolean) {
        var capabilityOnly = false
        var latencyRun = 0L // Optional DEBUG QA metadata; no inference or retirement authority.
        var directRetained: DirectHexagonRetainedIdentity? = null
        val cancelled = AtomicBoolean(false)
        val retired = AtomicBoolean(false)
        @Volatile var code = RustInferenceWorkerProtocol.OK
        @Volatile var backend = RustInferenceWorkerBackend.CPU
        @Volatile var deadlineTask: ScheduledFuture<*>? = null
        @Volatile var killTask: ScheduledFuture<*>? = null
    }

    override fun onCreate() {
        super.onCreate()
        privateWorker = expectedProcessName()?.let { Application.getProcessName() == it } == true
        // A mistaken manifest must never put a native call or kill watchdog in the UI process.
        if (!privateWorker) stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = if (privateWorker && !destroyed) endpoint.binder else null

    private fun receive(message: Message) {
        if (!privateWorker || destroyed || message.sendingUid != Process.myUid()) return
        try {
            val data = message.data
            if (data.getInt("version") != RustInferenceWorkerProtocol.VERSION) return
            val epoch = data.getLong("epoch")
            val reply = message.replyTo ?: return
            if (message.what == RustInferenceWorkerProtocol.HELLO) {
                if (epoch <= 0) return
                val role = workerEndpoint ?: return
                if (data.getString("endpoint", "answer") != role.wire) return
                val requireDeath = role != RustInferenceWorkerEndpoint.ANSWER || data.getBoolean("requireProcessDeath", false)
                // Even a settings race must retain a death-required owner that can CLOSE.
                // The opt-in and exact experimental model are checked before native work.
                synchronized(lock) {
                    if (owner != null || active != null || idleRetiring) {
                        send(reply, RustInferenceWorkerProtocol.TERMINAL, epoch, 0, Bundle().apply {
                            putInt("code", RustInferenceWorkerProtocol.BUSY); putBoolean("retired", true)
                        }); return
                    }
                    val death = IBinder.DeathRecipient { main.post { detachOwner(epoch, reply.binder) } }
                    reply.binder.linkToDeath(death, 0)
                    owner = Owner(epoch, reply, death)
                    retirementDeathRequired = requireDeath
                    lastRequest = 0L // Monotonic request sequence belongs to this authenticated owner epoch.
                }
                send(reply, RustInferenceWorkerProtocol.READY, epoch, 0, Bundle().apply {
                    putInt("pid", Process.myPid()); putString("endpoint", role.wire)
                    putBoolean("requiresProcessDeath", retirementDeathRequired)
                })
                return
            }
            val current = synchronized(lock) { owner } ?: return
            if (current.epoch != epoch || current.reply.binder != reply.binder) return
            val id = data.getLong("request")
            when (message.what) {
                RustInferenceWorkerProtocol.VULKAN_CAPABILITIES -> {
                    RustInferenceVulkanCapabilityProtocol.validateRequest(workerEndpoint, data)
                    val timeout = data.getLong("timeoutMs")
                    val job = synchronized(lock) {
                        if (active != null || idleRetiring || lastRequest != 0L) null
                        else Running(current, id, nativeIds.incrementAndGet().also { require(it > 0) },
                            SystemClock.elapsedRealtime() + timeout, false, true).also {
                            it.capabilityOnly = true
                            active = it; lastRequest = id; lastNativeId = it.nativeId
                        }
                    }
                    if (job == null) {
                        // A duplicate request cannot manufacture a retired acknowledgement for in-flight work.
                        synchronized(lock) { active }?.let { cancel(it, RustInferenceWorkerProtocol.INVALID); return }
                        send(reply, RustInferenceWorkerProtocol.TERMINAL, epoch, id, Bundle().apply {
                            putInt("code", RustInferenceWorkerProtocol.BUSY); putBoolean("retired", true)
                        }); return
                    }
                    job.deadlineTask = watchdog.schedule({ cancel(job, RustInferenceWorkerProtocol.TIMEOUT) }, timeout, TimeUnit.MILLISECONDS)
                    execution.execute { executeVulkanCapability(job) }
                }
                RustInferenceWorkerProtocol.GENERATE, RustInferenceWorkerProtocol.PREPARE -> {
                    require(workerEndpoint != RustInferenceWorkerEndpoint.VULKAN_CAPABILITY)
                    @Suppress("DEPRECATION")
                    val memory = data.getParcelable<SharedMemory>("memory") ?: return
                    var transferred = false
                    try {
                        val timeout = data.getLong("timeoutMs")
                        if (workerEndpoint == RustInferenceWorkerEndpoint.EXPERIMENT_TASKER) {
                            require(message.what == RustInferenceWorkerProtocol.GENERATE && timeout in 1..LocalTaskRouter.DEADLINE_MILLIS)
                        }
                        require(id > 0 && timeout in 1..RustInferenceWorkerProtocol.MAX_TIMEOUT_MS)
                        require(memory.size in 1..RustInferenceWorkerProtocol.MAX_WIRE_BYTES)
                        val job = synchronized(lock) {
                            if (active != null || idleRetiring || id <= lastRequest ||
                                (workerEndpoint == RustInferenceWorkerEndpoint.EXPERIMENT_TASKER && lastRequest != 0L)) null
                            else Running(current, id, nativeIds.incrementAndGet().also { require(it > 0) },
                                SystemClock.elapsedRealtime() + timeout, data.getBoolean("observe"), message.what == RustInferenceWorkerProtocol.PREPARE).also {
                                if (BuildConfig.DEBUG && packageName == "com.plasticbuild.ripple.qa59" &&
                                    workerEndpoint == RustInferenceWorkerEndpoint.ANSWER && !it.prepareOnly)
                                    it.latencyRun = data.getLong("qaLatencyRun").coerceAtLeast(0L)
                                active = it; lastRequest = id; lastNativeId = it.nativeId
                            }
                        }
                        if (job == null) {
                            send(reply, RustInferenceWorkerProtocol.TERMINAL, epoch, id, Bundle().apply {
                                putInt("code", RustInferenceWorkerProtocol.BUSY); putBoolean("retired", true)
                            }); return
                        }
                        job.deadlineTask = watchdog.schedule({ cancel(job, RustInferenceWorkerProtocol.TIMEOUT) }, timeout, TimeUnit.MILLISECONDS)
                        execution.execute { execute(job, memory) }
                        transferred = true
                    } finally { if (!transferred) memory.close() }
                }
                RustInferenceWorkerProtocol.CANCEL -> synchronized(lock) { active }
                    ?.takeIf { it.id == id && it.owner === current }?.let {
                        // An authenticated own-deadline signal retains its closed TIMEOUT code.
                        // Ordinary/legacy cancellation defaults to CANCELLED and never implies recovery.
                        val reason = RustInferenceCancelReason.fromWire(data.getInt("reason", RustInferenceWorkerProtocol.CANCELLED))
                        cancel(it, reason.wireCode)
                    }
                RustInferenceWorkerProtocol.CLOSE -> {
                    closingOwner = current
                    detachOwner(epoch, reply.binder)
                }
            }
        } catch (_: Exception) {
            // No request text, path, native diagnostic, or image is placed in logs/errors.
            synchronized(lock) { active }?.let { cancel(it, RustInferenceWorkerProtocol.INVALID) }
        }
    }

    /** A fresh endpoint cannot load model files or dispatch generation. Native return drops its device. */
    private fun executeVulkanCapability(job: Running) {
        var entered = false
        var joined = false
        var terminal = Bundle()
        try {
            check(workerEndpoint == RustInferenceWorkerEndpoint.VULKAN_CAPABILITY &&
                retirementDeathRequired && job.capabilityOnly && !processRustUsed && processNpu == null)
            requireCurrent(job)
            entered = true
            val raw = RustInferenceNative.probeVulkan(job.nativeId, remaining(job))
            val result = try { RustInferenceVulkanCapabilityProtocol.fromNative(
                RustInferenceWorkerNativeJson.parse(raw, 1024)) } finally { raw.fill(0) }
            joined = true // Strict native result acknowledges synchronous device drop and zero model/generate.
            requireCurrent(job)
            terminal = RustInferenceVulkanCapabilityProtocol.terminal(result)
        } catch (_: Exception) {
            if (!job.cancelled.get()) cancel(job, if (entered) RustInferenceWorkerProtocol.NATIVE_FAILED else RustInferenceWorkerProtocol.INVALID)
        } catch (_: Throwable) {
            cancel(job, RustInferenceWorkerProtocol.NATIVE_FAILED)
        } finally {
            if (!entered) joined = true
            if (joined) finish(job, terminal)
            else cancel(job, RustInferenceWorkerProtocol.NATIVE_FAILED) // Watchdog/death remains the only proof.
        }
    }

    private fun execute(job: Running, memory: SharedMemory) {
        var request: RustInferenceWorkerRequest? = null
        var enteredNative = false
        var joined = false
        val retention = RustInferenceWorkerRetention(retirementDeathRequired)
        var terminal = Bundle()
        val hashes = arrayOf(MessageDigest.getInstance("SHA-256"), MessageDigest.getInstance("SHA-256"))
        var streamBytes = 0
        var streamSequence = 0
        var latencyLoadStart = 0L
        var latencyLoadEnd = 0L
        var latencyGenerateStart = 0L
        var latencyAnswerSent = false
        try {
            val mapped = memory.mapReadOnly()
            val bytes = try { ByteArray(mapped.remaining()).also(mapped::get) } finally { SharedMemory.unmap(mapped); memory.close() }
            val model = try {
                if (job.prepareOnly) RustInferenceWorkerProtocol.decodePrepare(bytes)
                else RustInferenceWorkerProtocol.decode(bytes).also { request = it }.let { RustInferenceWorkerModel.from(it) }
            } finally { bytes.fill(0) }
            job.backend = model.backend
            if (model.profile != RustInferenceWorkerProfile.QWEN35_TEXT || model.backend != RustInferenceWorkerBackend.CPU ||
                model.cache != RustInferenceWorkerCache.DENSE) job.latencyRun = 0L
            if (retirementDeathRequired && workerEndpoint == RustInferenceWorkerEndpoint.ANSWER) {
                check(LocalHeterogeneousPreferences.enabled(this))
                RustInferenceNpuPolicy.validate(model)
            }
            if (workerEndpoint == RustInferenceWorkerEndpoint.EXPERIMENT_TASKER)
                RustInferenceExperimentTasker.validate(this, requireNotNull(request), remaining(job)) { requireCurrent(job) }
            RustInferenceWorkerModelPaths.validate(model, listOfNotNull(filesDir, noBackupFilesDir, getExternalFilesDir(null)))
            requireCurrent(job)
            observe(job, RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_START))
            val loadStarted = SystemClock.elapsedRealtime()
            if (job.latencyRun != 0L) latencyLoadStart = SystemClock.elapsedRealtimeNanos()
            val loadedBackend: RustInferenceLoadedBackend
            var loadObservation: RustInferenceWorkerObservation? = null
            if (DirectHexagonPolicy.usesEngine(job.backend)) {
                enteredNative = true
                if (processRustUsed) {
                    val raw = RustInferenceNative.release(job.nativeId, remaining(job))
                    try { require(RustInferenceWorkerNativeJson.parse(raw, 32 * 1024).let {
                        it.getBoolean("runtimeRetired") && it.getBoolean("needsReload") }) } finally { raw.fill(0) }
                    processRustUsed = false
                }
                requireCurrent(job)
                npuEngine(model).prepare(job.nativeId, model) { requireCurrent(job) }
                loadedBackend = if (job.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
                    RustInferenceLoadedBackend.LLAMA_CPP_HEXAGON else RustInferenceLoadedBackend.QUALCOMM_NPU
            } else {
                check(processNpu?.touched != true) { "An NPU worker must die before loading Rust." }
                val load = RustInferenceWorkerNativeJson.load(model)
                val loaded = try {
                    enteredNative = true; processRustUsed = true
                    RustInferenceWorkerNativeJson.parse(RustInferenceNative.load(job.nativeId, load, remaining(job)), 32 * 1024)
                } finally { load.fill(0) }
                require(loaded.getBoolean("loaded") && loaded.getBoolean("runtimeRetired") && !loaded.getBoolean("needsReload"))
                loadObservation = RustInferenceWorkerObservation.fromNativeLoad(
                    (SystemClock.elapsedRealtime() - loadStarted).coerceIn(0, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS), loaded, model.backend)
                loadedBackend = loadObservation.loadedBackend
                retention.acknowledgeIdle()
            }
            if (job.latencyRun != 0L) latencyLoadEnd = SystemClock.elapsedRealtimeNanos()
            requireCurrent(job)
            observe(job, loadObservation ?: RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END,
                (SystemClock.elapsedRealtime() - loadStarted).coerceIn(0, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS), loadedBackend))
            if (job.prepareOnly) {
                joined = true
                terminal.putBoolean("prepared", true)
            } else {
                val generation = requireNotNull(request)
                fun piece(channel: Int, bytes: ByteArray): Boolean {
                    // Stamp the actual native-to-Java callback before hashing, Messenger or main-thread delivery.
                    val callbackAt = if (job.latencyRun != 0L) SystemClock.elapsedRealtimeNanos() else 0L
                    return synchronized(hashes) {
                        val validPiece = retention.validatePiece(channel, bytes)
                        if (!isCurrent(job) || job.cancelled.get()) false
                        else try {
                            require(validPiece)
                            require(streamBytes.toLong() + bytes.size <= RustInferenceWorkerProtocol.MAX_RESPONSE_BYTES)
                            require(streamSequence < 8192)
                            hashes[channel].update(bytes); streamBytes += bytes.size; streamSequence++
                            send(job.owner.reply, RustInferenceWorkerProtocol.DELTA, job.owner.epoch, job.id, Bundle().apply {
                                putInt("channel", channel); putInt("sequence", streamSequence); putByteArray("piece", bytes)
                                if (job.latencyRun != 0L && channel == 0 && !latencyAnswerSent) {
                                    latencyAnswerSent = true
                                    putLong("qaLatencyRun", job.latencyRun); putInt("qaLatencyPid", Process.myPid())
                                    putLong("qaLoadStartNs", latencyLoadStart); putLong("qaLoadEndNs", latencyLoadEnd)
                                    putLong("qaGenerateStartNs", latencyGenerateStart); putLong("qaFirstCallbackNs", callbackAt)
                                }
                            })
                        } catch (_: Exception) { retention.invalidate(); cancel(job, RustInferenceWorkerProtocol.NATIVE_FAILED); false }
                    }
                }
                observe(job, RustInferenceWorkerObservation(RustInferenceWorkerStage.GENERATE_START))
                if (job.latencyRun != 0L) latencyGenerateStart = SystemClock.elapsedRealtimeNanos()
                val result = if (DirectHexagonPolicy.usesEngine(job.backend)) {
                    npuEngine(model).generate(job.nativeId, generation, { requireCurrent(job) }) { channel, bytes -> piece(channel, bytes) }
                        .also { joined = true }
                } else {
                    val json = RustInferenceWorkerNativeJson.generate(generation)
                    val sink = RustInferenceTokenSink(job.nativeId, {
                        retention.invalidate(); cancel(job, RustInferenceWorkerProtocol.NATIVE_FAILED)
                    }) { _, channel, bytes -> piece(channel, bytes) }
                    retention.beginNative()
                    val raw = try { RustInferenceNative.generate(job.nativeId, json,
                        generation.messages.flatMap { it.images }.map { it.rgb }.toTypedArray(), remaining(job), sink)
                    } finally { json.fill(0) }
                    val parsed = try { RustInferenceWorkerNativeJson.parse(raw) } finally { raw.fill(0) }
                    // TEMP-B73-DIAG: static failure code only; revert before release.
                    if (!retirementDeathRequired && RustInferenceWorkerNativeJson.retainedFailure(parsed))
                        throw RustInferenceRetainedNativeFailure()
                    joined = parsed.getBoolean("runtimeRetired")
                    require(joined)
                    RustInferenceWorkerResult(parsed.getString("text"), parsed.getString("thinking"), parsed.getString("finishReason"),
                        parsed.getInt("promptTokens"), parsed.getInt("outputTokens"), parsed.getBoolean("needsReload"))
                }
                for ((index, value) in listOf(result.text, result.thinking).withIndex()) {
                    val bytes = RustInferenceWorkerProtocol.utf8(value)
                    try {
                        require(bytes.size <= RustInferenceWorkerProtocol.MAX_RESPONSE_BYTES)
                        require(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(bytes), hashes[index].digest()))
                    } finally { bytes.fill(0) }
                }
                val reason = result.finishReason
                require(reason.length in 1..64 && reason.all { it.code in 32..126 })
                // "unknown" is admitted only for a result produced by the LiteRT-LM NPU engine.
                require(LiteRtNpuPolicy.finishReasonAdmitted(reason, model.profile, job.backend) &&
                    (reason != LiteRtNpuPolicy.FINISH_REASON || processNpu?.provider == LocalNpuProvider.LITERT_LM))
                if (generation.outputMode == RustInferenceWorkerOutputMode.TASK_ROUTE) {
                    require(reason == "stop" && result.thinking.isEmpty() && result.outputTokens in 1..LocalTaskRouter.OUTPUT_TOKENS)
                    // Use the same bounded closed parser as the caller, including its outer-whitespace rules.
                    require(LocalTaskRouter.decode(result.text) != null)
                }
                require(result.promptTokens in 0..4096 && result.outputTokens in 0..generation.maxOutputTokens)
                if (!DirectHexagonPolicy.usesEngine(job.backend) && !result.needsReload)
                    retention.acknowledgeIdle()
                requireCurrent(job)
                terminal = Bundle().apply {
                    putString("finishReason", reason); putInt("promptTokens", result.promptTokens); putInt("outputTokens", result.outputTokens)
                    putBoolean("needsReload", result.needsReload)
                }
            }
        } catch (_: RustInferenceRetainedNativeFailure) {
            joined = retention.cleanFailure(job.code, job.cancelled.get())
            cancel(job, RustInferenceWorkerProtocol.NATIVE_FAILED)
        } catch (failure: Exception) {
            // Isolated debug QA needs the actual contract/native failure; release emits no such log.
            // TEMP-B73-DIAG: static native/validation codes only; revert before release.
            if (BuildConfig.DEBUG && DirectHexagonPolicy.usesEngine(job.backend))
                runCatching { android.util.Log.e("DirectHexagonQA", "Worker request failed", failure) }
            // TEMP-B73-DIAG: static native/validation codes only; revert before release.
            joined = retention.cleanCancellation(job.code, job.cancelled.get())
            if (!job.cancelled.get()) cancel(job, if (enteredNative) RustInferenceWorkerProtocol.NATIVE_FAILED else RustInferenceWorkerProtocol.INVALID)
        } catch (_: LinkageError) {
            retention.released()
            joined = false
            cancel(job, RustInferenceWorkerProtocol.NATIVE_FAILED)
        } catch (_: Throwable) {
            retention.released()
            joined = false
            cancel(job, RustInferenceWorkerProtocol.NATIVE_FAILED)
        } finally {
            memory.close()
            request?.let(RustInferenceWorkerProtocol::retire)
            if (enteredNative && !joined && !DirectHexagonPolicy.usesEngine(job.backend)) {
                retention.released()
                cancel(job, job.code.takeIf { it != RustInferenceWorkerProtocol.OK } ?: RustInferenceWorkerProtocol.NATIVE_FAILED)
                joined = try {
                    val raw = RustInferenceNative.release(job.nativeId, RustInferenceWorkerProtocol.CANCEL_GRACE_MS)
                    try { RustInferenceWorkerNativeJson.parse(raw, 32 * 1024).let { it.getBoolean("runtimeRetired") && it.getBoolean("needsReload") } }
                    finally { raw.fill(0) }
                } catch (_: Exception) { false } catch (_: LinkageError) { false }
            }
            if (!enteredNative) joined = true
            if (joined) {
                if (job.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON &&
                    job.code == RustInferenceWorkerProtocol.OK && !job.cancelled.get())
                    job.directRetained = try { (processNpu as? DirectHexagonWorkerEngine)?.retainedIdentity() }
                        catch (_: Exception) { null } // Optional warmth metadata cannot invalidate joined inference.
                finish(job, terminal, enteredNative && retention.canRetain())
            }
            else cancel(job, RustInferenceWorkerProtocol.NATIVE_FAILED) // Owner remains until self-kill.
        }
    }

    /** At most three typed events; default-off requests send none. */
    private fun observe(job: Running, observation: RustInferenceWorkerObservation) {
        if (job.observe && isCurrent(job) && !job.cancelled.get())
            send(job.owner.reply, RustInferenceWorkerProtocol.OBSERVATION, job.owner.epoch, job.id,
                observation.copy(pid = Process.myPid()).bundle())
    }

    private fun remaining(job: Running): Long = (job.deadline - SystemClock.elapsedRealtime()).also { require(it > 0) }
    private fun isCurrent(job: Running): Boolean = synchronized(lock) { active === job && owner === job.owner && !destroyed }
    private fun requireCurrent(job: Running) { check(isCurrent(job) && !job.cancelled.get()); remaining(job) }

    private fun cancel(job: Running, code: Int) {
        if (job.retired.get() || !job.cancelled.compareAndSet(false, true)) return
        job.code = code
        // Separate queues: a blocked generate or cancel cannot hold the kill watchdog.
        job.killTask = watchdog.schedule({
            if (!job.retired.get() && privateWorker && Application.getProcessName() == expectedProcessName()) {
                Process.killProcess(Process.myPid()) // Never a caller-supplied PID or the main process.
            }
        }, RustInferenceWorkerProtocol.CANCEL_GRACE_MS, TimeUnit.MILLISECONDS)
        cancellation.execute { try {
            if (DirectHexagonPolicy.usesEngine(job.backend)) processNpu?.cancel(job.nativeId)
            else RustInferenceNative.cancel(job.nativeId)
        } catch (_: Exception) { } catch (_: LinkageError) { } }
    }

    private fun finish(job: Running, terminal: Bundle, modelRetained: Boolean = false) {
        // Native return/join is authoritative; cancelling a Future is never retirement proof.
        job.retired.set(true)
        job.deadlineTask?.cancel(false); job.killTask?.cancel(false)
        main.post {
            synchronized(lock) { if (active === job) active = null }
            terminal.putInt("code", job.code); terminal.putBoolean("retired", true)
            if (modelRetained && workerEndpoint == RustInferenceWorkerEndpoint.ANSWER && !retirementDeathRequired &&
                job.code in setOf(RustInferenceWorkerProtocol.OK, RustInferenceWorkerProtocol.CANCELLED,
                    RustInferenceWorkerProtocol.TIMEOUT, RustInferenceWorkerProtocol.NATIVE_FAILED) &&
                job.backend in setOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.VULKAN) &&
                synchronized(lock) { owner === job.owner && !destroyed }) terminal.putBoolean("modelRetained", true)
            job.directRetained?.takeIf {
                job.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON &&
                    job.code == RustInferenceWorkerProtocol.OK && !job.cancelled.get() &&
                    workerEndpoint == RustInferenceWorkerEndpoint.ANSWER && !retirementDeathRequired &&
                    synchronized(lock) { owner === job.owner && !destroyed }
            }?.let { identity ->
                terminal.putBundle(DirectHexagonRetainedIdentity.TERMINAL_KEY, Bundle().apply {
                    identity.fields().forEach { (key, value) -> when (value) {
                        is Int -> putInt(key, value)
                        is Long -> putLong(key, value)
                        is String -> putString(key, value)
                        else -> error("Unknown Direct identity field")
                    } }
                })
                terminal.putInt(DirectHexagonRetainedIdentity.PID_KEY, Process.myPid())
            }
            send(job.owner.reply, RustInferenceWorkerProtocol.TERMINAL, job.owner.epoch, job.id, terminal)
            if (synchronized(lock) { owner == null } || destroyed) releaseIdle()
        }
    }

    private fun detachOwner(epoch: Long, binder: IBinder) {
        val previous = synchronized(lock) {
            owner?.takeIf { it.epoch == epoch && it.reply.binder == binder }?.also { owner = null }
        } ?: return
        previous.reply.binder.unlinkToDeath(previous.death, 0)
        val job = synchronized(lock) { active }
        if (job != null) cancel(job, RustInferenceWorkerProtocol.CANCELLED) else releaseIdle()
    }

    private fun releaseIdle() {
        if (processNpu?.touched == true || (retirementDeathRequired && !processRustUsed)) {
            // Only Binder death acknowledges CLOSE after SDK libraries/leases were touched.
            killPrivateWorker()
            return
        }
        val id = synchronized(lock) {
            if (active != null || idleRetiring) return
            if (lastNativeId == 0L) {
                finishIdleClose()
                return
            }
            idleRetiring = true; lastNativeId
        }
        val done = AtomicBoolean(false)
        val kill = watchdog.schedule({ if (!done.get() && privateWorker) Process.killProcess(Process.myPid()) },
            RustInferenceWorkerProtocol.CANCEL_GRACE_MS, TimeUnit.MILLISECONDS)
        execution.execute {
            val joined = try {
                val raw = RustInferenceNative.release(id, RustInferenceWorkerProtocol.CANCEL_GRACE_MS)
                try { RustInferenceWorkerNativeJson.parse(raw, 32 * 1024).let { it.getBoolean("runtimeRetired") && it.getBoolean("needsReload") } }
                finally { raw.fill(0) }
            } catch (_: Exception) { false } catch (_: LinkageError) { false }
            if (joined) {
                done.set(true); kill.cancel(false); synchronized(lock) { idleRetiring = false }
                main.post { finishIdleClose() }
            }
        }
    }

    private fun finishIdleClose() {
        if (processNpu?.touched == true || retirementDeathRequired) { killPrivateWorker(); return }
        closingOwner?.let {
            closingOwner = null
            send(it.reply, RustInferenceWorkerProtocol.CLOSED, it.epoch, 0, Bundle().apply { putBoolean("retired", true) })
        }
        if (destroyed) { execution.shutdown(); cancellation.shutdown(); watchdog.shutdown() }
    }

    private fun killPrivateWorker() {
        if (privateWorker && Application.getProcessName() == expectedProcessName()) Process.killProcess(Process.myPid())
    }

    /** The provider is a pure function of the validated wire profile; this process never reads a preference for it. */
    private fun npuEngine(model: RustInferenceWorkerModel): RustInferenceNpuWorkerEngine { synchronized(processLock) {
        val provider = if (model.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) LocalNpuProvider.DIRECT_HEXAGON
            else LocalNpuProvider.of(model.profile)
        check(provider != LocalNpuProvider.LITERT_LM) { "The retired LiteRT model cannot be loaded." }
        processNpu?.let { existing ->
            check(existing.provider == provider) { "One NPU provider per worker process." }
            return existing
        }
        val app = applicationContext
        // A build without GenieX has no bridge library; refuse before any load attempt.
        check(provider != LocalNpuProvider.GENIEX || GenieXAvailability.enabled) { "GenieX NPU is not available in this build." }
        return when (provider) {
            LocalNpuProvider.DIRECT_HEXAGON -> {
                DirectHexagonPolicy.requireEnabled()
                DirectHexagonWorkerEngine(verify = { requested, current ->
                    DirectHexagonPolicy.verifyModel(requested, app.noBackupFilesDir, current)
                    DirectHexagonRuntimePack.prepare(app, current)
                }, api = DirectHexagonJniApi, resolveLoad = DirectHexagonModelResolver(app)::resolve,
                    retainedRoot = app.noBackupFilesDir.canonicalPath)
            }
            LocalNpuProvider.GENIEX -> GenieXNpuWorkerEngine(RustInferenceWorkerNpuEngine(acquire = {
                val held = GenieXRuntimePack.acquire(app)
                RustInferenceNpuPack(held.directory, held.manifestSha256, held)
            }, verify = { requested, current -> RustInferenceNpuPolicy.verifyFile(requested, app.noBackupFilesDir, current) }))
            LocalNpuProvider.LITERT_LM -> LiteRtLmNpuEngine(verify = { requested, current ->
                LiteRtNpuPolicy.verifyModel(requested, app.noBackupFilesDir, current)
                LiteRtNpuPolicy.verifyRuntime(File(app.applicationInfo.nativeLibraryDir), current)
            }, runtime = { LiteRtLmSdkRuntime },
                nativeLibraryDir = { File(app.applicationInfo.nativeLibraryDir).canonicalPath },
                cacheDir = { LiteRtNpuPolicy.workerCacheDirectory(app.cacheDir, Process.myPid()).path })
        }.also { processNpu = it }
    } }

    private fun validateModelPaths(request: RustInferenceWorkerRequest) {
        RustInferenceWorkerModelPaths.validate(request,
            listOfNotNull(filesDir, noBackupFilesDir, getExternalFilesDir(null)))
    }

    private fun send(reply: Messenger, what: Int, epoch: Long, request: Long, data: Bundle): Boolean = try {
        data.putInt("version", RustInferenceWorkerProtocol.VERSION); data.putLong("epoch", epoch); data.putLong("request", request)
        reply.send(Message.obtain(null, what).apply { this.data = data }); true
    } catch (_: Exception) { false }

    override fun onUnbind(intent: Intent?): Boolean {
        synchronized(lock) { owner }?.let { detachOwner(it.epoch, it.reply.binder) }
        return false
    }
    override fun onTaskRemoved(rootIntent: Intent?) { synchronized(lock) { active }?.let { cancel(it, RustInferenceWorkerProtocol.CANCELLED) } }
    override fun onDestroy() {
        destroyed = true
        synchronized(lock) { owner }?.let { detachOwner(it.epoch, it.reply.binder) }
        releaseIdle()
        super.onDestroy()
    }

    private companion object {
        private val processLock = Any()
        @Volatile private var processNpu: RustInferenceNpuWorkerEngine? = null
        @Volatile private var processRustUsed = false
        // JNI cancellation IDs are monotonic for the entire child-process lifetime,
        // including Service recreation and replacement of the main-process owner.
        val nativeIds = AtomicLong(0)
    }
}
