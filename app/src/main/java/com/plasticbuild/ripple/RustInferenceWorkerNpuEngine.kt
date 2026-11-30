package com.plasticbuild.ripple

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Retains the verified FileLock owner until the private process dies. */
internal data class RustInferenceNpuPack(val directory: String, val manifestSha256: String, val lease: Any)

internal interface RustInferenceNpuBridge {
    fun initialize(directory: String): Array<String>
    fun load(id: Long, model: String): Long
    fun generate(session: Long, id: Long, request: RustInferenceWorkerRequest, seed: Int, delta: (String) -> Boolean): Array<String>
    fun cancel(session: Long, id: Long): Boolean
}

/** All SDK calls except matched cancel run synchronously on the Service execution lane. */
internal class RustInferenceWorkerNpuEngine(
    private val acquire: () -> RustInferenceNpuPack,
    private val verify: (RustInferenceWorkerModel, () -> Unit) -> Unit,
    private val bridge: RustInferenceNpuBridge = NativeBridge,
    private val randomSeed: () -> Int = { SecureRandom().nextInt(Int.MAX_VALUE) + 1 },
) {
    private class Active(val id: Long, @Volatile var session: Long) { val cancelled = AtomicBoolean(false) }
    private val active = AtomicReference<Active?>()
    private var pack: RustInferenceNpuPack? = null
    private var model: RustInferenceWorkerModel? = null
    private var session = 0L
    @Volatile private var initialized = false
    @Volatile var touched = false; private set
    @Volatile var poisoned = false; private set

    private fun <T> operation(id: Long, current: () -> Unit, block: (Active, () -> Unit) -> T): T {
        require(id > 0); check(!poisoned)
        val owner = Active(id, session)
        check(active.compareAndSet(null, owner))
        fun checkOwner() { check(active.get() === owner && !owner.cancelled.get()); current() }
        try { checkOwner(); return block(owner, ::checkOwner) }
        catch (failure: Throwable) { poisoned = true; throw failure }
        finally { active.compareAndSet(owner, null) }
    }

    fun prepare(id: Long, requested: RustInferenceWorkerModel, current: () -> Unit) = operation(id, current) { owner, checkOwner ->
        RustInferenceNpuPolicy.validate(requested)
        if (session != 0L) { check(model == requested); checkOwner(); return@operation }
        touched = true
        verify(requested, checkOwner)
        checkOwner()
        // Store before initialize; even a blocked or failed initializer keeps the shared lease.
        val held = acquire().also { pack = it }
        require(held.manifestSha256 == GenieXRuntimePack.MANIFEST_SHA)
        checkOwner()
        val description = bridge.initialize(held.directory)
        require(description.size == 4 && description[0] in setOf("0.8.0", "v0.8.0") &&
            description[1].length in 1..128 && description[2] == "HTP0" && description[3].length in 1..256)
        initialized = true
        checkOwner()
        val loaded = bridge.load(id, requested.model)
        require(loaded > 0)
        session = loaded; owner.session = loaded; model = requested
        checkOwner()
    }

    fun generate(id: Long, request: RustInferenceWorkerRequest, current: () -> Unit,
        delta: (ByteArray) -> Boolean): RustInferenceWorkerResult = operation(id, current) { _, checkOwner ->
        RustInferenceNpuPolicy.validate(request)
        check(initialized && session > 0 && model == RustInferenceWorkerModel.from(request))
        val seed = request.sampler.seed?.toInt() ?: randomSeed().also { require(it > 0) }
        checkOwner()
        val raw = bridge.generate(session, id, request, seed) { text ->
            checkOwner()
            emit(text, delta).also { if (!it) active.get()?.cancelled?.set(true) }
        }
        checkOwner()
        require(raw.size == 8)
        fun number(index: Int, maximum: Long): Long {
            require(raw[index].matches(Regex("0|[1-9][0-9]*")))
            return raw[index].toLong().also { require(it in 0..maximum) }
        }
        val prompt = number(1, RustInferenceNpuPolicy.CONTEXT.toLong()).toInt().also { require(it > 0) }
        val output = number(2, request.maxOutputTokens.toLong()).toInt()
        for (index in 3..6) number(index, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS * 1000)
        require(number(4, 0) == 0L && raw[7] in setOf("eos", "length", "user", "stop_sequence", "context_length"))
        val bytes = RustInferenceWorkerProtocol.utf8(raw[0])
        try { require(bytes.size <= RustInferenceWorkerProtocol.MAX_RESPONSE_BYTES) } finally { bytes.fill(0) }
        RustInferenceWorkerResult(raw[0], "", raw[7], prompt, output, false)
    }

    fun cancel(id: Long): Boolean {
        val owner = active.get()?.takeIf { it.id == id } ?: return false
        owner.cancelled.set(true)
        return if (initialized) bridge.cancel(owner.session, id) else true
    }

    private fun emit(text: String, delta: (ByteArray) -> Boolean): Boolean {
        val bytes = RustInferenceWorkerProtocol.utf8(text)
        try {
            var start = 0
            while (start < bytes.size) {
                var end = minOf(start + RustInferenceWorkerProtocol.MAX_PIECE_BYTES, bytes.size)
                while (end < bytes.size && (bytes[end].toInt() and 0xc0) == 0x80) end--
                val piece = bytes.copyOfRange(start, end)
                try { if (!delta(piece)) return false } finally { piece.fill(0) }
                start = end
            }
            return true
        } finally { bytes.fill(0) }
    }

    private object NativeBridge : RustInferenceNpuBridge {
        override fun initialize(directory: String) = GenieXNativeBridge.initialize(directory)
        override fun load(id: Long, model: String) = GenieXNativeBridge.load(id, model,
            RustInferenceNpuPolicy.CONTEXT, 4, 4, 128, 32)
        override fun generate(session: Long, id: Long, request: RustInferenceWorkerRequest, seed: Int,
            delta: (String) -> Boolean): Array<String> {
            val roles = ArrayList<String>(); val contents = ArrayList<String>()
            if (request.system.isNotEmpty()) { roles += "system"; contents += request.system }
            request.messages.forEach { roles += if (it.role == RustInferenceWorkerRole.USER) "user" else "assistant"; contents += it.text }
            val s = request.sampler
            return GenieXNativeBridge.generate(session, id, roles.toTypedArray(), contents.toTypedArray(), request.enableThinking,
                request.maxOutputTokens, s.temperature, s.topP, s.topK, RustInferenceNpuPolicy.MIN_P, s.repeatPenalty, seed,
                GenieXNativeBridge.TokenCallback(delta))
        }
        override fun cancel(session: Long, id: Long) = GenieXNativeBridge.cancel(session, id)
    }
}
