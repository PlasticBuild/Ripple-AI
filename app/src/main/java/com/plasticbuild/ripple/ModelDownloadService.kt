package com.plasticbuild.ripple

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.AtomicFile
import androidx.core.content.ContextCompat
import com.plasticbuild.ripple.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal enum class ModelDownloadKind { LOCAL_AI, SPEECH, LOCUS, LOCUS_NPU }

/** Approval is private to this installation, finite, and names only an explicit catalog selection. */
internal data class ModelDownloadRequest(
    val id: String,
    val kind: ModelDownloadKind,
    val profile: String,
    val createdAt: Long,
) {
    fun valid(now: Long): Boolean = id.matches(Regex("[a-f0-9-]{36}")) &&
        createdAt > 0L && now >= createdAt && now - createdAt < ModelDownloadWork.LIMIT_MILLIS &&
        when (kind) {
            ModelDownloadKind.LOCAL_AI -> profile == ALL_LOCAL || LocalModelCatalog.profiles.any { it.id == profile }
            ModelDownloadKind.SPEECH -> WhisperModelCatalog.profile(profile)?.bundled == false
            ModelDownloadKind.LOCUS -> profile == LocusModelManager.PROFILE
            ModelDownloadKind.LOCUS_NPU -> LocusNpuDownloads.recognizedCatalog(profile)
        }

    // This identity authorizes this exact reviewed bundle. Older bulk approval
    // cannot authorize the newly required 3B pack after a catalog update.
    companion object { const val ALL_LOCAL = "all_standard_v2" }
}

