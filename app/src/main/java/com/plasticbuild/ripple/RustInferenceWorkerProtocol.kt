package com.plasticbuild.ripple

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Request-owned RGB. The client never modifies caller arrays; decoded worker copies are retired. */
internal data class RustInferenceWorkerImage(val width: Int, val height: Int, val rgb: ByteArray)
internal enum class RustInferenceWorkerRole { USER, ASSISTANT }
internal enum class RustInferenceWorkerProfile(val id: String) {
    FAST("balanced"), BALANCED("quality"), QUALITY("high_quality"),
    HIGH_QUALITY("max_quality"), MAX_QUALITY("ultra_quality"),
    QWEN35_TEXT("qwen35_text"), // Appended: existing wire ordinals stay unchanged.
    LLAMA32ONE("text_llama32_1b_q4"),
    TINYLLAMA("text_tinyllama_11b_q8"),
    DEEPSEEKQWEN("text_deepseek_qwen_15b_q5"),
    SMOLLM2("text_smollm2_17b_q6"),
    LLAMA32THREE("text_llama32_3b_q6"),
    PHI31("text_phi31_mini_q5"),
    PHI35("text_phi35_mini_q5"),
    GEMMA2("text_gemma2_2b_q5"),
    MOBILEVLM("text_mobilevlm2_17b_q4"),
    LLAMA2BASE("text_llama2_7b_q4"),
    LLAMA31("text_llama31_8b_q4"),
    ORCAMINI7("text_orcamini3_7b_q5"),
    ORCAMINI3("text_orcamini_3b_q4"),
    NEURALDAREDEVIL("text_neuraldaredevil_8b_q4"),
    MISTRAL03("text_mistral03_7b_q8"),
    OPENHERMES("text_openhermes25_7b_q3"),
    SILICONMAID("text_siliconmaid_7b_q4"),
    GEMMA4E2("text_gemma4_e2b_q4"),
    GEMMA4E4("text_gemma4_e4b_q5"),
    ROCKET("text_rocket_3b_q8"),
    MINICPM3("text_minicpm3_4b_q4"),
    // Appended: official LiteRT-LM NPU only. Its id never reaches the Rust loader or GGUF code.
    LITERT_GEMMA4_E2B_SM8750("gemma4_e2b_sm8750_litertlm"),
    // Appended Build 73: ids are matched by string on the native side.
    LFM3_VL_2B("lfm3_vl_2b_q4"),
    QWEN35_2B("qwen35_2b_q4"),
    BONSAI2_4B("bonsai2_4b_q2"),
    LFM3_TEXT("text_lfm3_17b_q4"),
    MINICPM5("text_minicpm5_2b_q4"),
    // Appended Build 75: quant-specific IDs; all preceding wire ordinals are frozen.
    ORCAMINI7Q4("text_orcamini3_7b_q4"),
    MISTRAL03Q4("text_mistral03_7b_q4"),
    ;
    val supportsImages: Boolean get() = this in setOf(FAST, BALANCED, QUALITY, HIGH_QUALITY, MAX_QUALITY,
        LFM3_VL_2B, QWEN35_2B, BONSAI2_4B)
    // Quant-specific support, not just architecture support. Bonsai's Q2_0 tensors cannot be
    // prepared by the Vulkan transformer. Ultra's IQ2/IQ3 tensors are not implemented by the
    // Rust GGUF loader; this pack is admitted only by the separate qualified Hexagon engine.
    val supportsRustCpu: Boolean get() = this != MAX_QUALITY
    val supportsVulkan: Boolean get() = (supportsImages && this !in setOf(MAX_QUALITY, BONSAI2_4B)) ||
        this in setOf(QWEN35_TEXT, LFM3_TEXT, MINICPM5)
    companion object {
        /** A catalog pack may share an existing wire profile when architecture, framing and metadata
         *  are identical and only the pinned weights differ (LFM3 VL 2B Q8 runs as LFM3_VL_2B). */
        fun forCatalogId(id: String): RustInferenceWorkerProfile = when (id) {
            "lfm3_vl_2b_q8" -> LFM3_VL_2B
            // Same architecture, framing and metadata; only the pinned Q3 weights differ.
            "text_mistral03_7b_q3kl" -> MISTRAL03Q4
            "text_orcamini3_7b_q3km" -> ORCAMINI7Q4
            else -> entries.single { it.id == id }
        }
    }
}
internal enum class RustInferenceWorkerBackend(val wireId: Int, val nativeId: String) {
    CPU(0, "cpu"), AUTOMATIC(1, "automatic"), VULKAN(2, "vulkan"), QUALCOMM_NPU(3, "qualcomm_npu"),
    LLAMA_CPP_HEXAGON(4, "llama_cpp_hexagon"), // Appended; a distinct JNI runtime, never a legacy NPU fallback.
}
internal enum class RustInferenceWorkerCache(val wireId: Int, val nativeId: String) {
    DENSE(0, "dense"),
}
internal data class RustInferenceWorkerMessage(
    val role: RustInferenceWorkerRole,
    val text: String,
    val images: List<RustInferenceWorkerImage> = emptyList(),
)
internal data class RustInferenceWorkerSampler(
    val temperature: Float = 0.55f,
    val topK: Int = 20,
    val topP: Float = 0.9f,
    val repeatPenalty: Float = 1.08f,
    val presencePenalty: Float = 0.25f,
    val seed: Long? = null,
)
internal enum class RustInferenceWorkerOutputMode { NONE, TASK_ROUTE }

