package com.plasticbuild.ripple

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class LocalModelDownloadPhase { IDLE, DOWNLOADING, VERIFYING, PAUSED, ERROR, COMPLETE }
data class LocalModelDownloadPlan(
    val phase: LocalModelDownloadPhase = LocalModelDownloadPhase.IDLE,
    val currentProfileId: String? = null,
    val completed: Int = 0,
    val total: Int = 0,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val message: String? = null,
) {
    val progress: Float get() = if (totalBytes <= 0) 0f else
        (downloadedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f)
}

/** Testable queue inputs. Production supplies the same pinned/verified storage as a single download. */
internal data class LocalModelDownloadTarget(
    val id: String, val totalBytes: Long, val installed: () -> Boolean, val downloaded: () -> Long,
    val install: suspend ((LocalModelPhase, Long) -> Unit) -> Unit,
)

internal object LocalModelDownloadRunner {
    suspend fun run(targets: List<LocalModelDownloadTarget>, update: (LocalModelDownloadPlan) -> Unit) {
        require(targets.map { it.id }.toSet().size == targets.size && targets.all { it.totalBytes > 0 })
        fun state(phase: LocalModelDownloadPhase, current: String? = null, message: String? = null): LocalModelDownloadPlan {
            var complete = 0
            var downloaded = 0L
            targets.forEach {
                if (it.installed()) { complete++; downloaded += it.totalBytes }
                else downloaded += it.downloaded().coerceIn(0L, it.totalBytes)
            }
            return LocalModelDownloadPlan(phase, current, complete, targets.size,
                downloaded, targets.sumOf { it.totalBytes }, message)
        }
        for (target in targets) {
            currentCoroutineContext().ensureActive()
            if (target.installed()) continue
            update(state(LocalModelDownloadPhase.DOWNLOADING, target.id))
            target.install { phase, _ ->
                update(state(if (phase == LocalModelPhase.VERIFYING) LocalModelDownloadPhase.VERIFYING
                    else LocalModelDownloadPhase.DOWNLOADING, target.id))
            }
            currentCoroutineContext().ensureActive()
            if (!target.installed()) throw IOException("A model could not be verified. Resume to try again.")
            update(state(LocalModelDownloadPhase.DOWNLOADING, target.id))
        }
        currentCoroutineContext().ensureActive()
        update(state(LocalModelDownloadPhase.COMPLETE, message = "All built-in models are ready."))
    }
}

/** Explicit starts only, one owner, and generation-tagged callbacks so a cancelled queue cannot overwrite a new one. */
internal class LocalModelDownloadController {
    private val mutable = MutableStateFlow(LocalModelDownloadPlan())
    val state = mutable.asStateFlow()
    private var generation = 0L
    private var current: Job? = null
    @Synchronized fun activeJob(): Job? = current?.takeIf { it.isActive }
    @Synchronized fun start(scope: CoroutineScope, initial: LocalModelDownloadPlan,
        run: suspend ((LocalModelDownloadPlan) -> Unit) -> Unit): Job {
        activeJob()?.let { return it }
        val ticket = ++generation
        mutable.value = initial
        return scope.launch(start = CoroutineStart.LAZY) {
            try { run { publish(ticket, it) } }
            catch (cancelled: CancellationException) {
                finish(ticket, LocalModelDownloadPhase.PAUSED, "Downloads paused. Resume when ready.")
                throw cancelled
            } catch (failure: Exception) {
                if (!currentCoroutineContext().isActive) {
                    finish(ticket, LocalModelDownloadPhase.PAUSED, "Downloads paused. Resume when ready.")
                    throw CancellationException("Model downloads paused").apply { initCause(failure) }
                }
                finish(ticket, LocalModelDownloadPhase.ERROR, LocalModelStorageRecovery.failureMessage(failure, "Model download failed. Resume to retry."))
            }
        }.also { current = it; it.start() }
    }
    @Synchronized fun pause() {
        if (current?.isActive != true) return
        generation++ // Already queued callbacks from the old transfer are now stale.
        current?.cancel()
        mutable.value = mutable.value.copy(phase = LocalModelDownloadPhase.PAUSED,
            message = "Downloads paused. Resume when ready.")
    }
    /** A catalog pack was removed: old completion counts must no longer describe installed storage. */
    @Synchronized fun reset() {
        generation++
        current?.cancel()
        mutable.value = LocalModelDownloadPlan()
    }
    @Synchronized private fun publish(ticket: Long, value: LocalModelDownloadPlan) {
        if (generation == ticket) mutable.value = value
    }
    @Synchronized private fun finish(ticket: Long, phase: LocalModelDownloadPhase, message: String) {
        if (generation == ticket) mutable.value = mutable.value.copy(phase = phase, message = message)
    }
}
