package com.plasticbuild.ripple

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One screen's explicit button operation only; never cancels a global runtime or external session. */
internal class MemoryCleanerUiOperation {
    private var alive = true
    private var owner: Any? = null
    private var job: Job? = null
    val busy: Boolean get() = owner != null

    fun launch(scope: CoroutineScope, permitted: () -> Boolean, busyChanged: (Boolean) -> Unit,
        action: suspend (current: () -> Boolean) -> Unit): Boolean {
        if (!alive || busy || !permitted()) return false
        val ticket = Any(); owner = ticket
        fun finished() {
            if (owner === ticket) {
                owner = null; job = null
                if (alive) busyChanged(false)
            }
        }
        val started = scope.launch(start = CoroutineStart.LAZY) {
            val coroutine = currentCoroutineContext()
            fun current() = alive && owner === ticket && coroutine.isActive && permitted()
            try { if (current()) action(::current) }
            finally { finished() }
        }
        // Assign before starting: an immediate completion cannot leave a stale completed Job.
        job = started; busyChanged(true)
        // A queued coroutine cancelled before its body never reaches that body's finally.
        started.invokeOnCompletion { finished() }
        started.start()
        return true
    }

    fun cancel() { job?.cancel() }
    fun close() { alive = false; job?.cancel() }
}
