package com.plasticbuild.ripple

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/** Bounded metadata/tensor validation before user-supplied files reach native code. */
internal data class GgufInspection(
    val metadata: Map<String, Any>, val valueHashes: Map<String, String>,
    val topologyHash: String, val tensorCount: Int, val bytes: Long,
)

internal object ImportedGguf {
    const val MAX_MODEL_BYTES = 2L * 1024 * 1024 * 1024
    const val MAX_PROJECTOR_BYTES = 512L * 1024 * 1024
    private const val MAX_HEADER_BYTES = 64L * 1024 * 1024
    private const val MAX_STRING_BYTES = 1024L * 1024
    private val tokenHashes = mapOf(
        "tokenizer.ggml.tokens" to "8602a5aeb57ffeab205af479d8d776f6d26a87ea71908599b5beef21a9e10001",
        "tokenizer.ggml.token_type" to "76adce07e4c8d6808a375cf050fc14ac9028c821be794047709bae160387353a",
        "tokenizer.ggml.merges" to "a284225c6b7eb3356459a6594322984eeb28a45ca0e5c7621459743f55fefa2b",
        // Hash includes the GGUF string length; exact known no-tools/non-thinking template.
        "tokenizer.chat_template" to "3a2763af839eb8cefb369cf7602edf4a48ca64d5e30c444804a9d8c597b5469d",
    )
    private const val MODEL_TOPOLOGY = "df297062d9fa1f81322672c2f7c434974a7818d7d4b5be7be484ae4131c99d58"
    private const val PROJECTOR_TOPOLOGY = "5e2cb7c25c6900c32cec42586ae4767489e5da224b253b42b958bed189085e74"
    // ggml block elements / encoded bytes. Other experimental quantizations fail closed.
    private val quant = mapOf(0 to (1 to 4), 1 to (1 to 2), 2 to (32 to 18), 3 to (32 to 20),
        6 to (32 to 22), 7 to (32 to 24), 8 to (32 to 34), 9 to (32 to 40),
        10 to (256 to 84), 11 to (256 to 110), 12 to (256 to 144), 13 to (256 to 176),
        14 to (256 to 210), 15 to (256 to 292), 30 to (1 to 2))

    fun inspect(file: File, maxBytes: Long, checkCancelled: () -> Unit = {}): GgufInspection {
        if (!file.isFile || file.length() !in 24..maxBytes) invalid("File size is outside the supported limit.")
        try {
            RandomAccessFile(file, "r").use { input ->
                val reader = Reader(input, checkCancelled)
                if (reader.u32() != 0x46554747L || reader.u32() != 3L) invalid("Choose a complete GGUF version 3 file.")
                val tensorCount = reader.length(1024).toInt()
                val pairs = reader.length(256).toInt()
                if (tensorCount == 0 || pairs == 0) invalid("The GGUF contains no model data.")
                val metadata = linkedMapOf<String, Any>()
                val hashes = linkedMapOf<String, String>()
                val keys = hashSetOf<String>()
                repeat(pairs) {
                    checkCancelled()
                    val key = reader.string(256)
                    if (key.isBlank() || '\u0000' in key || !keys.add(key)) invalid("Duplicate or invalid GGUF metadata key.")
                    val type = reader.u32().toInt()
                    val start = input.filePointer
                    reader.value(type)?.let { metadata[key] = it }
                    val end = input.filePointer
                    if (key in tokenHashes) hashes[key] = reader.hash(start, end)
                }
                val alignment = (metadata["general.alignment"] as? Number)?.toLong() ?: 32L
                if (alignment !in 16..4096 || alignment and (alignment - 1) != 0L) invalid("Unsupported GGUF alignment.")
                val names = hashSetOf<String>()
                val topology = ArrayList<String>(tensorCount)
                val extents = ArrayList<Pair<Long, Long>>(tensorCount)
                repeat(tensorCount) {
                    checkCancelled()
                    val name = reader.string(256)
                    if (name.isBlank() || '\u0000' in name || !names.add(name)) invalid("Duplicate or invalid tensor name.")
                    val count = reader.u32().toInt()
                    if (count !in 1..4) invalid("Invalid tensor dimensions.")
                    val dims = List(count) { reader.length(1L shl 30).also { if (it == 0L) invalid("Empty tensor dimension.") } }
                    val encoding = quant[reader.u32().toInt()] ?: invalid("This GGUF quantization is not supported yet.")
                    if (dims[0] % encoding.first != 0L) invalid("Invalid quantized tensor row.")
                    var elements = 1L
                    dims.forEach { dimension ->
                        if (elements > maxBytes / dimension) invalid("Tensor dimensions exceed the file limit.")
                        elements *= dimension
                    }
                    val blocks = elements / encoding.first
                    if (blocks > maxBytes / encoding.second) invalid("Tensor data exceeds the file limit.")
                    val bytes = blocks * encoding.second
                    val offset = reader.length(maxBytes)
                    if (offset % alignment != 0L || offset > maxBytes - bytes) invalid("Invalid tensor data offset.")
                    extents.add(offset to offset + bytes)
                    topology.add(name + ":" + dims.joinToString(",") + "\n")
                }
                val dataStart = ((input.filePointer + alignment - 1) / alignment) * alignment
                var previousEnd = 0L
                extents.sortedBy { it.first }.forEach { (start, end) ->
                    if (start < previousEnd || dataStart > file.length() - end) invalid("Tensor data is overlapping or truncated.")
                    previousEnd = end
                }
                return GgufInspection(metadata, hashes, digest(topology.sorted().joinToString("").toByteArray()), tensorCount, file.length())
            }
        } catch (failure: java.io.EOFException) {
            throw IOException("The GGUF file is incomplete.", failure)
        } catch (failure: ArithmeticException) {
            throw IOException("Invalid GGUF file dimensions.", failure)
        }
    }

