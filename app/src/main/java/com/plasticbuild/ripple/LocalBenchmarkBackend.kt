package com.plasticbuild.ripple

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Developer benchmark scope only: pins one concrete backend for exactly the requests made
 *  inside this coroutine context. It never writes a preference, never outlives the call,
 *  and never grants admission, NPU or Fusion authority; every ordinary policy check still runs. */
internal class LocalBenchmarkBackend(val backend: RustInferenceWorkerBackend) : AbstractCoroutineContextElement(Key) {
    init {
        require(backend in setOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.VULKAN,
            RustInferenceWorkerBackend.QUALCOMM_NPU, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
    }
    companion object Key : CoroutineContext.Key<LocalBenchmarkBackend>
}