/** This file is excluded from backup. A canceled or completed token cannot remove a newer approval. */
internal class ModelDownloadRequests(directory: File) {
    private val file = AtomicFile(File(directory, "model-download-requests.json"))
    fun read(now: Long = System.currentTimeMillis()): List<ModelDownloadRequest> = try {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) emptyList()
        else file.openRead().use { input ->
            val bytes = input.readBytesLimited(16_384)
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            if (json.getInt("version") != 1) emptyList() else {
                val values = json.getJSONArray("requests")
                if (values.length() > ModelDownloadKind.entries.size) emptyList() else
                    (0 until values.length()).map { index -> values.getJSONObject(index).let {
                        ModelDownloadRequest(it.getString("id"), ModelDownloadKind.valueOf(it.getString("kind")),
                            it.getString("profile"), it.getLong("createdAt"))
                    } }.filter { it.valid(now) }.distinctBy { it.kind }
            }
        }
    } catch (_: Exception) { emptyList() }

    fun put(value: ModelDownloadRequest) { write(read().filterNot { it.kind == value.kind } + value) }
    fun remove(kind: ModelDownloadKind, id: String? = null) {
        write(read().filterNot { it.kind == kind && (id == null || id == it.id) })
    }
    fun clear() { file.delete() }
    private fun write(values: List<ModelDownloadRequest>) {
        if (values.isEmpty()) { clear(); return }
        if (!file.baseFile.parentFile!!.isDirectory && !file.baseFile.parentFile!!.mkdirs())
            throw IOException("Could not save the approved model download.")
        val items = JSONArray().apply { values.forEach { value -> put(JSONObject()
            .put("id", value.id).put("kind", value.kind.name).put("profile", value.profile).put("createdAt", value.createdAt)) } }
        val output = file.startWrite()
        try {
            output.write(JSONObject().put("version", 1).put("requests", items).toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (failure: Throwable) { file.failWrite(output); throw failure }
    }
    private fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            if (output.size() + count > limit) throw IOException("Invalid model download approval.")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}

/** Existing transfer jobs retain their own storage/cancellation owner; the service protects their lifetime. */
internal object ModelDownloadWork {
    // Leave a margin below Android 15's shared six-hour dataSync foreground-service allowance.
    const val LIMIT_MILLIS = 5L * 60L * 60L * 1000L + 45L * 60L * 1000L
    internal class Lease(val app: Context, val request: ModelDownloadRequest, val persistent: Boolean) {
        val ready = CompletableDeferred<Boolean>()
        var job: Job? = null
        var interrupt: (() -> Unit)? = null
        var owner: Long? = null
        var retained = false
        suspend fun awaitReady() {
            val available = try { withTimeout(5_000L) { ready.await() } }
            catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
                throw IOException("Background download protection did not start. Reopen Ripple and resume.", failure)
            }
            if (!available) throw IOException("Background download protection could not start. Reopen Ripple and resume.")
        }
        fun bind(value: Job, onInterrupt: () -> Unit = {}) {
            synchronized(ModelDownloadWork) { job = value; interrupt = onInterrupt }
            value.invokeOnCompletion { finish(this) }
        }
    }
    private val leases = linkedMapOf<String, Lease>()
    private var serviceOwner: Long? = null
    private var knownApp: Context? = null
    private val restoring = ThreadLocal<ModelDownloadRequest?>()
    private fun store(context: Context) = ModelDownloadRequests(context.noBackupFilesDir)

    @Synchronized fun begin(context: Context, kind: ModelDownloadKind, profile: String, persistent: Boolean = true): Lease {
        check(persistent || BuildConfig.DEBUG) { "Transient transfer fixtures are only available in debug builds" }
        val app = context.applicationContext ?: context
        knownApp = app
        val replay = restoring.get()?.takeIf { it.kind == kind && it.profile == profile }
        if (replay != null && store(app).read().none { it.id == replay.id })
            throw IOException("This model download was canceled or expired.")
        val request = replay ?: ModelDownloadRequest(UUID.randomUUID().toString(), kind, profile, System.currentTimeMillis())
        require(request.valid(System.currentTimeMillis())) { "Unknown or expired model download" }
        val previousApproval = if (persistent) store(app).read().firstOrNull { it.kind == kind } else null
        if (persistent) store(app).put(request)
        val lease = Lease(app, request, persistent)
        leases[request.id] = lease
        serviceOwner?.let { lease.owner = it; lease.ready.complete(true) }
        try { ContextCompat.startForegroundService(app, Intent(app, ModelDownloadService::class.java)) }
        catch (failure: Exception) {
            leases.remove(request.id)
            if (persistent) {
                if (previousApproval != null) runCatching { store(app).put(previousApproval) }.onFailure { store(app).clear() }
                else removeApproval(lease)
            }
            lease.ready.complete(false)
            throw IOException("Android could not start the background download. Reopen Ripple and try again.", failure)
        }
        return lease
    }

    /** Called only by an actual service start/redelivery, never by application startup or boot. */
    fun restore(context: Context) {
        val saved = synchronized(this) { knownApp = context.applicationContext ?: context; store(context).read() }
        saved.forEach { request ->
            val needed = synchronized(this) { leases.values.none { it.request.kind == request.kind } &&
                store(context).read().any { it.id == request.id } }
            if (needed) {
                restoring.set(request)
                try {
                    when (request.kind) {
                        ModelDownloadKind.LOCAL_AI -> if (request.profile == ModelDownloadRequest.ALL_LOCAL)
                            LocalModelManager.downloadAll(context) else LocalModelManager.downloadPack(context, request.profile)
                        ModelDownloadKind.SPEECH -> WhisperModelDownloads.download(context, request.profile)
                        ModelDownloadKind.LOCUS -> LocusModelManager.download(context)
                        ModelDownloadKind.LOCUS_NPU -> LocusNpuDownloads.download(context, request.profile)
                    }
                } catch (_: Exception) {
                    synchronized(this) { runCatching { store(context).remove(request.kind, request.id) }.onFailure { store(context).clear() } }
                } finally { restoring.remove() }
            }
        }
    }

    @Synchronized fun activate(owner: Long) {
        serviceOwner = owner
        leases.values.forEach { it.owner = owner; it.ready.complete(true) }
    }
    @Synchronized fun deactivate(owner: Long) { if (serviceOwner == owner) serviceOwner = null }
    /** Recheck while the manager's monitor is held, before changing any current transfer. */
    @Synchronized fun checkRestoringRequest(context: Context) {
        restoring.get()?.let { request ->
            if (store(context).read().none { it.id == request.id }) throw IOException("This model download was canceled or expired.")
        }
    }
    @Synchronized fun activeKinds(): Set<ModelDownloadKind> = leases.values.map { it.request.kind }.toSet()
    @Synchronized fun hasWork(): Boolean = leases.isNotEmpty()
    @Synchronized fun remainingMillis(): Long = leases.values.minOfOrNull {
        LIMIT_MILLIS - (System.currentTimeMillis() - it.request.createdAt).coerceAtLeast(0L)
    }?.coerceIn(1L, LIMIT_MILLIS) ?: LIMIT_MILLIS
    @Synchronized fun retireIfIdle(owner: Long): Boolean {
        if (serviceOwner != owner || leases.isNotEmpty()) return false
        serviceOwner = null
        return true
    }

    fun revoke(kind: ModelDownloadKind, context: Context? = null) {
        val removed = synchronized(this) {
            val entries = leases.values.filter { it.request.kind == kind }
            val apps = (entries.map { it.app } + listOfNotNull(context?.applicationContext ?: context, knownApp))
                .distinctBy { it.noBackupFilesDir.path }
            apps.forEach { app ->
                val replay = restoring.get()?.takeIf { it.kind == kind }
                runCatching {
                    if (replay == null) store(app).remove(kind) else entries.filter { it.request.id != replay.id }.forEach(::removeApproval)
                }.onFailure { store(app).clear() }
            }
            entries.forEach { leases.remove(it.request.id); it.ready.complete(false) }
            entries
        }
        removed.forEach { it.job?.cancel(); runCatching { it.interrupt?.invoke() } }
        ModelDownloadService.requestIdleStop()
    }
    private fun finish(lease: Lease) {
        synchronized(this) {
            if (leases[lease.request.id] !== lease) return
            leases.remove(lease.request.id)
            if (!lease.retained && lease.persistent) removeApproval(lease)
        }
        ModelDownloadService.requestIdleStop()
    }
    private fun removeApproval(lease: Lease) {
        runCatching { store(lease.app).remove(lease.request.kind, lease.request.id) }.onFailure { store(lease.app).clear() }
    }

    /** An unexpected service destruction retains only still-approved plans for Android redelivery. */
    fun serviceLost(owner: Long) {
        val removed = synchronized(this) {
            if (serviceOwner == owner) serviceOwner = null
            leases.values.filter { it.owner == owner }.also { entries -> entries.forEach {
                it.retained = it.persistent
                it.ready.complete(false)
                leases.remove(it.request.id)
            } }
        }
        removed.forEach { it.job?.cancel(); runCatching { it.interrupt?.invoke() } }
    }
    fun pauseAll(context: Context) {
        // Also revoke persisted plans when a stale Pause intent arrives after process recreation.
        synchronized(this) { store(context).clear() }
        LocalModelManager.cancel()
        WhisperModelDownloads.pause()
        LocusModelManager.pause()
        LocusNpuDownloads.pause()
        ModelDownloadKind.entries.forEach { revoke(it, context) }
    }
}