    fun validatePair(model: GgufInspection, projector: GgufInspection) {
        fun exact(document: GgufInspection, key: String, expected: Any) {
            val actual = document.metadata[key]
            val matches = if (expected is Number && actual is Number) actual.toDouble() == expected.toDouble() else actual == expected
            if (!matches) invalid("This file is not a compatible Qwen3.5-0.8B pack ($key).")
        }
        exact(model, "general.architecture", "qwen35")
        exact(model, "general.type", "model")
        exact(model, "tokenizer.ggml.model", "gpt2")
        exact(model, "tokenizer.ggml.pre", "qwen35")
        exact(model, "tokenizer.ggml.eos_token_id", 248046)
        exact(model, "tokenizer.ggml.padding_token_id", 248055)
        val modelNumbers = mapOf("block_count" to 24, "embedding_length" to 1024, "feed_forward_length" to 3584,
            "attention.head_count" to 8, "attention.head_count_kv" to 2, "attention.key_length" to 256,
            "attention.value_length" to 256, "ssm.conv_kernel" to 4, "ssm.state_size" to 128,
            "ssm.group_count" to 16, "ssm.time_step_rank" to 16, "ssm.inner_size" to 2048,
            "full_attention_interval" to 4, "rope.dimension_count" to 64, "rope.freq_base" to 10000000)
        modelNumbers.forEach { (key, value) -> exact(model, "qwen35.$key", value) }
        exact(model, "qwen35.rope.dimension_sections", listOf(11L, 11L, 10L, 0L))
        exact(model, "qwen35.attention.layer_norm_rms_epsilon", 1e-6f.toDouble())
        if (((model.metadata["qwen35.context_length"] as? Number)?.toLong() ?: 0L) !in 4096L..262144L)
            invalid("The model context length is incompatible.")
        if (model.topologyHash != MODEL_TOPOLOGY || model.tensorCount != 320) invalid("The model tensor layout is not Qwen3.5-0.8B compatible.")
        tokenHashes.forEach { (key, hash) -> if (model.valueHashes[key] != hash) invalid("The model tokenizer or chat template is not supported ($key).") }

        exact(projector, "general.architecture", "clip")
        exact(projector, "general.type", "mmproj")
        exact(projector, "clip.has_vision_encoder", true)
        exact(projector, "clip.projector_type", "qwen3vl_merger")
        val visionNumbers = mapOf("projection_dim" to 1024, "image_size" to 768, "patch_size" to 16,
            "embedding_length" to 768, "feed_forward_length" to 3072, "block_count" to 12,
            "attention.head_count" to 12, "spatial_merge_size" to 2)
        visionNumbers.forEach { (key, value) -> exact(projector, "clip.vision.$key", value) }
        exact(projector, "clip.use_gelu", true)
        exact(projector, "clip.vision.attention.layer_norm_epsilon", 1e-6f.toDouble())
        exact(projector, "clip.vision.image_mean", listOf(0.5, 0.5, 0.5))
        exact(projector, "clip.vision.image_std", listOf(0.5, 0.5, 0.5))
        exact(projector, "clip.vision.is_deepstack_layers", List(12) { false })
        if (projector.topologyHash != PROJECTOR_TOPOLOGY || projector.tensorCount != 154)
            invalid("The vision projector does not match the supported model layout.")
    }

