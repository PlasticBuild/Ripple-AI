package com.plasticbuild.ripple

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Fixed synthetic work only. A result is publishable only after every owned session retires. */
internal object DirectAutomaticCollector {
    interface Session {
        suspend fun generate(warm: Boolean): LocalComputeTimingPolicy.Sample
        suspend fun retained(): Boolean
        suspend fun closeAndJoin()
    }
    suspend fun collect(open: suspend (RustInferenceWorkerBackend) -> Session,
        current: () -> Unit, progress: (Int, RustInferenceWorkerBackend, Boolean) -> Unit): DirectAutomaticEvidence.Cohorts {
        val rows = List(4) { mutableListOf<LocalComputeTimingPolicy.Sample>() }
        var completed = 0
        // Alternate backends for each independent cold/warm pair.
        repeat(3) {
            for (backend in listOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)) {
                currentCoroutineContext().ensureActive(); current()
                val session = open(backend)
                var primary: Throwable? = null
                try {
                    for (warm in listOf(false, true)) {
                        currentCoroutineContext().ensureActive(); current()
                        if (warm) check(session.retained()) { "The benchmark worker is no longer resident." }
                        progress(completed, backend, warm)
                        val row = session.generate(warm)
                        currentCoroutineContext().ensureActive(); current()
                        require(row.backend == backend && row.outcome == LocalComputeTimingPolicy.Outcome.SUCCESS &&
                            LocalComputeTimingPolicy.fresh(row, row.atMs, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
                        rows[(if (backend == RustInferenceWorkerBackend.CPU) 0 else 2) + if (warm) 1 else 0].add(row)
                        completed++
                    }
                } catch (failure: Throwable) { primary = failure; throw failure }
                finally {
                    try { withContext(NonCancellable) { session.closeAndJoin() } }
                    catch (cleanup: Throwable) { if (primary != null) primary.addSuppressed(cleanup) else throw cleanup }
                }
            }
        }
        currentCoroutineContext().ensureActive(); current()
        return DirectAutomaticEvidence.Cohorts(rows[0], rows[1], rows[2], rows[3])
    }
}
