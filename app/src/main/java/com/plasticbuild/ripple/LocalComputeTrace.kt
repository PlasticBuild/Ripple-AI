package com.plasticbuild.ripple

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Per-turn, RAM-only observations. No prompts, paths or token text are recorded. */
internal data class LocalComputeSample(
    val request: Long, val profile: String, val requested: RustInferenceWorkerBackend,
    val loaded: RustInferenceLoadedBackend = RustInferenceLoadedBackend.UNKNOWN,
    val gpuLayers: Int? = null, val cpuLayers: Int? = null,
    val loadMs: Long? = null, val firstTextMs: Long? = null, val elapsedMs: Long? = null,
    val outputTokens: Int? = null, val finished: Boolean = false, val failed: Boolean = false,
    val warm: Boolean? = null, val routeReason: String = "",
    val workerPid: Int? = null,
) {
    fun backendLabel(): String = when (loaded) {
        RustInferenceLoadedBackend.UNKNOWN -> "Waiting for runtime confirmation"
        RustInferenceLoadedBackend.CPU -> "Rust CPU"
        RustInferenceLoadedBackend.VULKAN -> if ((cpuLayers ?: 0) > 0) "Vulkan + CPU" else "Vulkan"
        RustInferenceLoadedBackend.QUALCOMM_NPU -> "Qualcomm NPU runtime"
        RustInferenceLoadedBackend.LLAMA_CPP_HEXAGON -> "Hexagon NPU + CPU runtime"
    }
}

internal class LocalComputeTraceScope(private val sink: (LocalComputeSample) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LocalComputeTraceScope>
    fun begin(request: Long, profile: String, requested: RustInferenceWorkerBackend,
        routeReason: String = "", clock: () -> Long = android.os.SystemClock::elapsedRealtime): Request = Request(
        LocalComputeSample(request, profile.take(100), requested, routeReason = routeReason.take(180)), clock, sink)

    internal class Request(initial: LocalComputeSample, private val clock: () -> Long, private val sink: (LocalComputeSample) -> Unit) {
        private var value = initial
        private val began = clock()
        init { sink(initial) }
        @Synchronized fun admitted(warm: Boolean) {
            if (value.finished) return
            value = value.copy(warm = warm); sink(value)
        }
        @Synchronized fun observe(observation: RustInferenceWorkerObservation) {
            if (value.finished) return
            if (observation.pid != null && value.workerPid != observation.pid) {
                value = value.copy(workerPid = observation.pid)
                sink(value)
            }
            if (observation.stage != RustInferenceWorkerStage.LOAD_END) return
            value = value.copy(loaded = observation.loadedBackend, gpuLayers = observation.vulkanLayers,
                cpuLayers = observation.cpuLayers, loadMs = observation.durationMs)
            sink(value)
        }
        @Synchronized fun firstText() {
            if (value.finished || value.firstTextMs != null) return
            value = value.copy(firstTextMs = (clock() - began).coerceAtLeast(0)); sink(value)
        }
        @Synchronized fun finish(tokens: Int? = null, failed: Boolean = false) {
            if (value.finished) return
            value = value.copy(elapsedMs = (clock() - began).coerceAtLeast(0), outputTokens = tokens?.takeIf { it >= 0 }, finished = true, failed = failed)
            sink(value)
        }
    }
}
