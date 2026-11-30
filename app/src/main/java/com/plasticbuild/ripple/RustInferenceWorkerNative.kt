package com.plasticbuild.ripple

import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject

/** Loaded only after the service verifies it is in the private :inference process. */
@Keep
internal object RustInferenceNative {
    init {
        System.loadLibrary("ripple_inference")
        check(abiVersion() == 2) { "incompatible Rust inference ABI" }
    }
    external fun abiVersion(): Int
    external fun probeVulkan(request: Long, timeoutMs: Long): ByteArray
    external fun load(request: Long, loadJson: ByteArray, timeoutMs: Long): ByteArray
    external fun generate(request: Long, requestJson: ByteArray, rgb: Array<ByteArray>, timeoutMs: Long,
                          callback: RustInferenceTokenSink): ByteArray
    external fun cancel(request: Long)
    external fun release(request: Long, timeoutMs: Long): ByteArray
}

/** JNI sends complete UTF-8 pieces. False revokes the native request's stream permission. */
@Keep
internal class RustInferenceTokenSink(private val expectedRequest: Long, private val rejected: () -> Unit,
    private val receive: (Long, Int, ByteArray) -> Boolean) {
    init { require(expectedRequest > 0) }
    @Keep fun onToken(request: Long, channel: Int, piece: ByteArray): Boolean {
        if (request == expectedRequest && channel in 0..1 && piece.size in 1..RustInferenceWorkerProtocol.MAX_PIECE_BYTES)
            return receive(request, channel, piece)
        rejected()
        return false
    }
}

internal object RustInferenceWorkerNativeJson {
    private val cleanFailures = setOf("request_invalid", "inference_failed", "request_cancelled", "request_deadline", "stream_closed")

    /** A failure is reusable only when the native worker explicitly joined without unloading. */
    fun retainedFailure(json: JSONObject): Boolean {
        if (!json.has("failure")) return false
        require(json.length() == 3 && json.get("failure") is String && json.getString("failure") in cleanFailures &&
            json.get("runtimeRetired") == true && json.get("needsReload") == false)
        return true
    }
    fun load(request: RustInferenceWorkerRequest): ByteArray = load(RustInferenceWorkerModel.from(request))

    fun load(request: RustInferenceWorkerModel): ByteArray {
        require(!DirectHexagonPolicy.usesEngine(request.backend)) { "Qualcomm NPU uses its separate worker engine." }
        require(request.profile != RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) { "LiteRT-LM models never reach the Rust loader." }
        return encoded(JSONObject()
        .put("profile", request.profile.id).put("model", request.model)
        .put("projector", request.projector).put("originalAssets", request.originalAssets)
        .put("backend", request.backend.nativeId).put("cache", request.cache.nativeId), 32 * 1024)
    }

    fun generate(request: RustInferenceWorkerRequest): ByteArray {
        require(!DirectHexagonPolicy.usesEngine(request.backend)) { "Qualcomm NPU uses its separate worker engine." }
        require(request.profile != RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) { "LiteRT-LM models never reach the Rust loader." }
        RustInferenceWorkerProtocol.validate(request)
        val images = JSONArray()
        val messages = JSONArray()
        for (message in request.messages) {
            val indices = JSONArray()
            for (image in message.images) {
                indices.put(images.length())
                images.put(JSONObject().put("width", image.width).put("height", image.height))
            }
            messages.put(JSONObject().put("role", if (message.role == RustInferenceWorkerRole.USER) "user" else "assistant")
                .put("text", message.text).put("imageIndices", indices))
        }
        val s = request.sampler
        val sampler = JSONObject().put("temperature", s.temperature.toDouble()).put("topK", s.topK)
            .put("topP", s.topP.toDouble()).put("repeatPenalty", s.repeatPenalty.toDouble())
            .put("presencePenalty", s.presencePenalty.toDouble())
        s.seed?.let { sampler.put("seed", it) }
        return encoded(JSONObject().put("system", request.system).put("messages", messages).put("images", images)
            .put("maxOutputTokens", request.maxOutputTokens).put("sampler", sampler)
            .put("enableThinking", request.enableThinking).also {
                if (request.outputMode == RustInferenceWorkerOutputMode.TASK_ROUTE) it.put("outputMode", "task_route")
            }, 512 * 1024)
    }

    fun parse(bytes: ByteArray, maximum: Int = 8 * 1024 * 1024): JSONObject {
        require(bytes.size in 2..maximum)
        return JSONObject(RustInferenceWorkerProtocol.text(bytes))
    }

    private fun encoded(json: JSONObject, maximum: Int): ByteArray =
        RustInferenceWorkerProtocol.utf8(json.toString()).also { require(it.size <= maximum) }
}
