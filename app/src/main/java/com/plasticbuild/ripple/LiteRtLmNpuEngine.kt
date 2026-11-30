package com.plasticbuild.ripple

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One process-wide NPU engine in the private worker. Any failure poisons it; the Service then requires process death. */
internal interface RustInferenceNpuWorkerEngine {
    val provider: LocalNpuProvider
    val touched: Boolean
    val poisoned: Boolean
    fun prepare(id: Long, requested: RustInferenceWorkerModel, current: () -> Unit)
    /** delta(channel, bytes): 0 = answer text, 1 = reasoning-channel text exactly as the engine reported it. */
    fun generate(id: Long, request: RustInferenceWorkerRequest, current: () -> Unit,
        delta: (Int, ByteArray) -> Boolean): RustInferenceWorkerResult
    fun cancel(id: Long): Boolean
}

/** The existing GenieX engine, unchanged; it streams the answer channel only. */
internal class GenieXNpuWorkerEngine(private val engine: RustInferenceWorkerNpuEngine) : RustInferenceNpuWorkerEngine {
    override val provider get() = LocalNpuProvider.GENIEX
    override val touched get() = engine.touched
    override val poisoned get() = engine.poisoned
    override fun prepare(id: Long, requested: RustInferenceWorkerModel, current: () -> Unit) { engine.prepare(id, requested, current) }
    override fun generate(id: Long, request: RustInferenceWorkerRequest, current: () -> Unit,
        delta: (Int, ByteArray) -> Boolean): RustInferenceWorkerResult = engine.generate(id, request, current) { delta(0, it) }
    override fun cancel(id: Long): Boolean = engine.cancel(id)
}

/** Minimal LiteRT-LM surface used by the worker. Production maps the official 0.18.0 classes; tests use a fake. */
internal interface LiteRtLmRuntime {
    /** Constructs and initializes one benchmark-enabled NPU Engine. */
    fun initialize(model: String, nativeLibraryDir: String, cacheDir: String): LiteRtLmEngineSession
}
internal interface LiteRtLmEngineSession {
    /** A fresh conversation: system instruction plus accepted prior turns only. */
    fun conversation(system: String, history: List<RustInferenceWorkerMessage>, maxOutputTokens: Int): LiteRtLmConversationSession
}
internal interface LiteRtLmConversationSession {
    /** The MessageCallback overload. A synchronous throw leaves acceptance uncertain. */
    fun send(user: String, events: LiteRtLmEvents)
    fun cancel()
    /** Benchmark prefill/decode counts for the last turn; throws when the SDK cannot report them. */
    fun counts(): LiteRtLmCounts
    fun close()
}
internal data class LiteRtLmCounts(val prefill: Int, val decode: Int)
internal class LiteRtLmChunk(val text: String, val channels: Map<String, String> = emptyMap(),
    val toolCalls: Int = 0, val nonText: Int = 0)
internal interface LiteRtLmEvents {
    fun chunk(chunk: LiteRtLmChunk)
    fun done()
    fun failed(cancelled: Boolean)
}

/** A typed worker-local failure. It crosses IPC as NATIVE_FAILED; nothing is invented to complete a reply. */
internal class LiteRtLmNpuFailure(val reason: Reason) : IllegalStateException("LiteRT-LM NPU request failed: ${reason.name}") {
    enum class Reason { TERMINAL_ERROR, TERMINAL_CANCELLED, TOOL_CALL, NON_TEXT, STREAM_REFUSED, RESPONSE_TOO_LONG, COUNTS_UNAVAILABLE, COUNTS_INVALID }
}

/**
 * Official LiteRT-LM NPU adapter. Prepare initializes one Engine per process. Each request uses one fresh
 * Conversation replaying accepted history, the callback overload, a terminal-once guard, mandatory benchmark
 * counts, and close only after a proven DONE terminal. Cancel, timeout, refusal or any uncertainty poisons
 * the engine without another native call; the Service's existing kill watchdog then ends the process.
 */