/** User-started downloads survive Home, dialog dismissal, screen lock, and task removal. */
class ModelDownloadService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val owner = owners.incrementAndGet()
    private var wakeLock: PowerManager.WakeLock? = null
    private var retiring = false
    private var restartRequested = false
    private var promoted = false
    private var expiryScheduled = false
    private val expire = Runnable { pause("Background download time limit reached. Open Ripple to resume.") }
    private val refreshNotice = Runnable { if (promoted && !retiring && ModelDownloadWork.hasWork())
        getSystemService(NotificationManager::class.java).notify(NOTICE, notice()) }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        current = this
        scope.launch {
            combine(LocalModelManager.status, LocalModelManager.downloadPlan, WhisperModelDownloads.status,
                LocusModelManager.status, LocusNpuDownloads.status) { _, _, _, _, _ -> Unit }
                .collect {
                    if (!handler.hasCallbacks(refreshNotice)) handler.postDelayed(refreshNotice, 500L)
                }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (retiring) {
            // Build 60: every start comes from startForegroundService, so it must reach startForeground
            // even while this instance is stopping; otherwise Android treats the app as having broken
            // that contract. A later start without work must not cancel an already requested restart.
            runCatching { promoteToForeground() }
            restartRequested = restartRequested || ModelDownloadWork.hasWork()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            promoteToForeground()
            manager.cancel(PAUSED_NOTICE)
            promoted = true
            if (intent?.action == PAUSE) {
                pause("Downloads paused. Open Ripple to resume.")
                return START_NOT_STICKY
            }
            ModelDownloadWork.activate(owner)
            ModelDownloadWork.restore(this)
            if (!ModelDownloadWork.hasWork()) {
                retire()
                return START_NOT_STICKY
            }
            if (!expiryScheduled) {
                expiryScheduled = true
                val remaining = ModelDownloadWork.remainingMillis()
                handler.postDelayed(expire, remaining)
                wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ripple:model-download")
                    .apply { setReferenceCounted(false); acquire(remaining) }
            }
            manager.notify(NOTICE, notice())
        } catch (_: Exception) {
            pause("Android could not protect the background download. Open Ripple to resume.")
            return START_NOT_STICKY
        }
        // Android can redeliver this explicit start after reclaiming the process; no boot receiver starts it.
        return START_REDELIVER_INTENT
    }
    private fun promoteToForeground() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Model downloads", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Progress and Pause for model downloads you start"; setSound(null, null) })
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTICE, notice(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTICE, notice())
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        pause("Android's background download time limit reached. Open Ripple to resume.")
    }
    private fun notice(message: String? = null): Notification {
        val kinds = ModelDownloadWork.activeKinds()
        val local = LocalModelManager.status.value
        val queue = LocalModelManager.downloadPlan.value
        val speech = WhisperModelDownloads.status.value
        val locus = LocusModelManager.status.value
        val locusNpu = LocusNpuDownloads.status.value
        val queued = queue.phase in setOf(LocalModelDownloadPhase.DOWNLOADING, LocalModelDownloadPhase.VERIFYING)
        val localBytes = if (queued) queue.downloadedBytes else local.downloadedBytes
        val localTotal = if (queued) queue.totalBytes else local.totalBytes
        val bytes = (if (ModelDownloadKind.LOCAL_AI in kinds) localBytes else 0L) +
            (if (ModelDownloadKind.SPEECH in kinds) speech.downloadedBytes else 0L) +
            (if (ModelDownloadKind.LOCUS in kinds) locus.downloadedBytes else 0L) +
            (if (ModelDownloadKind.LOCUS_NPU in kinds) locusNpu.downloadedBytes else 0L)
        val total = (if (ModelDownloadKind.LOCAL_AI in kinds) localTotal else 0L) +
            (if (ModelDownloadKind.SPEECH in kinds) speech.totalBytes else 0L) +
            (if (ModelDownloadKind.LOCUS in kinds) locus.totalBytes else 0L) +
            (if (ModelDownloadKind.LOCUS_NPU in kinds) locusNpu.totalBytes else 0L)
        val verifying = ModelDownloadKind.LOCAL_AI in kinds && (local.phase == LocalModelPhase.VERIFYING || queue.phase == LocalModelDownloadPhase.VERIFYING) ||
            ModelDownloadKind.SPEECH in kinds && speech.phase == WhisperDownloadPhase.VERIFYING ||
            ModelDownloadKind.LOCUS in kinds && locus.phase == LocusDownloadPhase.VERIFYING ||
            ModelDownloadKind.LOCUS_NPU in kinds && locusNpu.phase == LocusDownloadPhase.VERIFYING
        val progress = if (total > 0L) (bytes.toDouble() / total * 1000).toInt().coerceIn(0, 1000) else 0
        val title = if (message != null) "Ripple downloads paused" else when (kinds) {
            setOf(ModelDownloadKind.LOCAL_AI) -> "Downloading Local AI models"
            setOf(ModelDownloadKind.SPEECH) -> "Downloading speech model"
            setOf(ModelDownloadKind.LOCUS) -> "Downloading LOCUS vision model"
            setOf(ModelDownloadKind.LOCUS_NPU) -> "Downloading LOCUS NPU setup"
            else -> "Downloading Ripple models"
        }
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 12603, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title).setContentText(message ?: if (verifying) "Verifying downloaded files…" else
                if (ModelDownloadKind.LOCUS_NPU in kinds) "${progress / 10}% · Continues in background · Paused NPU setup must restart"
                else "${progress / 10}% · Continues in background · Pause keeps unfinished files")
            .setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS).setOngoing(message == null)
            .apply {
                launch?.let(::setContentIntent)
                if (message == null) {
                    setProgress(1000, progress, total <= 0L || verifying)
                    val pause = PendingIntent.getForegroundService(this@ModelDownloadService, 12603,
                        Intent(this@ModelDownloadService, ModelDownloadService::class.java).setAction(PAUSE),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    addAction(Notification.Action.Builder(null, "Pause", pause).build())
                } else setAutoCancel(true)
            }.build()
    }
    private fun pause(message: String) {
        val includesNpu = ModelDownloadKind.LOCUS_NPU in ModelDownloadWork.activeKinds() ||
            ModelDownloadRequests(noBackupFilesDir).read().any { it.kind == ModelDownloadKind.LOCUS_NPU }
        val pausedMessage = if (includesNpu) "Downloads paused. Open Ripple to restart incomplete NPU setup." else message
        ModelDownloadWork.pauseAll(this)
        retire()
        runCatching { getSystemService(NotificationManager::class.java).notify(PAUSED_NOTICE, notice(pausedMessage)) }
    }
    private fun retire() {
        ModelDownloadWork.deactivate(owner)
        retiring = true
        handler.removeCallbacks(expire)
        handler.removeCallbacks(refreshNotice)
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        if (promoted) stopForeground(STOP_FOREGROUND_REMOVE)
        promoted = false
        stopSelf()
    }
    private fun stopIfIdle() { if (!retiring && ModelDownloadWork.retireIfIdle(owner)) retire() }
    override fun onDestroy() {
        handler.removeCallbacks(expire)
        handler.removeCallbacks(refreshNotice)
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        scope.cancel()
        ModelDownloadWork.serviceLost(owner)
        if (current === this) current = null
        super.onDestroy()
        if (restartRequested && ModelDownloadWork.hasWork()) {
            runCatching { ContextCompat.startForegroundService(this, Intent(this, ModelDownloadService::class.java)) }
                .onFailure { ModelDownloadWork.pauseAll(this) }
        }
    }
    companion object {
        private val owners = AtomicLong()
        @Volatile private var current: ModelDownloadService? = null
        internal fun requestIdleStop() { Handler(Looper.getMainLooper()).post { current?.stopIfIdle() } }
        internal const val CHANNEL = "ripple_model_downloads"
        internal const val NOTICE = 12603
        internal const val PAUSED_NOTICE = 12604
        internal const val PAUSE = "com.plasticbuild.ripple.PAUSE_MODEL_DOWNLOADS"
    }
}
