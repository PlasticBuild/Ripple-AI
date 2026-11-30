package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicReference

internal enum class WhisperDownloadPhase { IDLE, DOWNLOADING, VERIFYING, READY, PAUSED, REMOVING, ERROR }
internal data class WhisperDownloadStatus(
    val profileId: String? = null,
    val phase: WhisperDownloadPhase = WhisperDownloadPhase.IDLE,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val message: String? = null,
) {
    val busy: Boolean get() = phase in setOf(WhisperDownloadPhase.DOWNLOADING, WhisperDownloadPhase.VERIFYING, WhisperDownloadPhase.REMOVING)
    val progress: Float get() = if (totalBytes > 0L) (downloadedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f) else 0f
}
internal data class WhisperModelAvailability(val profile: WhisperModelProfile, val ready: Boolean, val downloadedBytes: Long, val hasPrivateFiles: Boolean)

/** Explicit foreground downloads. Resumable storage is shared; local-AI state and inference are not. */
internal object WhisperModelDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val connection = AtomicReference<HttpURLConnection?>()
    private val updates = MutableStateFlow(WhisperDownloadStatus())
    val status = updates.asStateFlow()
    private var active: Job? = null
    private var activeProfile: String? = null
    private var generation = 0L
    @Volatile private var downloadFixture: Pair<String, LocalModelStorage>? = null
    /** Bounded emulator transport fixture; never persisted or available in release builds. */
    @Synchronized internal fun configureDownloadFixture(profileId: String?, storage: LocalModelStorage?) {
        check(com.plasticbuild.ripple.BuildConfig.DEBUG)
        check(active?.isActive != true) { "Pause and join downloads before changing a fixture" }
        require((profileId == null) == (storage == null))
        profileId?.let { require(WhisperModelCatalog.profile(it)?.bundled == false) }
        downloadFixture = if (profileId == null) null else profileId to storage!!
    }
    private fun fixture(profile: WhisperModelProfile) = downloadFixture?.takeIf { it.first == profile.id }?.second
    private fun store(context: Context, profile: WhisperModelProfile) = fixture(profile) ?: WhisperModel.storage(context, profile)
    private fun transferBytes(profile: WhisperModelProfile) = fixture(profile)?.totalBytes ?: profile.bytes

    fun inventory(context: Context): List<WhisperModelAvailability> = WhisperModelCatalog.profiles.map { profile ->
        if (profile.bundled) WhisperModelAvailability(profile, true,
            WhisperModel.bundledFile(context).takeIf { it.isFile }?.length()?.coerceAtMost(profile.bytes) ?: 0L,
            WhisperModel.bundledFile(context).exists())
        else {
            val store = store(context, profile)
            val target = store.path(profile.fileSpec())
            val files = listOf(target, File(target.path + ".part"), File(target.parentFile, "installed.txt"),
                File(target.parentFile, "installed.txt.new"), File(target.parentFile, "installed.txt.bak"))
            WhisperModelAvailability(profile, store.installed(), store.downloaded(), files.any(File::exists))
        }
    }

    @Synchronized fun download(context: Context, profileId: String): Job {
        ModelDownloadWork.checkRestoringRequest(context)
        val profile = WhisperModelCatalog.profile(profileId) ?: throw IllegalArgumentException("Unknown speech model")
        require(!profile.bundled) { "This speech model is already included" }
        active?.takeIf { it.isActive }?.let {
            if (activeProfile == profileId) return it
            throw IOException("Pause the current speech model download first.")
        }
        val app = context.applicationContext
        val background = ModelDownloadWork.begin(app, ModelDownloadKind.SPEECH, profile.id, persistent = fixture(profile) == null)
        val previous = active
        val ticket = ++generation
        val store = store(app, profile)
        val totalBytes = transferBytes(profile)
        updates.value = WhisperDownloadStatus(profile.id, WhisperDownloadPhase.DOWNLOADING, store.downloaded(), totalBytes)
        return scope.launch(start = CoroutineStart.LAZY) {
            try {
                background.awaitReady()
                previous?.join()
                mutex.withLock {
                    currentCoroutineContext().ensureActive()
                    store.install(onConnection = { live ->
                        synchronized(this@WhisperModelDownloads) { if (ticket == generation) connection.set(live) }
                    }, progress = { phase, bytes ->
                        publish(ticket, WhisperDownloadStatus(profile.id,
                            if (phase == LocalModelPhase.VERIFYING) WhisperDownloadPhase.VERIFYING else WhisperDownloadPhase.DOWNLOADING,
                            bytes, totalBytes))
                    })
                }
                publish(ticket, WhisperDownloadStatus(profile.id, WhisperDownloadPhase.READY, totalBytes, totalBytes,
                    "Downloaded and verified. Select this model to use it."))
            } catch (cancelled: CancellationException) {
                publish(ticket, WhisperDownloadStatus(profile.id, WhisperDownloadPhase.PAUSED, store.downloaded(), totalBytes,
                    "Download paused. Resume when you are ready."))
                throw cancelled
            } catch (failure: Exception) {
                if (!currentCoroutineContext().isActive) {
                    publish(ticket, WhisperDownloadStatus(profile.id, WhisperDownloadPhase.PAUSED, store.downloaded(), totalBytes,
                        "Download paused. Resume when you are ready."))
                    throw CancellationException("Speech model download paused").apply { initCause(failure) }
                }
                publish(ticket, WhisperDownloadStatus(profile.id, WhisperDownloadPhase.ERROR, store.downloaded(), totalBytes,
                    "The speech model could not download or verify. Check your connection and free storage, then resume."))
            } finally { finish(ticket) }
        }.also {
            active = it; activeProfile = profile.id
            background.bind(it) { connection.getAndSet(null)?.let { live -> runCatching { live.disconnect() } } }
            it.start()
        }
    }

    @Synchronized fun pause() {
        ModelDownloadWork.revoke(ModelDownloadKind.SPEECH)
        active?.cancel()
        connection.getAndSet(null)?.let { runCatching { it.disconnect() } }
        val prior = updates.value
        if (prior.busy && prior.phase != WhisperDownloadPhase.REMOVING)
            updates.value = prior.copy(phase = WhisperDownloadPhase.PAUSED, message = "Download paused. Resume when you are ready.")
    }

    /** Cancel deletes partial bytes; Delete also removes a verified optional model. */
    @Synchronized fun remove(context: Context, profileId: String): Job {
        val profile = WhisperModelCatalog.profile(profileId) ?: throw IllegalArgumentException("Unknown speech model")
        if (active?.isActive == true && activeProfile != profileId)
            throw IOException("Pause the current speech model download before removing another model.")
        ModelDownloadWork.revoke(ModelDownloadKind.SPEECH, context)
        pause()
        val previous = active
        val ticket = ++generation
        val app = context.applicationContext
        updates.value = WhisperDownloadStatus(profile.id, WhisperDownloadPhase.REMOVING, totalBytes = profile.bytes)
        return scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                mutex.withLock { currentCoroutineContext().ensureActive(); WhisperModel.deleteFiles(app, profile) }
                publish(ticket, WhisperDownloadStatus(profile.id, message = if (profile.bundled)
                    "Prepared copy removed. The included English model remains available."
                    else "Private model files removed. A deleted selected model returns to Tiny English."))
            } catch (cancelled: CancellationException) {
                publish(ticket, WhisperDownloadStatus(profile.id, message = "File removal stopped. You can try again."))
                throw cancelled
            }
            catch (_: Exception) {
                publish(ticket, WhisperDownloadStatus(profile.id, WhisperDownloadPhase.ERROR, totalBytes = profile.bytes,
                    message = "The private speech model files could not be removed. Try again."))
            } finally { finish(ticket) }
        }.also { active = it; activeProfile = profile.id; it.start() }
    }

    @Synchronized private fun publish(ticket: Long, value: WhisperDownloadStatus) { if (ticket == generation) updates.value = value }
    @Synchronized private fun finish(ticket: Long) {
        if (ticket == generation) { connection.getAndSet(null)?.let { runCatching { it.disconnect() } }; active = null; activeProfile = null }
    }
}
