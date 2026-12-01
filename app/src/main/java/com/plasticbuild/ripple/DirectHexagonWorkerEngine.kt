package com.plasticbuild.ripple

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/** Injectable JNI boundary. A return means the native execution lane has synchronized its work. */
internal interface DirectHexagonApi {
    fun open(id: Long, config: ByteArray): Long
    fun generate(handle: Long, id: Long, request: ByteArray, images: Array<ByteArray>, sink: DirectHexagonTokenSink): ByteArray
    fun cancel(id: Long): Boolean
    fun close(handle: Long): Boolean
}
internal object DirectHexagonJniApi : DirectHexagonApi {
    override fun open(id: Long, config: ByteArray) = DirectHexagonNative.open(id, config)
    override fun generate(handle: Long, id: Long, request: ByteArray, images: Array<ByteArray>, sink: DirectHexagonTokenSink) =
        DirectHexagonNative.generate(handle, id, request, images, sink)
    override fun cancel(id: Long) = DirectHexagonNative.cancel(id)
    override fun close(handle: Long) = DirectHexagonNative.close(handle)
}

/** One exact request owner. Uncertainty poisons the private worker; Service watchdog proves death. */
internal class DirectHexagonWorkerEngine(
    private val verify: (RustInferenceWorkerModel, () -> Unit) -> Unit,
    private val api: DirectHexagonApi,
    private val resolveLoad: (RustInferenceWorkerModel, () -> Unit) -> DirectHexagonNativeLoad = { model, current ->
        current(); DirectHexagonNativeLoad.original(model)
    },
    private val retainedRoot: String? = null,
) : RustInferenceNpuWorkerEngine {
    override val provider get() = LocalNpuProvider.DIRECT_HEXAGON
    @Volatile override var touched = false; private set
    @Volatile override var poisoned = false; private set
    private class Owner(val id: Long) { val cancelled = AtomicBoolean(false) }
    private val active = AtomicReference<Owner?>()
    private var handle = 0L
    private var model: RustInferenceWorkerModel? = null
    private var loaded: DirectHexagonNativeLoad? = null
    /** Service calls only after the actual request join, before its next dispatch. */
    internal fun retainedIdentity(): DirectHexagonRetainedIdentity? {
        if (!touched || poisoned || handle <= 0 || active.get() != null) return null
        val root = retainedRoot ?: return null
        val requested = model ?: return null
        val actual = loaded ?: return null
        val currentHandle = handle
        val expected = DirectHexagonRetainedIdentity.expected(requested, root)
        return expected.takeIf { it.matchesLoaded(actual) && !poisoned && active.get() == null &&
            handle == currentHandle && model == requested && loaded == actual }
    }
    private fun <T> owned(id: Long, current: () -> Unit, block: (() -> Unit) -> T): T {
        require(id > 0); check(!poisoned)
        val owner = Owner(id); check(active.compareAndSet(null, owner))
        fun checkOwner() { check(active.get() === owner && !owner.cancelled.get()); current() }
        try { checkOwner(); return block(::checkOwner).also { checkOwner() } }
        catch (failure: Throwable) {
            if (touched) poisoned = true
            if (BuildConfig.DEBUG) runCatching { android.util.Log.e("DirectHexagonQA", "direct phase failed", failure) }
            throw failure
        }
        finally { active.compareAndSet(owner, null) }
    }
    override fun prepare(id: Long, requested: RustInferenceWorkerModel, current: () -> Unit) = owned(id, current) { checkOwner ->
        DirectHexagonPolicy.catalog(requested)
        verify(requested, checkOwner); checkOwner()
        val nativeLoad = resolveLoad(requested, checkOwner); checkOwner()
        require(nativeLoad.original == requested)
        if (model == requested && loaded == nativeLoad && handle > 0) return@owned
        if (handle > 0) { check(api.close(handle)) { "Direct Hexagon context did not retire." }; handle = 0; model = null; loaded = null }
        val config = JSONObject().put("model", nativeLoad.modelPath).put("backend", "HTP0")
            .put("context", DirectHexagonPolicy.context(requested.profile))
            .put("threads", if (requested.profile == RustInferenceWorkerProfile.MAX_QUALITY) 4 else 2).put("timeoutMs", 120000)
        if (requested.projector.isNotEmpty()) config.put("projector", requested.projector)
            .put("visionBackend", DirectHexagonPolicy.visionBackend(requested.profile, true))
        DirectHexagonPolicy.fallbackTemplate(requested.profile)?.let { config.put("fallbackTemplate", it) }
        val bytes = RustInferenceWorkerProtocol.utf8(config.toString())
        try { checkOwner(); touched = true; handle = api.open(id, bytes); check(handle > 0); checkOwner(); model = requested; loaded = nativeLoad }
        finally { bytes.fill(0) }
    }
    override fun generate(id: Long, request: RustInferenceWorkerRequest, current: () -> Unit,
        delta: (Int, ByteArray) -> Boolean): RustInferenceWorkerResult = owned(id, current) { checkOwner ->
        DirectHexagonPolicy.validate(request)
        check(handle > 0 && model == RustInferenceWorkerModel.from(request))
        val json = requestJson(request)
        val answer = StringBuilder(); val thinking = StringBuilder()
        var total = 0; var pieces = 0; var accepting = true; var refused = false
        val lock = Any()
        val sink = DirectHexagonTokenSink { callbackId, channel, piece -> synchronized(lock) {
            try {
                checkOwner()
                require(accepting && !refused && callbackId == id && channel in 0..1 &&
                    piece.size in 1..RustInferenceWorkerProtocol.MAX_PIECE_BYTES && ++pieces <= 8192 &&
                    total.toLong() + piece.size <= RustInferenceWorkerProtocol.MAX_RESPONSE_BYTES)
                val text = RustInferenceWorkerProtocol.text(piece)
                if (!delta(channel, piece)) { refused = true; false }
                else { total += piece.size; (if (channel == 0) answer else thinking).append(text); true }
            } catch (_: Throwable) { refused = true; false }
        } }
        try {
            checkOwner()
            val raw = api.generate(handle, id, json, request.messages.flatMap { it.images }.map { it.rgb }.toTypedArray(), sink)
            synchronized(lock) { accepting = false }
            checkOwner(); check(!refused)
            val result = try { RustInferenceWorkerNativeJson.parse(raw, 2 * RustInferenceWorkerProtocol.MAX_RESPONSE_BYTES) } finally { raw.fill(0) }
            DirectHexagonPolicy.verifyResult(result, request); checkOwner()
            require(result.getString("text") == answer.toString() && result.getString("thinking") == thinking.toString())
            require(result.getString("finish") in setOf("eos", "length", "stop_sequence"))
            val prompt = DirectHexagonPolicy.integer(result, "promptTokens", 1..DirectHexagonPolicy.context(request.profile))
            val output = DirectHexagonPolicy.integer(result, "outputTokens", 1..request.maxOutputTokens)
            RustInferenceWorkerResult(answer.toString(), thinking.toString(),
                if (result.getString("finish") == "length") "length" else "stop", prompt, output, false)
        } finally { synchronized(lock) { accepting = false; answer.setLength(0); thinking.setLength(0) }; json.fill(0) }
    }
    override fun cancel(id: Long): Boolean {
        val owner = active.get()?.takeIf { it.id == id } ?: return false
        owner.cancelled.set(true); poisoned = touched
        return if (touched) api.cancel(id) else true // Persistent Java latch also closes the pre-native admission gap.
    }
    internal fun requestJson(request: RustInferenceWorkerRequest): ByteArray {
        val images = JSONArray(); val messages = JSONArray()
        request.messages.forEach { message ->
            val indices = JSONArray()
            message.images.forEach { image -> indices.put(images.length()); images.put(JSONObject().put("width", image.width).put("height", image.height)) }
            messages.put(JSONObject().put("role", if (message.role == RustInferenceWorkerRole.USER) "user" else "assistant")
                .put("text", message.text).put("imageIndices", indices))
        }
        val sampler = request.sampler
        return RustInferenceWorkerProtocol.utf8(JSONObject().put("system", request.system).put("messages", messages).put("images", images)
            // Long prefills need the existing bounded native window; cancellation and resource guards are unchanged.
            .put("maxOutputTokens", request.maxOutputTokens).put("enableThinking", request.enableThinking).put("timeoutMs", 600000)
            .put("sampler", JSONObject().put("temperature", sampler.temperature.toDouble()).put("topK", sampler.topK)
                .put("topP", sampler.topP.toDouble()).put("repeatPenalty", sampler.repeatPenalty.toDouble())
                .put("presencePenalty", sampler.presencePenalty.toDouble()).also { row -> sampler.seed?.let { row.put("seed", it) } }).toString())
            .also { require(it.size <= 512 * 1024) }
    }
}
