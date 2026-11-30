package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class DiagnosticStatus(val enabled: Boolean = false, val recording: Boolean = false,
    val privateBlocked: Boolean = false, val events: Int = 0, val storageUnavailable: Boolean = false)

/** Opt-in, app-owned journal. No raw string or Throwable can enter an event. */
internal object DebugDiagnostics {
    private const val ENABLED = "debug_diagnostics_enabled"
    private const val RECORDING = "debug_diagnostics_recording"
    private val lock = Any()
    private val diskLock = Any()
    private val exportMutex = Mutex()
    private val executor by lazy { Executors.newSingleThreadExecutor { action -> Thread(action, "ripple-diagnostics").apply { isDaemon = true } } }
    private val journal = DiagnosticJournal()
    private val mutableStatus = MutableStateFlow(DiagnosticStatus())
    val status = mutableStatus.asStateFlow()
    private var app: Context? = null
    private var startedAt = 0L
    private var epoch = 0L
    private var exportRevision = 0L
    private var dirty = 0L
    private var pending = false
    private var wipeRequested = false
    private var privateOwners = 0
    private var storageUnavailable = false
    @Volatile private var sharedUri: android.net.Uri? = null
    @Volatile private var currentExport: Export? = null
    @Volatile private var initialized = false
    @Volatile private var recordingAllowed = false

