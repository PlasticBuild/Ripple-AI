package com.plasticbuild.ripple

import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** User-owned learning scope. Hidden/helper exclusion survives nested explicit-user wrappers. */
internal class LocalComputeTimingScope private constructor(val eligible: Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LocalComputeTimingScope> {
        fun explicitUser(inherited: LocalComputeTimingScope?) = LocalComputeTimingScope(inherited?.eligible != false)
        fun excluded() = LocalComputeTimingScope(false)
        /** Preserve an existing user scope only for the same local primary's visible answer.
         * This grants neither a scope nor a request ticket; hidden exclusions remain in force. */
        suspend fun <T> assistantPhase(localPrimary: Boolean, sameProvider: Boolean,
            phase: AssistantHelpPhase, block: suspend () -> T): T =
            if (localPrimary && sameProvider && phase in setOf(AssistantHelpPhase.ANSWER, AssistantHelpPhase.FINAL)) block()
            else withContext(excluded()) { block() }
        /** Direct private classifiers also bypass delegation; they must never teach answer compute. */
        suspend fun <T> localExecution(phase: LocalModelExecutionPhase, block: suspend () -> T): T =
            if (phase == LocalModelExecutionPhase.ANSWER) block() else withContext(excluded()) { block() }
    }
}

/** Local timing math. Explicit Direct benchmark admission grants no request or routing authority. */
internal object LocalComputeTimingPolicy {
    const val MAX_KEYS = 64
    const val MAX_PER_BACKEND = 8
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    const val MAX_DURATION_MS = 610_000L
    private const val MIN_SUCCESSES = 3

    enum class Outcome { SUCCESS, FAILURE, CANCELLED }
    data class Sample(val backend: RustInferenceWorkerBackend, val durationMs: Long, val atMs: Long,
        val outcome: Outcome, val promptTokens: Int = 0, val outputTokens: Int = 0)

    fun failureOutcome(kind: RustInferenceFailureKind): Outcome? = when (kind) {
        RustInferenceFailureKind.DEADLINE, RustInferenceFailureKind.INFERENCE_FAILURE,
        RustInferenceFailureKind.INVALID_RESPONSE, RustInferenceFailureKind.CONNECTION_FAILED -> Outcome.FAILURE
        RustInferenceFailureKind.CANCELLED, RustInferenceFailureKind.REQUEST_REJECTED -> null
    }

    fun fresh(sample: Sample, nowMs: Long) = sample.backend in setOf(RustInferenceWorkerBackend.CPU,
        RustInferenceWorkerBackend.VULKAN) && sample.outcome != Outcome.CANCELLED &&
        sample.durationMs in 1..MAX_DURATION_MS && sample.atMs in (nowMs - MAX_AGE_MS)..nowMs &&
        sample.promptTokens in 0..1_000_000 && sample.outputTokens in 0..1024 &&
        (sample.outcome != Outcome.SUCCESS || sample.outputTokens > 0)