internal data class RustInferenceWorkerRequest(
    val profile: RustInferenceWorkerProfile,
    val model: String,
    val projector: String,
    val originalAssets: String,
    val system: String,
    val messages: List<RustInferenceWorkerMessage>,
    val maxOutputTokens: Int = 256,
    val sampler: RustInferenceWorkerSampler = RustInferenceWorkerSampler(),
    val enableThinking: Boolean = false,
    val backend: RustInferenceWorkerBackend = RustInferenceWorkerBackend.CPU,
    val cache: RustInferenceWorkerCache = RustInferenceWorkerCache.DENSE,
    val outputMode: RustInferenceWorkerOutputMode = RustInferenceWorkerOutputMode.NONE,
)
/** Model identity only; PREPARE cannot carry a prompt, sampler or image. */
internal data class RustInferenceWorkerModel(
    val profile: RustInferenceWorkerProfile,
    val model: String,
    val projector: String,
    val originalAssets: String,
    val backend: RustInferenceWorkerBackend = RustInferenceWorkerBackend.CPU,
    val cache: RustInferenceWorkerCache = RustInferenceWorkerCache.DENSE,
) {
    companion object {
        fun from(request: RustInferenceWorkerRequest) = RustInferenceWorkerModel(request.profile,
            request.model, request.projector, request.originalAssets, request.backend, request.cache)
    }
}

internal data class RustInferenceWorkerResult(
    val text: String,
    val thinking: String,
    val finishReason: String,
    val promptTokens: Int,
    val outputTokens: Int,
    val needsReload: Boolean,
)

/** Closed, bounded binary transport. No Java serialization, file persistence, or Binder-sized image. */
internal object RustInferenceWorkerProtocol {
    const val VERSION = 2
    const val HELLO = 1
    const val READY = 2
    const val GENERATE = 3
    const val CANCEL = 4
    const val DELTA = 5
    const val TERMINAL = 6
    const val CLOSE = 7
    const val CLOSED = 8
    const val OBSERVATION = 9 // Optional metadata; request binary/JNI ABI remain version 2.
    const val PREPARE = 10 // Load only; existing generate binary and JNI ABI are unchanged.
    const val VULKAN_CAPABILITIES = 11 // No model, SharedMemory, prompt, image or inference.
    const val OK = 0
    const val CANCELLED = 1
    const val TIMEOUT = 2
    const val INVALID = 3
    const val NATIVE_FAILED = 4
    const val BUSY = 5
    const val CONNECTION_FAILED = 6
    const val MAX_MESSAGES = 48
    const val MAX_TEXT_BYTES = 64 * 1024
    const val MAX_IMAGES = 4
    const val MAX_EDGE = 768
    const val MAX_WIRE_BYTES = 8 * 1024 * 1024
    const val MAX_RESPONSE_BYTES = 1024 * 1024
    const val MAX_PIECE_BYTES = 8 * 1024
    const val MAX_TIMEOUT_MS = 600_000L
    const val CANCEL_GRACE_MS = 250L
    private const val TASK_ROUTE_MAGIC = 0x52575431 // RWT1 optional request trailer.
    private const val MAGIC = 0x52573537 // RW57
    private const val PREPARE_MAGIC = 0x52575031 // RWP1
    private const val MAX_PATH_BYTES = 4096

    fun utf8(text: String): ByteArray {
        val encoded = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(java.nio.CharBuffer.wrap(text))
        return ByteArray(encoded.remaining()).also(encoded::get)
    }

