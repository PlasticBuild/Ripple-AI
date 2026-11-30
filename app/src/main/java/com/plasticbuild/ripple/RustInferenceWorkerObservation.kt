package com.plasticbuild.ripple

import android.os.Bundle
import org.json.JSONObject

/** Optional metadata, never prompt/token text or a change to inference authority. */
internal enum class RustInferenceWorkerStage(val wireId: Int) { LOAD_START(1), LOAD_END(2), GENERATE_START(3) }
internal enum class RustInferenceLoadedBackend(val wireId: Int) { UNKNOWN(0), CPU(1), VULKAN(2), QUALCOMM_NPU(3), LLAMA_CPP_HEXAGON(4) }
internal data class RustInferenceWorkerObservation(val stage: RustInferenceWorkerStage,
    val durationMs: Long? = null, val loadedBackend: RustInferenceLoadedBackend = RustInferenceLoadedBackend.UNKNOWN,
    val vulkanLayers: Int? = null, val cpuLayers: Int? = null, val pid: Int? = null) {
    init {
        require(if (stage == RustInferenceWorkerStage.LOAD_END) durationMs != null && durationMs in 0..RustInferenceWorkerProtocol.MAX_TIMEOUT_MS
            else durationMs == null && loadedBackend == RustInferenceLoadedBackend.UNKNOWN)
        require(cpuLayers == null || vulkanLayers != null)
        require(vulkanLayers == null || (stage == RustInferenceWorkerStage.LOAD_END &&
            loadedBackend in setOf(RustInferenceLoadedBackend.CPU, RustInferenceLoadedBackend.VULKAN) &&
            vulkanLayers in 0..MAX_LAYERS && (cpuLayers == null || cpuLayers in 0..MAX_LAYERS)))
        require(vulkanLayers == null || (loadedBackend == RustInferenceLoadedBackend.VULKAN) == (vulkanLayers > 0))
        require(pid == null || pid > 0)
    }
    fun bundle() = Bundle().apply {
        putInt("stage", stage.wireId); putLong("durationMs", durationMs ?: -1)
        putInt("loadedBackend", loadedBackend.wireId)
        vulkanLayers?.let { putInt("vulkanLayers", it) }; cpuLayers?.let { putInt("cpuLayers", it) }
        pid?.let { putInt("pid", it) }
    }
    companion object {
        const val MAX_LAYERS = 1_000_000
        private fun optionalCount(bundle: Bundle, key: String): Int? = if (bundle.containsKey(key)) {
            (bundle.get(key) as? Int)?.also { require(it in 0..MAX_LAYERS) }
                ?: throw IllegalArgumentException("Invalid layer count")
        } else null

        private fun optionalPid(bundle: Bundle): Int? {
            val value = bundle.get("pid") ?: return null
            require(value is Int && value > 0)
            return value
        }

        fun fromNativeLoad(durationMs: Long, json: JSONObject, requested: RustInferenceWorkerBackend): RustInferenceWorkerObservation {
            val backend = when (json.optString("backend")) {
                "rust_cpu" -> RustInferenceLoadedBackend.CPU
                "rust_vulkan" -> RustInferenceLoadedBackend.VULKAN
                else -> throw IllegalArgumentException("Unknown loaded backend")
            }
            fun count(key: String, nullable: Boolean): Int? {
                val value = json.get(key)
                if (nullable && value === JSONObject.NULL) return null
                require(value is Int || value is Long)
                val number = (value as Number).toLong(); require(number in 0..MAX_LAYERS.toLong())
                return number.toInt()
            }
            val gpu = requireNotNull(count("vulkanLayers", false)); val cpu = count("cpuLayers", true)
            require(requested != RustInferenceWorkerBackend.VULKAN || (backend == RustInferenceLoadedBackend.VULKAN && gpu > 0))
            return RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END, durationMs, backend, gpu, cpu)
        }

        fun decode(bundle: Bundle) = RustInferenceWorkerObservation(
            requireNotNull(RustInferenceWorkerStage.entries.find { it.wireId == bundle.getInt("stage", -1) }),
            bundle.getLong("durationMs", -2).let { if (it == -1L) null else it },
            requireNotNull(RustInferenceLoadedBackend.entries.find { it.wireId == bundle.getInt("loadedBackend", -1) }),
            optionalCount(bundle, "vulkanLayers"), optionalCount(bundle, "cpuLayers"), optionalPid(bundle))
    }
}