    /** Explicit candidate validation only. Passive V1 fresh/append still reject Direct. */
    fun fresh(sample: Sample, nowMs: Long, candidateBackend: RustInferenceWorkerBackend): Boolean {
        require(candidateBackend == RustInferenceWorkerBackend.VULKAN ||
            candidateBackend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
        return sample.backend in setOf(RustInferenceWorkerBackend.CPU, candidateBackend) &&
            sample.outcome != Outcome.CANCELLED && sample.durationMs in 1..MAX_DURATION_MS &&
            sample.atMs in (nowMs - MAX_AGE_MS)..nowMs && sample.promptTokens in 0..1_000_000 &&
            sample.outputTokens in 0..1024 && (sample.outcome != Outcome.SUCCESS || sample.outputTokens > 0)
    }

    fun append(previous: List<Sample>, sample: Sample, nowMs: Long): List<Sample> {
        // Cancellation is not a slow/failing backend and does not evict useful evidence.
        if (sample.outcome == Outcome.CANCELLED) return previous
        if (!fresh(sample, nowMs)) return previous
        return (previous.filter { fresh(it, nowMs) } + sample).groupBy { it.backend }.values
            .flatMap { it.takeLast(MAX_PER_BACKEND) }.sortedBy { it.atMs }
    }

    /** Separate candidate lists let an already-warm CPU compete with a cold Vulkan load fairly. */
    fun choose(cpuHistory: List<Sample>, vulkanHistory: List<Sample>, nowMs: Long): RustInferenceWorkerBackend =
        choose(cpuHistory, vulkanHistory, nowMs, RustInferenceWorkerBackend.VULKAN)

    /** Same comparator for one explicit candidate. No backend remapping or implicit NPU authority. */
    fun choose(cpuHistory: List<Sample>, candidateHistory: List<Sample>, nowMs: Long,
        candidateBackend: RustInferenceWorkerBackend): RustInferenceWorkerBackend {
        require(candidateBackend == RustInferenceWorkerBackend.VULKAN ||
            candidateBackend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)
        fun recent(history: List<Sample>, backend: RustInferenceWorkerBackend): List<Sample>? {
            val samples = history.filter { it.backend == backend && fresh(it, nowMs, candidateBackend) }.takeLast(MIN_SUCCESSES)
            return samples.takeIf { it.size == MIN_SUCCESSES && it.all { row -> row.outcome == Outcome.SUCCESS } }
        }
        val cpu = recent(cpuHistory, RustInferenceWorkerBackend.CPU) ?: return RustInferenceWorkerBackend.CPU
        val candidate = recent(candidateHistory, candidateBackend) ?: return RustInferenceWorkerBackend.CPU
        val all = cpu + candidate
        // Shorter/truncated answers or substantially different prefill work must not manufacture a speed win.
        if (all.maxOf { it.outputTokens } > all.minOf { it.outputTokens } * 1.5 ||
            all.maxOf { it.promptTokens } > all.minOf { it.promptTokens } * 1.5 + 64) return RustInferenceWorkerBackend.CPU
        fun stable(rows: List<Sample>) = rows.maxOf { it.durationMs } <= rows.minOf { it.durationMs } * 2.0
        if (!stable(cpu) || !stable(candidate)) return RustInferenceWorkerBackend.CPU
        val cpuMedian = cpu.map { it.durationMs }.sorted()[1]
        val candidateMedian = candidate.map { it.durationMs }.sorted()[1]
        return if (candidateMedian <= cpuMedian * 0.8 && candidate.maxOf { it.durationMs } <= cpu.minOf { it.durationMs } * 0.85)
            candidateBackend else RustInferenceWorkerBackend.CPU
    }

    /** Cohort completeness is independent of which warmth pair the caller will compare.
     * A fresh CPU/Direct failure anywhere in this explicit benchmark blocks Direct,
     * including a failure followed by three successes. A new run is not a refund:
     * the caller owns failure retention, exact run provenance and freshness keys.
     */
    fun directBenchmarkReady(cpuCold: List<Sample>, cpuWarm: List<Sample>, directCold: List<Sample>,
        directWarm: List<Sample>, nowMs: Long): Boolean {
        val direct = RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON
        val cohorts = listOf(cpuCold to RustInferenceWorkerBackend.CPU, cpuWarm to RustInferenceWorkerBackend.CPU,
            directCold to direct, directWarm to direct)
        if (cohorts.any { (rows, _) -> rows.any {
                fresh(it, nowMs, direct) && it.outcome == Outcome.FAILURE
            } }) return false
        return cohorts.all { (rows, backend) ->
            val latest = rows.filter { it.backend == backend && fresh(it, nowMs, direct) }.takeLast(MIN_SUCCESSES)
            latest.size == MIN_SUCCESSES && latest.all { it.outcome == Outcome.SUCCESS }
        }
    }

    /** Coarse shape only; neither this string nor the store contains request text or image bytes. */
    fun shape(inputBytes: Long, imagePixels: List<Long>, maxOutputTokens: Int): String {
        require(inputBytes >= 0 && imagePixels.size <= 4 && imagePixels.all { it > 0 } && maxOutputTokens in 1..1024)
        fun bucket(value: Long): Long {
            var result = 256L
            while (result < value && result < (1L shl 32)) result *= 2
            return result
        }
        return "${if (imagePixels.isEmpty()) "text" else "image"}:${bucket(inputBytes)}:" +
            imagePixels.map(::bucket).sorted().joinToString(",") + ":$maxOutputTokens"
    }
}