    fun text(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()

    fun validate(request: RustInferenceWorkerRequest) {
        validate(RustInferenceWorkerModel.from(request))
        if (!request.profile.supportsImages) require(request.messages.all { it.images.isEmpty() })
        require(request.messages.size in 1..MAX_MESSAGES)
        require(request.messages.last().role == RustInferenceWorkerRole.USER)
        require(request.messages.last().text.isNotBlank() || request.messages.last().images.isNotEmpty())
        require(request.maxOutputTokens in 1..1024)
        if (request.outputMode == RustInferenceWorkerOutputMode.TASK_ROUTE) {
            val profileAllowed = request.profile in setOf(RustInferenceWorkerProfile.BALANCED,
                RustInferenceWorkerProfile.MINICPM5, RustInferenceWorkerProfile.BONSAI2_4B)
            val backendAllowed = if (request.profile == RustInferenceWorkerProfile.BONSAI2_4B)
                request.backend in setOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
                else request.backend == RustInferenceWorkerBackend.CPU
            require(profileAllowed && backendAllowed && request.cache == RustInferenceWorkerCache.DENSE &&
                !request.enableThinking && request.maxOutputTokens == LocalTaskRouter.OUTPUT_TOKENS &&
                request.system == LocalTaskRouter.SYSTEM && request.messages.size == 1)
            val question = request.messages.single()
            require(question.role == RustInferenceWorkerRole.USER && question.images.isEmpty() && question.text.isNotBlank() &&
                utf8(question.text).size <= 4096)
        }
        val s = request.sampler
        require(s.temperature.isFinite() && s.temperature >= 0f)
        require(s.topK in 1..1_000_000 && s.topP.isFinite() && s.topP > 0f && s.topP <= 1f)
        require(s.repeatPenalty.isFinite() && s.repeatPenalty > 0f && s.presencePenalty.isFinite())
        require(s.seed == null || s.seed >= 0L)
        require(request.system.length <= MAX_TEXT_BYTES)
        var textBytes = utf8(request.system).size.toLong()
        var images = 0
        for (message in request.messages) {
            require(message.text.length <= MAX_TEXT_BYTES)
            textBytes += utf8(message.text).size
            require(textBytes <= MAX_TEXT_BYTES)
            require(message.role == RustInferenceWorkerRole.USER || message.images.isEmpty())
            images += message.images.size
            require(images <= MAX_IMAGES)
            for (image in message.images) {
                require(image.width in 1..MAX_EDGE && image.height in 1..MAX_EDGE)
                require(image.rgb.size.toLong() == image.width.toLong() * image.height * 3L)
            }
        }
        require(textBytes <= MAX_TEXT_BYTES)
        if (request.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) DirectHexagonPolicy.validate(request)
        else if (request.profile == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) LiteRtNpuPolicy.validate(request)
        else if (request.backend == RustInferenceWorkerBackend.QUALCOMM_NPU) RustInferenceNpuPolicy.validate(request)
    }

    fun validate(model: RustInferenceWorkerModel) {
        for (path in listOf(model.model, model.originalAssets) +
            (if (model.profile.supportsImages) listOf(model.projector) else emptyList())) {
            require(path.length in 1..MAX_PATH_BYTES && path.startsWith('/') && '\u0000' !in path && utf8(path).size <= MAX_PATH_BYTES)
        }
        if (model.backend == RustInferenceWorkerBackend.CPU)
            require(model.profile.supportsRustCpu) { "This model's quantization is not supported by the Rust CPU loader. Choose Automatic or a qualified Hexagon NPU." }
        if (model.backend == RustInferenceWorkerBackend.VULKAN)
            require(model.profile.supportsVulkan) { "This model's quantization has no supported Vulkan offload path. Choose Automatic or a supported backend." }
        if (!model.profile.supportsImages) {
            require(model.projector.isEmpty())
            require(model.backend == RustInferenceWorkerBackend.CPU || model.backend == RustInferenceWorkerBackend.QUALCOMM_NPU ||
                model.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON ||
                (model.backend == RustInferenceWorkerBackend.VULKAN && model.profile.supportsVulkan)) {
                "This text-only profile does not support the selected backend."
            }
        }
        // The LiteRT profile is paired with QUALCOMM_NPU both ways; GenieX keeps its unchanged policy.
        if (model.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) DirectHexagonPolicy.catalog(model)
        else if (model.profile == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) LiteRtNpuPolicy.validate(model)
        else if (model.backend == RustInferenceWorkerBackend.QUALCOMM_NPU) RustInferenceNpuPolicy.validate(model)
    }

    /** Exact request-sized transport; the plan never owns a serialized RGB/request copy. */
    internal class WirePlan private constructor(val size: Int, private val write: (DataOutputStream, (String) -> Unit) -> Unit) {
        fun writeTo(target: ByteBuffer) {
            require(!target.isReadOnly && target.remaining() == size)
            val start = target.position()
            val out = DataOutputStream(object : OutputStream() {
                override fun write(value: Int) { target.put(value.toByte()) }
                override fun write(bytes: ByteArray, offset: Int, length: Int) { target.put(bytes, offset, length) }
            })
            write(out) { value ->
                val bytes = utf8(value)
                try { out.writeInt(bytes.size); out.write(bytes) } finally { bytes.fill(0) }
            }
            out.flush()
            check(target.position() - start == size)
        }

        fun toByteArray(): ByteArray = ByteArray(size).also { bytes ->
            try { writeTo(ByteBuffer.wrap(bytes)) } catch (failure: Throwable) { bytes.fill(0); throw failure }
        }

        companion object {
            fun create(write: (DataOutputStream, (String) -> Unit) -> Unit): WirePlan {
                var size = 0
                fun add(length: Int) {
                    require(length >= 0 && length <= MAX_WIRE_BYTES - size)
                    size += length
                }
                val counter = DataOutputStream(object : OutputStream() {
                    override fun write(value: Int) { add(1) }
                    // Counting RGB needs only its length, never another pixel buffer.
                    override fun write(bytes: ByteArray, offset: Int, length: Int) { add(length) }
                })
                write(counter) { value ->
                    val length = utf8Size(value)
                    counter.writeInt(length); add(length)
                }
                counter.flush()
                require(size in 1..MAX_WIRE_BYTES)
                return WirePlan(size, write)
            }
        }
    }

    /** Same strict Unicode domain as utf8(), without an encoded array during size planning. */
    private fun utf8Size(value: String): Int {
        var size = 0
        var index = 0
        while (index < value.length) {
            val c = value[index++]
            size += when {
                c < '\u0080' -> 1
                c < '\u0800' -> 2
                c.isHighSurrogate() -> {
                    require(index < value.length && value[index++].isLowSurrogate())
                    4
                }
                else -> { require(!c.isLowSurrogate()); 3 }
            }
            require(size <= MAX_WIRE_BYTES)
        }
        return size
    }

    fun encodePrepare(model: RustInferenceWorkerModel): ByteArray = planPrepare(model).toByteArray()

    fun planPrepare(model: RustInferenceWorkerModel): WirePlan {
        validate(model)
        return WirePlan.create { out, string ->
            out.writeInt(PREPARE_MAGIC); out.writeInt(VERSION); out.writeInt(model.profile.ordinal)
            out.writeInt(model.backend.wireId); out.writeInt(model.cache.wireId)
            for (path in listOf(model.model, model.projector, model.originalAssets)) {
                string(path)
            }
        }
    }

    fun decodePrepare(bytes: ByteArray): RustInferenceWorkerModel {
        require(bytes.size in 1..MAX_WIRE_BYTES)
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readInt() == PREPARE_MAGIC && input.readInt() == VERSION)
        val profile = input.readInt().let { RustInferenceWorkerProfile.entries.getOrNull(it) ?: error("Unknown model profile") }
        val backend = input.readInt().let { id -> requireNotNull(RustInferenceWorkerBackend.entries.find { it.wireId == id }) }
        val cache = input.readInt().let { id -> requireNotNull(RustInferenceWorkerCache.entries.find { it.wireId == id }) }
        fun path(): String {
            val size = input.readInt(); require(size in 0..MAX_PATH_BYTES && size <= input.available())
            val value = ByteArray(size); input.readFully(value)
            return try { text(value) } finally { value.fill(0) }
        }
        val model = RustInferenceWorkerModel(profile, path(), path(), path(), backend, cache)
        require(input.available() == 0)
        return model.also(::validate)
    }