internal class LiteRtLmNpuEngine(
    private val verify: (RustInferenceWorkerModel, () -> Unit) -> Unit,
    private val runtime: () -> LiteRtLmRuntime,
    private val nativeLibraryDir: () -> String,
    private val cacheDir: () -> String,
    private val waitSliceMs: Long = 50L,
) : RustInferenceNpuWorkerEngine {
    override val provider get() = LocalNpuProvider.LITERT_LM
    @Volatile override var touched = false; private set
    @Volatile override var poisoned = false; private set
    private val active = AtomicReference<Request?>()
    private var engine: LiteRtLmEngineSession? = null
    private var model: RustInferenceWorkerModel? = null

    private enum class Terminal { DONE, CANCELLED, ERROR }

    /** One request's callback sink. Events after its terminal, before begin, or after retirement are counted and dropped. */
    private inner class Request(val id: Long) : LiteRtLmEvents {
        val cancelled = AtomicBoolean(false)
        val terminal = CountDownLatch(1)
        /** Serializes native-call admission and cancellation; callbacks never take it. */
        val nativeLock = Any()
        var conversation: LiteRtLmConversationSession? = null // Guarded by nativeLock.
        var started = false // Guarded by nativeLock; cancellation never enters an unsent conversation.
        var closed = false // Guarded by nativeLock.
        private val lock = Any()
        private var accepting = false
        private var sink: ((Int, ByteArray) -> Boolean)? = null
        private var kind: Terminal? = null
        private var refusal: LiteRtLmNpuFailure.Reason? = null
        private val answer = StringBuilder()
        private val thinking = StringBuilder()
        private var bytes = 0L
        var rejected = 0; private set

        fun begin(delta: (Int, ByteArray) -> Boolean) = synchronized(lock) { sink = delta; accepting = true }

        override fun chunk(chunk: LiteRtLmChunk) { synchronized(lock) { accept(chunk) } }

        private fun accept(chunk: LiteRtLmChunk) {
            if (!accepting || kind != null || active.get() !== this) { rejected++; return }
            if (refusal != null) return
            try {
                if (chunk.toolCalls != 0) refusal = LiteRtLmNpuFailure.Reason.TOOL_CALL
                else if (chunk.nonText != 0) refusal = LiteRtLmNpuFailure.Reason.NON_TEXT
                else if (deliver(0, chunk.text, answer)) {
                    for (value in chunk.channels.values) if (!deliver(1, value, thinking)) break
                }
            } catch (_: Throwable) {
                // Never throw into the SDK callback thread; malformed text is a refused stream.
                if (refusal == null) refusal = LiteRtLmNpuFailure.Reason.STREAM_REFUSED
            }
        }

        private fun deliver(channel: Int, text: String, target: StringBuilder): Boolean {
            if (text.isEmpty()) return true
            val encoded = RustInferenceWorkerProtocol.utf8(text)
            try {
                if (bytes + encoded.size > RustInferenceWorkerProtocol.MAX_RESPONSE_BYTES) {
                    refusal = LiteRtLmNpuFailure.Reason.RESPONSE_TOO_LONG; return false
                }
                if (!emit(channel, encoded, requireNotNull(sink))) { refusal = LiteRtLmNpuFailure.Reason.STREAM_REFUSED; return false }
                bytes += encoded.size
                target.append(text)
                return true
            } finally { encoded.fill(0) }
        }

        override fun done() = finish(Terminal.DONE)
        override fun failed(cancelled: Boolean) = finish(if (cancelled) Terminal.CANCELLED else Terminal.ERROR)
        private fun finish(value: Terminal) {
            synchronized(lock) {
                if (!accepting || kind != null) { rejected++; return }
                kind = value
            }
            terminal.countDown()
        }

        /** After the terminal: stop accepting, then return exactly the streamed text or a typed refusal. */
        fun result(): Pair<String, String> = synchronized(lock) {
            accepting = false
            when (kind) {
                Terminal.DONE -> Unit
                Terminal.CANCELLED -> throw LiteRtLmNpuFailure(LiteRtLmNpuFailure.Reason.TERMINAL_CANCELLED)
                else -> throw LiteRtLmNpuFailure(LiteRtLmNpuFailure.Reason.TERMINAL_ERROR)
            }
            refusal?.let { throw LiteRtLmNpuFailure(it) }
            answer.toString() to thinking.toString()
        }

        /** No delta can reach the Service after the owning operation returns or throws. */
        fun retire() = synchronized(lock) {
            accepting = false; sink = null
            answer.setLength(0); thinking.setLength(0)
        }
    }

    private fun <T> operation(id: Long, current: () -> Unit, block: (Request, () -> Unit) -> T): T {
        require(id > 0); check(!poisoned)
        val owner = Request(id)
        check(active.compareAndSet(null, owner))
        fun checkOwner() { check(active.get() === owner && !owner.cancelled.get()); current() }
        try { checkOwner(); return block(owner, ::checkOwner) }
        catch (failure: Throwable) { poisoned = true; throw failure }
        finally { owner.retire(); active.compareAndSet(owner, null) }
    }

    override fun prepare(id: Long, requested: RustInferenceWorkerModel, current: () -> Unit) = operation(id, current) { _, checkOwner ->
        LiteRtNpuPolicy.validate(requested)
        if (engine != null) { check(model == requested); checkOwner(); return@operation }
        // Death is required from here on, including a blocked or failed initializer.
        touched = true
        verify(requested, checkOwner)
        checkOwner()
        val created = runtime().initialize(requested.model, nativeLibraryDir(), cacheDir())
        engine = created; model = requested
        checkOwner()
    }

    override fun generate(id: Long, request: RustInferenceWorkerRequest, current: () -> Unit,
        delta: (Int, ByteArray) -> Boolean): RustInferenceWorkerResult = operation(id, current) { owner, checkOwner ->
        LiteRtNpuPolicy.validate(request)
        val loaded = engine
        check(loaded != null && model == RustInferenceWorkerModel.from(request))
        val newest = request.messages.last()
        require(newest.role == RustInferenceWorkerRole.USER)
        owner.begin(delta)
        checkOwner()
        // A cancelled or failed conversation is never reused: every request replays accepted history only.
        val conversation = synchronized(owner.nativeLock) {
            checkOwner()
            loaded.conversation(request.system, request.messages.dropLast(1), request.maxOutputTokens)
                .also { owner.conversation = it }
        }
        checkOwner()
        synchronized(owner.nativeLock) {
            checkOwner()
            owner.started = true
            conversation.send(newest.text, owner)
        }
        // Cancellation, the Service deadline or a revoked owner throws here; the terminal stays unproven.
        while (!owner.terminal.await(waitSliceMs, TimeUnit.MILLISECONDS)) checkOwner()
        checkOwner()
        val (text, thinking) = owner.result()
        val counts = synchronized(owner.nativeLock) {
            checkOwner()
            try { conversation.counts() }
            catch (failure: Exception) { throw LiteRtLmNpuFailure(LiteRtLmNpuFailure.Reason.COUNTS_UNAVAILABLE).apply { initCause(failure) } }
        }
        if (counts.prefill !in 1..LiteRtNpuPolicy.MAX_PROMPT_TOKENS || counts.decode !in 0..request.maxOutputTokens ||
            (counts.decode == 0 && (text.isNotEmpty() || thinking.isNotEmpty())))
            throw LiteRtLmNpuFailure(LiteRtLmNpuFailure.Reason.COUNTS_INVALID)
        checkOwner()
        synchronized(owner.nativeLock) {
            checkOwner()
            owner.closed = true
            conversation.close()
        }
        RustInferenceWorkerResult(text, thinking, LiteRtNpuPolicy.FINISH_REASON, counts.prefill, counts.decode, false)
    }

    /** Called on the Service cancellation lane. It requests the SDK terminal; it never proves retirement. */
    override fun cancel(id: Long): Boolean {
        val owner = active.get()?.takeIf { it.id == id } ?: return false
        synchronized(owner.nativeLock) {
            if (active.get() !== owner) return false
            owner.cancelled.set(true)
            if (owner.started && !owner.closed) owner.conversation?.let { conversation -> try { conversation.cancel() } catch (_: Exception) { } }
        }
        return true
    }

    private fun emit(channel: Int, bytes: ByteArray, delta: (Int, ByteArray) -> Boolean): Boolean {
        var start = 0
        while (start < bytes.size) {
            var end = minOf(start + RustInferenceWorkerProtocol.MAX_PIECE_BYTES, bytes.size)
            while (end < bytes.size && (bytes[end].toInt() and 0xc0) == 0x80) end--
            val piece = bytes.copyOfRange(start, end)
            try { if (!delta(channel, piece)) return false } finally { piece.fill(0) }
            start = end
        }
        return true
    }
}

