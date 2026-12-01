package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

/** Explicit public-transport candidate. Publication binding and the production catalog are separate gates. */
internal object LocusNpuDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val updates = MutableStateFlow(LocusDownloadStatus(totalBytes = LocusNpuTransportCandidate.plan.totalBytes))
    val status = updates.asStateFlow()
    private var active: Job? = null
    private var preparationOwner: LocusCompiledInstall? = null
    private var compiledOwner: LocusCompiledInstall? = null
    private var session: LocusNpuTransport.Session? = null
    private var generation = 0L
    fun catalogId(): String = LocusNpuTransportCandidate.plan.catalogId
    fun recognizedCatalog(id: String): Boolean = LocusNpuTransportCandidate.publicationBound && id == catalogId() &&
        runCatching { LocusNpuCatalog.requireEntry(id); true }.getOrDefault(false)
    fun available(context: Context): Boolean = recognizedCatalog(catalogId()) && LocusRouteAndroid.device().eligible() && LocusNative.available()

    @Synchronized fun download(context: Context, id: String = catalogId()): Job = start(context, id, false)
    /** Explicit restart removes only this catalog's enumerated committed/pending trees under both store locks. */
    @Synchronized fun restart(context: Context, id: String = catalogId()): Job {
        check(active?.isActive != true) { "Pause the NPU download before restarting" }
        return start(context, id, true)
    }
    private fun start(context: Context, id: String, restart: Boolean): Job {
        require(id == catalogId() && available(context)) { "The public NPU catalog and published transport are not enabled" }
        ModelDownloadWork.checkRestoringRequest(context)
        active?.takeIf { it.isActive }?.let { return it }
        val app = context.applicationContext
        val entry = LocusNpuCatalog.requireEntry(id)
        val transport = LocusNpuTransportCandidate.plan
        check(entry.preparation.identity == transport.preparationId)
        val expected = entry.preparation.files.map { "preparation/${it.path}" to (it.bytes to it.sha256) } +
            entry.plan.files.map { "compiled/${it.path}" to (it.bytes to it.sha256) }
        check(expected == transport.files.map { it.key to (it.bytes to it.sha256) }) { "Public transport and typed installation differ" }
        val lease = ModelDownloadWork.begin(app, ModelDownloadKind.LOCUS_NPU, id)
        val ticket = ++generation
        val prep = LocusCompiledInstall(); val compiled = LocusCompiledInstall()
        val attemptSource = AtomicReference<LocusNpuTransport.Session?>()
        preparationOwner = prep; compiledOwner = compiled
        updates.value = LocusDownloadStatus(if (restart) LocusDownloadPhase.REMOVING else LocusDownloadPhase.DOWNLOADING,
            totalBytes = transport.totalBytes)
        return scope.launch(start = CoroutineStart.LAZY) {
            var source: LocusNpuTransport.Session? = null
            try {
                lease.awaitReady()
                mutex.withLock {
                    currentCoroutineContext().ensureActive()
                    if (restart) LocusNpuModelManager.remove(app, id)
                    val coroutine = currentCoroutineContext()
                    val cancel = LocusStoreCancellation { coroutine.ensureActive(); prep.check(); compiled.check() }
                    if (!restart && LocusNpuModelManager.installedChoices(app).any { it.id == id }) {
                        // A restart/redelivery after committed publication reauthenticates the existing
                        // immutable pair. Marker hints alone neither authenticate nor trigger a copy.
                        LocusPreparationAndroidStore.create(app, entry.preparation).acquireLease(cancel).use {
                            LocusCompiledAndroidStore.create(app, entry.plan).acquireLease(cancel).use { }
                        }
                    } else {
                        source = LocusNpuTransport.Session(transport, { cancel.check() }, { bytes ->
                            publish(ticket, LocusDownloadStatus(if (bytes == transport.totalBytes) LocusDownloadPhase.VERIFYING else LocusDownloadPhase.DOWNLOADING,
                                bytes, transport.totalBytes))
                        })
                        attemptSource.set(source)
                        synchronized(this@LocusNpuDownloads) { if (ticket == generation) session = source }
                        val provider = checkNotNull(source)
                        LocusNpuModelManager.installFrom(app, id, prep, compiled,
                            { provider.open("preparation", it.path, it.bytes, it.sha256) },
                            { provider.open("compiled", it.path, it.bytes, it.sha256) })
                        provider.requireComplete()
                    }
                }
                publish(ticket, LocusDownloadStatus(LocusDownloadPhase.READY, transport.totalBytes, transport.totalBytes,
                    "NPU files installed. Select NPU explicitly to use them."))
            } catch (cancelled: CancellationException) {
                publish(ticket, LocusDownloadStatus(LocusDownloadPhase.PAUSED, updates.value.downloadedBytes, transport.totalBytes,
                    "NPU download stopped. Restart removes this incomplete setup before downloading again."))
                throw cancelled
            } catch (_: Exception) {
                publish(ticket, LocusDownloadStatus(LocusDownloadPhase.ERROR, updates.value.downloadedBytes, transport.totalBytes,
                    "NPU files could not download or verify. Restart this incomplete setup when ready."))
            } finally {
                source?.close()
                synchronized(this@LocusNpuDownloads) {
                    if (ticket == generation) { active = null; session = null; preparationOwner = null; compiledOwner = null }
                }
            }
        }.also { job -> active = job; lease.bind(job) { prep.cancel(); compiled.cancel(); attemptSource.get()?.cancel() }; job.start() }
    }
    @Synchronized fun pause() {
        ModelDownloadWork.revoke(ModelDownloadKind.LOCUS_NPU)
        preparationOwner?.cancel(); compiledOwner?.cancel(); session?.cancel(); active?.cancel()
    }
    @Synchronized private fun publish(ticket: Long, value: LocusDownloadStatus) { if (ticket == generation) updates.value = value }
}
