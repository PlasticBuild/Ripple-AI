package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One preparation survives host recreation. Its token also rejects stale completions. */
internal class LauncherDraftRequests(private val scope: CoroutineScope) {
    private class Request(val id: String, val action: String) {
        var job: Job? = null
        var finished = false
    }
    private var current: Request? = null

    // All production callers and callbacks run on Android's main thread.
    fun begin(id: String, action: String, prepare: suspend () -> String,
        prepared: (String, String) -> Unit, failed: (Exception) -> Unit) {
        if (current?.id == id) return
        cancel()
        val request = Request(id, action).also { current = it }
        request.job = scope.launch {
            try {
                val target = prepare()
                ensureActive()
                if (current === request) prepared(request.action, target)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (current === request) failed(failure) }
            finally { request.finished = true }
        }
    }

    fun inProgress(id: String?) = id != null && current?.let { it.id == id && !it.finished } == true
    fun cancel(id: String? = null): Boolean {
        val request = current ?: return false
        if (id != null && request.id != id) return false
        current = null
        request.job?.cancel()
        return true
    }
}