    fun validatePreparedTerminal(keys: Set<String>, prepared: Boolean) {
        require(prepared && keys == setOf("version", "epoch", "request", "code", "retired", "prepared"))
    }

    fun encode(request: RustInferenceWorkerRequest): ByteArray = plan(request).toByteArray()

    fun plan(input: RustInferenceWorkerRequest): WirePlan {
        // Bound snapshot allocations first; the captured request receives the one full validation.
        require(input.messages.size in 1..MAX_MESSAGES && input.messages.all { it.images.size <= MAX_IMAGES })
        // Snapshot only structure. Strings and caller-owned RGB remain shared, never copied or cleared.
        val request = input.copy(messages = input.messages.map { it.copy(images = it.images.toList()) })
        validate(request)
        return WirePlan.create { out, string ->
            out.writeInt(MAGIC); out.writeInt(VERSION); out.writeInt(request.profile.ordinal)
            out.writeInt(request.backend.wireId); out.writeInt(request.cache.wireId)
            string(request.model); string(request.projector); string(request.originalAssets); string(request.system)
            out.writeInt(request.maxOutputTokens); out.writeBoolean(request.enableThinking)
            val s = request.sampler
            out.writeFloat(s.temperature); out.writeInt(s.topK); out.writeFloat(s.topP)
            out.writeFloat(s.repeatPenalty); out.writeFloat(s.presencePenalty)
            out.writeBoolean(s.seed != null); s.seed?.let(out::writeLong)
            out.writeInt(request.messages.size)
            for (message in request.messages) {
                out.writeInt(message.role.ordinal); string(message.text); out.writeInt(message.images.size)
                for (image in message.images) {
                    out.writeInt(image.width); out.writeInt(image.height); out.writeInt(image.rgb.size); out.write(image.rgb)
                }
            }
            if (request.outputMode == RustInferenceWorkerOutputMode.TASK_ROUTE) out.writeInt(TASK_ROUTE_MAGIC)
        }
    }