    internal class Preview internal constructor(internal val epoch: Long, val text: String)
    internal class Export internal constructor(internal val epoch: Long, internal val revision: Long, internal val file: File)
    internal class LocalTicket internal constructor(internal val epoch: Long, internal val started: Long,
        internal val sequence: Int) { internal val firstAnswerDelta = AtomicBoolean(false) }
    internal class PrivateLease internal constructor() : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() { if (closed.compareAndSet(false, true)) endPrivate() }
    }
    private inline fun quiet(block: () -> Unit) {
        try { block() } catch (_: Exception) {} catch (_: OutOfMemoryError) {}
    }
    fun initialize(context: Context) = quiet { synchronized(lock) { initializeLocked(context) } }
    private fun initializeLocked(context: Context) {
        if (app != null) return
        app = context.applicationContext
        startedAt = SystemClock.elapsedRealtime()
        val prefs = app!!.getSharedPreferences("circle_custom", 0)
        val enabled = runCatching { prefs.getBoolean(ENABLED, false) }.getOrDefault(false)
        val recording = enabled && runCatching { prefs.getBoolean(RECORDING, false) }.getOrDefault(false)
        journal.configure(enabled, recording)
        journal.setPrivateBlocked(privateOwners > 0)
        initialized = true
        recordingAllowed = enabled && recording && privateOwners == 0
        // The default-off activation path never opens diagnostic files or queues disk work.
        if (!enabled) return
        // A previous export is never silently re-shared after restart.
        synchronized(diskLock) { deleteShare(app!!) }
        if (enabled && privateOwners == 0) synchronized(diskLock) {
            val file = store(app!!)
            if (file.baseFile.exists()) {
                val restored = runCatching { file.openRead().use { input ->
                    val bytes = ByteArray(DiagnosticJournal.MAX_STORED_BYTES + 1)
                    var count = 0
                    while (count < bytes.size) { val read = input.read(bytes, count, bytes.size - count); if (read < 0) break; count += read }
                    journal.restore(bytes.copyOf(count))
                } }.getOrDefault(false)
                if (!restored) { journal.clear(); file.delete() }
            }
        }
        journal.nextSession()
        appendLocked(DiagnosticEvent.SESSION_START)
        changedLocked()
    }
    fun setEnabled(context: Context, enabled: Boolean) = quiet { synchronized(lock) {
        initializeLocked(context); epoch++
        journal.configure(enabled, enabled)
        if (!enabled) wipeRequested = true
        app!!.getSharedPreferences("circle_custom", 0).edit().putBoolean(ENABLED, enabled).putBoolean(RECORDING, enabled).apply()
        if (enabled) appendLocked(DiagnosticEvent.SESSION_START)
        changedLocked()
    } }
    fun setRecording(context: Context, recording: Boolean) = quiet { synchronized(lock) {
        initializeLocked(context)
        if (!journal.enabled) return@synchronized
        epoch++
        if (recording) { journal.start(); appendLocked(DiagnosticEvent.SESSION_START) }
        else { appendLocked(DiagnosticEvent.SESSION_STOP); journal.stop() }
        app!!.getSharedPreferences("circle_custom", 0).edit().putBoolean(RECORDING, recording).apply()
        changedLocked()
    } }
    fun clear(context: Context) = quiet { synchronized(lock) {
        initializeLocked(context); epoch++; journal.clear(); wipeRequested = true; changedLocked()
    } }
    fun record(context: Context, event: DiagnosticEvent) {
        if (initialized && !recordingAllowed) return
        quiet { synchronized(lock) { initializeLocked(context); if (appendLocked(event)) changedLocked() } }
    }
    /** A request must carry an explicit non-Ghost owner; absence is not public consent. */
    fun beginLocal(context: Context?, publicRequest: Boolean): LocalTicket? {
        if (context == null || !publicRequest || initialized && !recordingAllowed) return null
        var ticket: LocalTicket? = null
        quiet { synchronized(lock) {
            initializeLocked(context)
            if (appendLocked(DiagnosticEvent.INFERENCE_START)) { ticket = LocalTicket(epoch, SystemClock.elapsedRealtime(), journal.lastSequence); changedLocked() }
        } }
        return ticket
    }
    fun dispatch(ticket: LocalTicket?, model: RustInferenceWorkerProfile, backend: RustInferenceWorkerBackend,
        requestedOutputTokens: Int? = null) = quiet { synchronized(lock) {
        if (ticket == null || ticket.epoch != epoch) return@synchronized
        val safeModel = when (model) {
            RustInferenceWorkerProfile.FAST -> DiagnosticModel.FAST
            RustInferenceWorkerProfile.BALANCED -> DiagnosticModel.BALANCED
            RustInferenceWorkerProfile.QUALITY -> DiagnosticModel.QUALITY
            RustInferenceWorkerProfile.HIGH_QUALITY -> DiagnosticModel.HIGH_QUALITY
            RustInferenceWorkerProfile.MAX_QUALITY -> DiagnosticModel.MAX_QUALITY
            RustInferenceWorkerProfile.QWEN35_TEXT -> DiagnosticModel.QWEN35_TEXT
            else -> DiagnosticModel.OPTIONAL_TEXT
        }
        val safeBackend = when (backend) {
            RustInferenceWorkerBackend.CPU -> DiagnosticBackend.CPU
            RustInferenceWorkerBackend.AUTOMATIC -> DiagnosticBackend.AUTOMATIC
            RustInferenceWorkerBackend.VULKAN -> DiagnosticBackend.VULKAN
            RustInferenceWorkerBackend.QUALCOMM_NPU -> DiagnosticBackend.QUALCOMM_NPU
            RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON -> DiagnosticBackend.LLAMA_CPP_HEXAGON
        }
        // Out-of-range values are recorded as absent rather than failing diagnostics.
        val safeRequested = requestedOutputTokens?.takeIf { it in 1..DiagnosticJournal.MAX_REQUESTED_OUTPUT_TOKENS }
        if (appendLocked(DiagnosticEvent.INFERENCE_DISPATCH, model = safeModel, backend = safeBackend,
            duration = elapsed(ticket), inferenceSequence = ticket.sequence, requestedOutputTokens = safeRequested)) changedLocked()
    } }
    fun observe(ticket: LocalTicket?, observation: RustInferenceWorkerObservation) = quiet { synchronized(lock) {
        if (ticket == null || ticket.epoch != epoch) return@synchronized
        val event = when (observation.stage) {
            RustInferenceWorkerStage.LOAD_START -> DiagnosticEvent.INFERENCE_LOAD_START
            RustInferenceWorkerStage.LOAD_END -> DiagnosticEvent.INFERENCE_LOAD_END
            RustInferenceWorkerStage.GENERATE_START -> DiagnosticEvent.INFERENCE_GENERATE_START
        }
        val backend = when (observation.loadedBackend) {
            RustInferenceLoadedBackend.UNKNOWN -> DiagnosticLoadedBackend.NONE
            RustInferenceLoadedBackend.CPU -> DiagnosticLoadedBackend.CPU
            RustInferenceLoadedBackend.VULKAN -> DiagnosticLoadedBackend.VULKAN
            RustInferenceLoadedBackend.QUALCOMM_NPU -> DiagnosticLoadedBackend.QUALCOMM_NPU
            RustInferenceLoadedBackend.LLAMA_CPP_HEXAGON -> DiagnosticLoadedBackend.LLAMA_CPP_HEXAGON
        }
        if (appendLocked(event, duration = observation.durationMs, inferenceSequence = ticket.sequence,
            loadedBackend = backend)) changedLocked()
    } }
    fun firstAnswerDelta(ticket: LocalTicket?) {
        if (ticket?.firstAnswerDelta?.compareAndSet(false, true) != true) return
        quiet { synchronized(lock) {
            if (ticket.epoch == epoch && appendLocked(DiagnosticEvent.INFERENCE_FIRST_ANSWER_DELTA,
                duration = elapsed(ticket), inferenceSequence = ticket.sequence)) changedLocked()
        } }
    }
    private fun elapsed(ticket: LocalTicket) =
        (SystemClock.elapsedRealtime() - ticket.started).coerceIn(0, DiagnosticJournal.MAX_ELAPSED_MS)
    fun finish(ticket: LocalTicket?, outcome: DiagnosticOutcome, promptTokens: Int? = null,
        outputTokens: Int? = null, completion: AssistantCompletionReason? = null) = quiet { synchronized(lock) {
        if (ticket == null || ticket.epoch != epoch) return@synchronized
        if (appendLocked(DiagnosticEvent.INFERENCE_END, outcome = outcome, duration = elapsed(ticket),
            inferenceSequence = ticket.sequence, promptTokens = promptTokens, outputTokens = outputTokens)) {
            if (outcome == DiagnosticOutcome.SUCCESS && completion != null) {
                val event = when (completion) {
                    AssistantCompletionReason.COMPLETED -> DiagnosticEvent.INFERENCE_FINISH_COMPLETED
                    AssistantCompletionReason.OUTPUT_LIMIT -> DiagnosticEvent.INFERENCE_FINISH_OUTPUT_LIMIT
                    AssistantCompletionReason.UNKNOWN -> DiagnosticEvent.INFERENCE_FINISH_UNKNOWN
                }
                appendLocked(event, inferenceSequence = ticket.sequence)
            }
            changedLocked()
        }
    } }
    fun beginPrivate(context: Context): PrivateLease {
        quiet { synchronized(lock) {
            privateOwners++; epoch++; initializeLocked(context); journal.setPrivateBlocked(true)
            if (journal.enabled) wipeRequested = true
            changedLocked()
        } }
        return PrivateLease()
    }
    private fun endPrivate() = quiet { synchronized(lock) {
        val wasBlocked = privateOwners > 0
        privateOwners = (privateOwners - 1).coerceAtLeast(0)
        if (wasBlocked && privateOwners == 0) epoch++
        journal.setPrivateBlocked(privateOwners > 0); changedLocked()
    } }
    fun preview(context: Context, description: String): Preview? = synchronized(lock) {
        initializeLocked(context)
        val abi = when {
            Build.SUPPORTED_ABIS.contains("arm64-v8a") -> DiagnosticAbi.ARM64
            Build.SUPPORTED_ABIS.contains("x86_64") -> DiagnosticAbi.X86_64
            else -> DiagnosticAbi.OTHER
        }
        journal.report(DiagnosticEnvironment(BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT, abi, BuildConfig.DEBUG), description)
            ?.let { Preview(epoch, it) }
    }
    /** Writes exactly the displayed snapshot, then opens Android's chooser. It never uploads. */
    suspend fun share(context: Context, preview: Preview): Boolean {
        val export = prepareExport(context, preview) ?: return false
        return withContext(Dispatchers.Main.immediate) { synchronized(lock) {
            if (!exportCurrentLocked(export)) { export.file.delete(); return@synchronized false }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", export.file)
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = android.content.ClipData.newRawUri("Ripple diagnostic report", uri)
            sharedUri = uri
            context.startActivity(Intent.createChooser(intent, "Share diagnostic report").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } }
    }
    /** Distinct one-use path prevents a previous chooser or open descriptor observing a later report. */
    internal suspend fun prepareExport(context: Context, preview: Preview): Export? = exportMutex.withLock {
        val revision = synchronized(lock) {
            if (!journal.enabled || journal.blocked || preview.epoch != epoch) null else ++exportRevision
        } ?: return@withLock null
        val export = withContext(Dispatchers.IO) { synchronized(diskLock) {
            deleteShare(context.applicationContext)
            val target = File(context.cacheDir, "diagnostics/report-${java.util.UUID.randomUUID()}.txt")
            target.parentFile!!.mkdirs(); target.writeBytes(preview.text.toByteArray(Charsets.UTF_8))
            Export(preview.epoch, revision, target).also { currentExport = it }
        } }
        synchronized(lock) {
            if (exportCurrentLocked(export)) export else { export.file.delete(); null }
        }
    }
    private fun exportCurrentLocked(export: Export) = journal.enabled && !journal.blocked &&
        export.epoch == epoch && export.revision == exportRevision
    internal fun isCurrentExport(export: Export): Boolean = synchronized(lock) { exportCurrentLocked(export) }
    private fun appendLocked(event: DiagnosticEvent, outcome: DiagnosticOutcome = DiagnosticOutcome.NONE,
        model: DiagnosticModel = DiagnosticModel.NONE, backend: DiagnosticBackend = DiagnosticBackend.NONE,
        duration: Long? = null, inferenceSequence: Int? = null,
        loadedBackend: DiagnosticLoadedBackend = DiagnosticLoadedBackend.NONE,
        promptTokens: Int? = null, outputTokens: Int? = null, requestedOutputTokens: Int? = null) = journal.append(event,
            (SystemClock.elapsedRealtime() - startedAt).coerceIn(0, DiagnosticJournal.MAX_ELAPSED_MS),
            outcome, model, backend, duration, DiagnosticPrivacy.PUBLIC, inferenceSequence, loadedBackend, promptTokens, outputTokens,
            requestedOutputTokens)
    private fun changedLocked() {
        recordingAllowed = journal.enabled && journal.recording && !journal.blocked
        mutableStatus.value = DiagnosticStatus(journal.enabled, journal.recording, journal.blocked, journal.size, storageUnavailable)
        dirty++
        if (!journal.enabled && !wipeRequested && !pending) return
        if (!pending && app != null) { pending = true; executor.execute(::flushOne) }
    }
    private fun flushOne() {
        val snapshot = synchronized(lock) {
            val context = app!!
            val wipe = wipeRequested; wipeRequested = false
            Flush(dirty, epoch, if (journal.enabled && !journal.blocked && journal.size > 0) journal.encode() else null, context, wipe)
        }
        var failed = false
        synchronized(diskLock) {
            val bytes = snapshot.bytes; val context = snapshot.context
            try {
                val atomic = store(context)
                if (snapshot.wipe) { atomic.delete(); deleteShare(context, snapshot.epoch - 1) }
                if (bytes == null) { atomic.delete(); deleteShare(context, snapshot.epoch - 1) }
                else {
                    atomic.baseFile.parentFile!!.mkdirs()
                    val stream = atomic.startWrite()
                    try { stream.write(bytes); atomic.finishWrite(stream) }
                    catch (failure: Exception) { atomic.failWrite(stream); throw failure }
                }
            } catch (_: Exception) { failed = true }
        }
        val stale = synchronized(lock) { snapshot.epoch != epoch || !journal.enabled || journal.blocked }
        if (stale) synchronized(diskLock) { quiet { store(snapshot.context).delete(); deleteShare(snapshot.context, snapshot.epoch) } }
        synchronized(lock) {
            storageUnavailable = failed
            pending = false
            mutableStatus.value = DiagnosticStatus(journal.enabled, journal.recording, journal.blocked, journal.size, failed)
            if (dirty != snapshot.version) { pending = true; executor.execute(::flushOne) }
        }
    }
    private data class Flush(val version: Long, val epoch: Long, val bytes: ByteArray?, val context: Context, val wipe: Boolean)
    private fun store(context: Context) = AtomicFile(File(context.noBackupFilesDir, "diagnostics/events-v1.bin"))
    private fun deleteShare(context: Context, throughEpoch: Long? = null) {
        // A delayed journal flush owns only reports from its retired epoch, never a later preview.
        if (throughEpoch != null && currentExport?.let { it.epoch > throughEpoch } == true) return
        sharedUri?.let { context.revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; sharedUri = null
        File(context.cacheDir, "diagnostics").listFiles()?.forEach { file ->
            if (file.name == "report.txt" || file.name.matches(Regex("report-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.txt")))
                check(!file.exists() || file.delete())
        }
        currentExport = null
    }
    internal fun retireExportsThrough(context: Context, retiredEpoch: Long) = synchronized(diskLock) { deleteShare(context, retiredEpoch) }
    /** Test-only barrier; never used by an activation or inference path. */
    internal fun awaitDiskForTest() {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        do {
            executor.submit {}.get((end - System.nanoTime()).coerceAtLeast(1), TimeUnit.NANOSECONDS)
        } while (synchronized(lock) { pending })
    }
    internal fun resetMemoryForTest() {
        awaitDiskForTest()
        synchronized(lock) {
            app = null; startedAt = 0; epoch++; journal.configure(false, false)
            journal.setPrivateBlocked(false); privateOwners = 0; storageUnavailable = false
            initialized = false; recordingAllowed = false
            mutableStatus.value = DiagnosticStatus()
        }
    }
}


/** Ephemeral fixed-public QA timing only. Never a journal, request authority or release-side observer. */
internal object QaLocalAnswerLatency {
    enum class Stage { SEND, LOAD_START, LOAD_END, GENERATE_START, SERVICE_FIRST_ANSWER,
        CLIENT_FIRST_ANSWER, GUARDED_FIRST_UPDATE, COMPOSE_DISPLAY_WITNESS, CONVERSATION_TERMINAL }
    private val ids = java.util.concurrent.atomic.AtomicLong()
    private val active = java.util.concurrent.atomic.AtomicReference<Capture?>()
    internal class Capture internal constructor(val token: Long) : AutoCloseable {
        private val times = java.util.EnumMap<Stage, Long>(Stage::class.java)
        private var claimed = false
        @Volatile var workerPid: Int = 0
            private set
        @Synchronized internal fun claim(): Long = if (claimed) 0L else { claimed = true; token }
        @Synchronized internal fun mark(stage: Stage, nanos: Long) {
            if (nanos > 0 && !times.containsKey(stage)) times[stage] = nanos
        }
        @Synchronized internal fun worker(pid: Int, loadStart: Long, loadEnd: Long,
            generateStart: Long, callback: Long, receipt: Long) {
            if (workerPid != 0 || pid <= 0 || loadStart <= 0 || loadStart > loadEnd ||
                loadEnd > generateStart || generateStart > callback || callback > receipt) return
            workerPid = pid
            mark(Stage.LOAD_START, loadStart); mark(Stage.LOAD_END, loadEnd)
            mark(Stage.GENERATE_START, generateStart); mark(Stage.SERVICE_FIRST_ANSWER, callback)
            mark(Stage.CLIENT_FIRST_ANSWER, receipt)
        }
        @Synchronized fun snapshot(): Map<Stage, Long> = times.toMap()
        override fun close() { active.compareAndSet(this, null) }
    }
    fun attach(context: Context): Capture {
        check(BuildConfig.DEBUG && context.packageName == "com.plasticbuild.ripple.qa59")
        val capture = Capture(ids.incrementAndGet().also { check(it > 0) })
        check(active.compareAndSet(null, capture)) { "A QA answer latency capture is already attached" }
        return capture
    }
    fun token(): Long = if (BuildConfig.DEBUG) active.get()?.token ?: 0L else 0L
    fun claimClient(): Long = if (BuildConfig.DEBUG) active.get()?.claim() ?: 0L else 0L
    fun mark(token: Long, stage: Stage, nanos: Long = SystemClock.elapsedRealtimeNanos()) {
        if (!BuildConfig.DEBUG || token == 0L) return
        active.get()?.takeIf { it.token == token }?.mark(stage, nanos)
    }
    fun worker(token: Long, pid: Int, loadStart: Long, loadEnd: Long,
        generateStart: Long, callback: Long, receipt: Long) {
        if (!BuildConfig.DEBUG || token == 0L) return
        active.get()?.takeIf { it.token == token }?.worker(pid, loadStart, loadEnd, generateStart, callback, receipt)
    }
}
