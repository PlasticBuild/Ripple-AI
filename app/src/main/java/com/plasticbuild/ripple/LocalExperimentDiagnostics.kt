package com.plasticbuild.ripple

import android.os.SystemClock
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference

internal enum class LocalExperimentDebugPhase {
    RESERVED, TASKER_DISPATCH, TASKER_LOAD, TASKER_GENERATE, TASKER_COMPLETE, TASKER_DEAD,
    PREPARE_DISPATCH, PREPARED, ANSWER_DISPATCH, ANSWER_LOAD, ANSWER_GENERATE, ANSWER_FIRST_DELTA,
    ANSWER_COMPLETE, ANSWER_DEAD, RETIRED,
}
internal enum class LocalExperimentDebugFinish {
    STOP, EOS, OTHER;
    companion object { fun from(value: String) = when (value) { "stop" -> STOP; "eos" -> EOS; else -> OTHER } }
}
internal data class LocalExperimentDeathReceipt(val pid: Int, val binderDeath: Boolean, val processAbsent: Boolean)
internal data class LocalExperimentDebugEvent(val owner: Long, val phase: LocalExperimentDebugPhase, val atNanos: Long,
    val tier: AutomaticTaskTier? = null, val context: AutomaticAppContext? = null,
    val backend: RustInferenceWorkerBackend? = null, val loadedBackend: RustInferenceLoadedBackend? = null,
    val promptTokens: Int? = null, val outputTokens: Int? = null, val finish: LocalExperimentDebugFinish? = null,
    val death: LocalExperimentDeathReceipt? = null)

/** Optional DEBUG observer; no content, persistence, process authority or release-side subscriber. */
internal object LocalExperimentDiagnostics {
    private class Observer(val callback: (LocalExperimentDebugEvent) -> Unit)
    private val observer = AtomicReference<Observer?>()
    val attached: Boolean get() = BuildConfig.DEBUG && observer.get() != null
    fun attach(callback: (LocalExperimentDebugEvent) -> Unit): Closeable {
        check(BuildConfig.DEBUG)
        val owned = Observer(callback)
        check(observer.compareAndSet(null, owned)) { "An experimental diagnostic observer is already attached" }
        return Closeable { observer.compareAndSet(owned, null) }
    }
    fun emit(owner: Long, phase: LocalExperimentDebugPhase, tier: AutomaticTaskTier? = null,
        context: AutomaticAppContext? = null, backend: RustInferenceWorkerBackend? = null,
        loadedBackend: RustInferenceLoadedBackend? = null, promptTokens: Int? = null, outputTokens: Int? = null,
        finish: LocalExperimentDebugFinish? = null, death: LocalExperimentDeathReceipt? = null) {
        if (!BuildConfig.DEBUG) return
        val target = observer.get() ?: return
        try { target.callback(LocalExperimentDebugEvent(owner, phase, SystemClock.elapsedRealtimeNanos(), tier, context,
            backend, loadedBackend, promptTokens, outputTokens, finish, death)) } catch (_: Throwable) { }
    }
    fun observe(owner: Long, tasker: Boolean, observation: RustInferenceWorkerObservation) {
        val phase = when (observation.stage) {
            RustInferenceWorkerStage.LOAD_END -> if (tasker) LocalExperimentDebugPhase.TASKER_LOAD else LocalExperimentDebugPhase.ANSWER_LOAD
            RustInferenceWorkerStage.GENERATE_START -> if (tasker) LocalExperimentDebugPhase.TASKER_GENERATE else LocalExperimentDebugPhase.ANSWER_GENERATE
            else -> return
        }
        emit(owner, phase, backend = if (tasker) RustInferenceWorkerBackend.CPU else RustInferenceWorkerBackend.QUALCOMM_NPU,
            loadedBackend = observation.loadedBackend)
    }
}