    fun decode(bytes: ByteArray): RustInferenceWorkerRequest {
        require(bytes.size in 1..MAX_WIRE_BYTES)
        val ownedImages = ArrayList<RustInferenceWorkerImage>()
        try {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            fun integer(range: IntRange): Int = input.readInt().also { require(it in range) }
            fun string(limit: Int): String {
                val size = integer(0..limit); require(size <= input.available())
                val value = ByteArray(size); input.readFully(value)
                return try { text(value) } finally { value.fill(0) }
            }
            fun flag(): Boolean = input.readUnsignedByte().also { require(it <= 1) } == 1
            require(input.readInt() == MAGIC && input.readInt() == VERSION)
            val profile = RustInferenceWorkerProfile.entries[integer(0 until RustInferenceWorkerProfile.entries.size)]
            val backendId = input.readInt(); val cacheId = input.readInt()
            val backend = requireNotNull(RustInferenceWorkerBackend.entries.find { it.wireId == backendId })
            val cache = requireNotNull(RustInferenceWorkerCache.entries.find { it.wireId == cacheId })
            val model = string(MAX_PATH_BYTES); val projector = string(MAX_PATH_BYTES); val assets = string(MAX_PATH_BYTES)
            val system = string(MAX_TEXT_BYTES); val output = integer(1..1024); val thinking = flag()
            val temperature = input.readFloat(); val topK = input.readInt(); val topP = input.readFloat()
            val repeat = input.readFloat(); val presence = input.readFloat(); val seed = if (flag()) input.readLong() else null
            var textBytes = utf8(system).size.toLong()
            val messages = List(integer(1..MAX_MESSAGES)) {
                val role = RustInferenceWorkerRole.entries[integer(0 until RustInferenceWorkerRole.entries.size)]
                val message = string(MAX_TEXT_BYTES); textBytes += utf8(message).size
                require(textBytes <= MAX_TEXT_BYTES)
                val count = integer(0..MAX_IMAGES); require(ownedImages.size + count <= MAX_IMAGES)
                require(role == RustInferenceWorkerRole.USER || count == 0)
                val images = List(count) {
                    val width = integer(1..MAX_EDGE); val height = integer(1..MAX_EDGE)
                    val size = integer(1..MAX_EDGE * MAX_EDGE * 3)
                    require(size.toLong() == width.toLong() * height * 3L && size <= input.available())
                    RustInferenceWorkerImage(width, height, ByteArray(size).also(input::readFully)).also(ownedImages::add)
                }
                RustInferenceWorkerMessage(role, message, images)
            }
            val outputMode = if (input.available() == 0) RustInferenceWorkerOutputMode.NONE else {
                require(input.available() == 4 && input.readInt() == TASK_ROUTE_MAGIC)
                RustInferenceWorkerOutputMode.TASK_ROUTE
            }
            return RustInferenceWorkerRequest(profile, model, projector, assets, system, messages, output,
                RustInferenceWorkerSampler(temperature, topK, topP, repeat, presence, seed), thinking,
                backend, cache, outputMode).also(::validate)
        } catch (failure: Throwable) {
            ownedImages.forEach { it.rgb.fill(0) }
            throw failure
        }
    }

    fun retire(request: RustInferenceWorkerRequest) { request.messages.forEach { m -> m.images.forEach { it.rgb.fill(0) } } }
}