    private class Reader(val file: RandomAccessFile, val checkCancelled: () -> Unit) {
        private var reads = 0
        private fun bound(bytes: Long) {
            if (bytes < 0 || file.filePointer > minOf(file.length(), MAX_HEADER_BYTES) - bytes) invalid("GGUF metadata is truncated or too large.")
            if (++reads % 1024 == 0) checkCancelled()
        }
        fun u32(): Long { bound(4); return Integer.reverseBytes(file.readInt()).toLong() and 0xffffffffL }
        private fun i64(): Long { bound(8); return java.lang.Long.reverseBytes(file.readLong()) }
        fun length(limit: Long): Long = i64().also { if (it < 0 || it > limit) invalid("A GGUF count is outside the supported limits.") }
        fun string(limit: Long = MAX_STRING_BYTES): String {
            val size = length(limit).toInt(); bound(size.toLong())
            val data = ByteArray(size); file.readFully(data)
            return try { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString() }
                catch (failure: java.nio.charset.CharacterCodingException) { throw IOException("Invalid UTF-8 in GGUF metadata.", failure) }
        }
        fun value(type: Int): Any? = when (type) {
            0 -> { bound(1); file.readUnsignedByte().toLong() }
            1 -> { bound(1); file.readByte().toLong() }
            2 -> { bound(2); (java.lang.Short.reverseBytes(file.readShort()).toInt() and 65535).toLong() }
            3 -> { bound(2); java.lang.Short.reverseBytes(file.readShort()).toLong() }
            4 -> u32()
            5 -> u32().toInt().toLong()
            6 -> Float.fromBits(u32().toInt()).toDouble().also { if (!it.isFinite()) invalid("Non-finite GGUF metadata.") }
            7 -> { bound(1); val v = file.readUnsignedByte(); if (v !in 0..1) invalid("Invalid GGUF boolean."); v == 1 }
            8 -> string()
            9 -> {
                val element = u32().toInt(); val count = length(500_000).toInt()
                if (element == 9 || element !in 0..12) invalid("Unsupported GGUF metadata array.")
                if (count <= 64) List(count) { value(element)!! }
                else {
                    val fixed = mapOf(0 to 1, 1 to 1, 2 to 2, 3 to 2, 4 to 4, 5 to 4, 6 to 4, 7 to 1, 10 to 8, 11 to 8, 12 to 8)[element]
                    if (fixed != null) { val bytes = count.toLong() * fixed; bound(bytes); file.seek(file.filePointer + bytes) }
                    else repeat(count) { val bytes = length(MAX_STRING_BYTES); bound(bytes); file.seek(file.filePointer + bytes) }
                    null
                }
            }
            10 -> i64().also { if (it < 0) invalid("Unsupported unsigned GGUF metadata value.") }
            11 -> i64()
            12 -> Double.fromBits(i64()).also { if (!it.isFinite()) invalid("Non-finite GGUF metadata.") }
            else -> invalid("Unknown GGUF metadata type.")
        }
        fun hash(start: Long, end: Long): String {
            val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(32 * 1024)
            file.seek(start)
            while (file.filePointer < end) {
                checkCancelled()
                val read = minOf(buffer.size.toLong(), end - file.filePointer).toInt()
                file.readFully(buffer, 0, read); digest.update(buffer, 0, read)
            }
            return hex(digest.digest())
        }
    }

    internal fun digest(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun invalid(message: String): Nothing = throw IOException(message)
}
