package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class LocalModelPreparationPhase { IDLE, LOADING, READY, ERROR }
internal enum class LocalModelPreparationOperation { LOAD, PREPARE_FILES }
internal data class LocalModelPreparationState(
    val profileId: String? = null,
    val phase: LocalModelPreparationPhase = LocalModelPreparationPhase.IDLE,
    val request: Long? = null,
    val operation: LocalModelPreparationOperation = LocalModelPreparationOperation.LOAD,
    val stopping: Boolean = false,
) {
    val label: String? get() = if (operation == LocalModelPreparationOperation.PREPARE_FILES) when (phase) {
        LocalModelPreparationPhase.IDLE -> null
        LocalModelPreparationPhase.LOADING -> if (stopping) "Stopping model preparation…" else "Preparing model for first use…"
        LocalModelPreparationPhase.READY -> "Model files prepared"
        LocalModelPreparationPhase.ERROR -> "Could not prepare model. Choose it again to retry."
    } else when (phase) {
        LocalModelPreparationPhase.IDLE -> null
        LocalModelPreparationPhase.LOADING -> "Loading model…"
        LocalModelPreparationPhase.READY -> "Model ready"
        LocalModelPreparationPhase.ERROR -> "Could not load model. Send a request to try again."
    }
}

/** Owns only explicit selection work; the runtime mutex joins native work before reuse. */
internal class LocalModelPreparation(private val scope: CoroutineScope) {
    private val lock = Any()
    private val changes = MutableStateFlow(LocalModelPreparationState())
    val state = changes.asStateFlow()
    private var revision = 0L
    private var pending: Job? = null

    fun start(profileId: String, reserve: () -> LocalAiPreparationAdmission, load: suspend () -> Long): Job = synchronized(lock) {
        pending?.cancel()
        val admission = reserve()
        val at = ++revision
        changes.value = LocalModelPreparationState(profileId, LocalModelPreparationPhase.LOADING)
        scope.launch(start = CoroutineStart.LAZY) {
            try {
                var request = 0L
                admission.run { request = load() }
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    if (revision == at) changes.value = LocalModelPreparationState(profileId, LocalModelPreparationPhase.READY, request)
                }
            } catch (cancelled: CancellationException) {
                synchronized(lock) { if (revision == at) changes.value = LocalModelPreparationState() }
                throw cancelled
            } catch (_: Exception) {
                synchronized(lock) { if (revision == at) changes.value = LocalModelPreparationState(profileId, LocalModelPreparationPhase.ERROR) }
            } finally { synchronized(lock) { if (revision == at) pending = null } }
        }.also { pending = it; it.start() }
    }

    fun interrupt(clearReady: Boolean = false) = synchronized(lock) {
        val loading = pending != null
        pending?.cancel(); pending = null
        ++revision
        if (loading || clearReady) changes.value = LocalModelPreparationState()
    }

    fun retired(request: Long) = synchronized(lock) {
        if (changes.value.request == request) changes.value = LocalModelPreparationState()
    }

    companion object {
        fun eligible(automatic: Boolean, fusion: Boolean, installed: Boolean) = !automatic && !fusion && installed
    }
}