/** Official 0.18.0 SDK mapping. Only the private worker reaches it, after `touched` is set. */
internal object LiteRtLmSdkRuntime : LiteRtLmRuntime {
    @OptIn(ExperimentalApi::class)
    override fun initialize(model: String, nativeLibraryDir: String, cacheDir: String): LiteRtLmEngineSession {
        // Process-global and read at Engine construction; this private process dies after NPU use.
        ExperimentalFlags.enableBenchmark = true
        val engine = Engine(EngineConfig(modelPath = model, backend = Backend.NPU(nativeLibraryDir = nativeLibraryDir),
            maxNumTokens = null, cacheDir = cacheDir))
        engine.initialize()
        check(engine.isInitialized())
        return SdkEngine(engine)
    }

    private class SdkEngine(private val engine: Engine) : LiteRtLmEngineSession {
        override fun conversation(system: String, history: List<RustInferenceWorkerMessage>, maxOutputTokens: Int): LiteRtLmConversationSession {
            val initial = history.map { if (it.role == RustInferenceWorkerRole.USER) Message.user(it.text) else Message.model(it.text) }
            // Model-packaged sampler (proven configuration); no tools and no automatic tool calling.
            return SdkConversation(engine.createConversation(ConversationConfig(
                systemInstruction = if (system.isEmpty()) null else Contents.of(system),
                initialMessages = initial, automaticToolCalling = false, maxOutputToken = maxOutputTokens)))
        }
    }

    private class SdkConversation(private val conversation: Conversation) : LiteRtLmConversationSession {
        override fun send(user: String, events: LiteRtLmEvents) {
            conversation.sendMessageAsync(Message.user(user), object : MessageCallback {
                override fun onMessage(message: Message) {
                    val pieces = message.contents.contents
                    events.chunk(LiteRtLmChunk(pieces.filterIsInstance<Content.Text>().joinToString("") { it.text },
                        message.channels, message.toolCalls.size, pieces.count { it !is Content.Text }))
                }
                override fun onDone() { events.done() }
                override fun onError(throwable: Throwable) { events.failed(throwable is java.util.concurrent.CancellationException) }
            })
        }
        override fun cancel() { conversation.cancelProcess() }
        @OptIn(ExperimentalApi::class)
        override fun counts(): LiteRtLmCounts = conversation.getBenchmarkInfo().let {
            LiteRtLmCounts(it.lastPrefillTokenCount, it.lastDecodeTokenCount)
        }
        override fun close() { conversation.close() }
    }
}
