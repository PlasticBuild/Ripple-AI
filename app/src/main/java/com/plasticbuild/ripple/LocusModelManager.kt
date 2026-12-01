package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

internal enum class LocusDownloadPhase { IDLE, DOWNLOADING, VERIFYING, READY, PAUSED, REMOVING, ERROR }
internal data class LocusDownloadStatus(val phase: LocusDownloadPhase = LocusDownloadPhase.IDLE,
    val downloadedBytes: Long = 0, val totalBytes: Long = LocusOriginalModelPlan.LOCUS_2B.totalBytes,
    val message: String? = null) {
    val busy get() = phase in setOf(LocusDownloadPhase.DOWNLOADING, LocusDownloadPhase.VERIFYING, LocusDownloadPhase.REMOVING)
}

/** Same explicit, resumable foreground-download protection as Ripple's other optional models. */
internal object LocusModelManager {
    const val PROFILE = "locus-2b-original-v1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val updates = MutableStateFlow(LocusDownloadStatus())
    val status = updates.asStateFlow()
    private var active: Job? = null
    private var owner: LocusInstallOwner? = null
    private var generation = 0L
    private fun store(context: Context) = LocusOriginalBundleStore(File(context.noBackupFilesDir, "locus-original"))
    suspend fun installed(context: Context): Boolean = withContext(Dispatchers.IO) { store(context).installed() }
    @Synchronized fun download(context: Context): Job {
        check(LocusNative.available()) { "This APK does not include native LOCUS." }
        ModelDownloadWork.checkRestoringRequest(context)
        active?.takeIf { it.isActive }?.let {
            check(updates.value.phase != LocusDownloadPhase.REMOVING) { "Wait for model removal to finish." }
            return it
        }
        val app = context.applicationContext
        val background = ModelDownloadWork.begin(app, ModelDownloadKind.LOCUS, PROFILE)
        val previous = active
        val ticket = ++generation
        val attempt = LocusInstallOwner(ticket); owner = attempt
        val storage = store(app)
        updates.value = LocusDownloadStatus(LocusDownloadPhase.DOWNLOADING)
        return scope.launch(start = CoroutineStart.LAZY) {
            try {
                background.awaitReady(); previous?.join()
                mutex.withLock {
                    currentCoroutineContext().ensureActive()
                    storage.install(attempt) { phase, bytes, total ->
                        publish(ticket, LocusDownloadStatus(if (phase == LocalModelPhase.VERIFYING)
                            LocusDownloadPhase.VERIFYING else LocusDownloadPhase.DOWNLOADING, bytes, total))
                    }
                }
                publish(ticket, LocusDownloadStatus(LocusDownloadPhase.READY, storage.totalBytes, storage.totalBytes,
                    "Local vision is ready. Describe an object or area to find."))
            } catch (cancelled: CancellationException) {
                publish(ticket, LocusDownloadStatus(LocusDownloadPhase.PAUSED, storage.downloaded(), storage.totalBytes,
                    "Download paused. Resume keeps the verified files.")); throw cancelled
            } catch (_: Exception) {
                val paused = !currentCoroutineContext().isActive
                publish(ticket, LocusDownloadStatus(if (paused) LocusDownloadPhase.PAUSED else LocusDownloadPhase.ERROR,
                    storage.downloaded(), storage.totalBytes, if (paused) "Download paused." else
                    "The files could not download or verify. Check your connection and free storage, then resume."))
            } finally { finish(ticket) }
        }.also { active = it; background.bind(it) { attempt.cancel() }; it.start() }
    }
    @Synchronized fun pause() {
        ModelDownloadWork.revoke(ModelDownloadKind.LOCUS)
        owner?.cancel(); active?.cancel()
    }
    @Synchronized fun remove(context: Context): Job {
        ModelDownloadWork.revoke(ModelDownloadKind.LOCUS, context)
        pause()
        val previous = active; val ticket = ++generation; val app = context.applicationContext
        updates.value = LocusDownloadStatus(LocusDownloadPhase.REMOVING)
        return scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                // Shared worker leases prevent deletion of a running model; no file is removed on contention.
                mutex.withLock { store(app).remove() }
                publish(ticket, LocusDownloadStatus(message = "Local vision files removed."))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { publish(ticket, LocusDownloadStatus(LocusDownloadPhase.ERROR,
                message = "Local vision is still using these files, or storage is unavailable. Stop it and try again.")) }
            finally { finish(ticket) }
        }.also { active = it; it.start() }
    }
    @Synchronized private fun publish(ticket: Long, value: LocusDownloadStatus) { if (generation == ticket) updates.value = value }
    @Synchronized private fun finish(ticket: Long) { if (generation == ticket) { active = null; owner = null } }
}
