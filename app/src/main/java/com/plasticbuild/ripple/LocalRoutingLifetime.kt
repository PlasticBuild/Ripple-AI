package com.plasticbuild.ripple

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Routing work is awaited, never launched. Completion clears only its exact UI identity;
 * it does not unload shared answer weights or cancel another runtime owner. */
internal object LocalRoutingLifetime {
    suspend fun <T> run(execution: LocalModelExecution,
        started: suspend (LocalModelExecution) -> Unit,
        completed: suspend (LocalModelExecution) -> Unit,
        operation: suspend () -> T): T {
        require(execution.phase == LocalModelExecutionPhase.ROUTING)
        try {
            started(execution)
            return operation()
        } finally {
            withContext(NonCancellable) { completed(execution) }
        }
    }
}
