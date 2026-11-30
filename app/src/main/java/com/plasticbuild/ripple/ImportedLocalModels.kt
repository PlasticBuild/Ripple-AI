package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference

data class ImportedLocalModel(val id: String, val name: String, val createdAt: Long,
    val modelBytes: Long, val projectorBytes: Long, val modelSha256: String, val projectorSha256: String)
enum class LocalImportPhase { IDLE, COPYING, VALIDATING, READY, ERROR }
data class LocalImportStatus(val phase: LocalImportPhase = LocalImportPhase.IDLE,
    val copiedBytes: Long = 0, val totalBytes: Long = 0, val message: String? = null, val importedId: String? = null)

/** User-selected model imports remain separate from the verified built-in pack. */
object ImportedLocalModels {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableModels = MutableStateFlow<List<ImportedLocalModel>>(emptyList())
    private val mutableStatus = MutableStateFlow(LocalImportStatus())
    val models = mutableModels.asStateFlow()
    val status = mutableStatus.asStateFlow()
    private val mutex = Mutex()
    private var active: Job? = null
    private val signal = AtomicReference<CancellationSignal?>()
    private val stream = AtomicReference<InputStream?>()
    private fun store(context: Context) = ImportedModelStorage(File(context.applicationContext.noBackupFilesDir, "imported-local-models"))

    fun files(context: Context, id: String): LocalModelFiles? = store(context).files(id)
    /** Validated identity only; never expose runtime paths through the conversation UI. */
    internal fun identity(context: Context, id: String): ImportedLocalModel? = store(context).read(id)
    fun refresh(context: Context): Job = scope.launch { mutex.withLock {
        try { store(context).apply { cleanupInterrupted(); mutableModels.value = list() } }
        catch (failure: Exception) { mutableStatus.value = LocalImportStatus(LocalImportPhase.ERROR, message = failure.message ?: "Imported models could not be read.") }
    } }

    @Synchronized fun importModel(context: Context, name: String, modelUri: Uri, projectorUri: Uri): Job {
        active?.takeIf { it.isActive }?.let { return it }
        val app = context.applicationContext
        return scope.launch(start = CoroutineStart.UNDISPATCHED) { LocalVisionRuntime.userRequest(app) {
            yield() // Own this explicit import before asynchronous copy/validation begins.
            mutex.withLock {
            try {
                if (modelUri.scheme != "content" || projectorUri.scheme != "content") throw IOException("Choose both GGUF files using the Android file picker.")
                mutableStatus.value = LocalImportStatus(LocalImportPhase.COPYING)
                val cancellation = CancellationSignal().also { signal.set(it) }
                val coroutine = currentCoroutineContext()
                fun source(uri: Uri): LocalImportSource {
                    coroutine.ensureActive()
                    var size = -1L
                    app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null, cancellation)?.use { cursor ->
                        val column = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (column >= 0 && cursor.moveToFirst() && !cursor.isNull(column)) size = cursor.getLong(column)
                    }
                    return LocalImportSource(size) {
                        coroutine.ensureActive()
                        val descriptor = app.contentResolver.openAssetFileDescriptor(uri, "r", cancellation)
                            ?: throw IOException("The selected model file is unavailable.")
                        try { descriptor.createInputStream().also { stream.set(it) } }
                        catch (failure: Throwable) { descriptor.close(); throw failure }
                    }
                }
                val record = store(app).importModel(name, source(modelUri), source(projectorUri), progress = { phase, copied, total ->
                    mutableStatus.value = LocalImportStatus(phase, copied, total,
                        if (phase == LocalImportPhase.VALIDATING) "Checking model compatibility and on-device text/image processing…" else null)
                }) { paths -> validateNative(app, paths) }
                mutableModels.value = store(app).list()
                mutableStatus.value = LocalImportStatus(LocalImportPhase.READY, record.modelBytes + record.projectorBytes,
                    record.modelBytes + record.projectorBytes, "Model imported. Add a Local AI connection to use it.", record.id)
            } catch (_: TimeoutCancellationException) {
                mutableStatus.value = LocalImportStatus(LocalImportPhase.ERROR,
                    message = "On-device compatibility validation took too long. Existing models are unchanged; try again with other apps closed.")
            } catch (cancelled: CancellationException) {
                mutableStatus.value = LocalImportStatus(message = "Import cancelled. Existing models are unchanged.")
                throw cancelled
            } catch (failure: Exception) {
                if (!currentCoroutineContext().isActive) {
                    mutableStatus.value = LocalImportStatus(message = "Import cancelled. Existing models are unchanged.")
                    throw CancellationException("Local model import cancelled").apply { initCause(failure) }
                }
                mutableStatus.value = LocalImportStatus(LocalImportPhase.ERROR, message = LocalModelStorageRecovery.failureMessage(failure, "The model could not be imported.", importing = true))
            } catch (_: OutOfMemoryError) {
                mutableStatus.value = LocalImportStatus(LocalImportPhase.ERROR,
                    message = "Not enough memory to validate this model. Existing models are unchanged; close other apps and retry.")
            } finally {
                signal.getAndSet(null)?.cancel()
                runCatching { stream.getAndSet(null)?.close() }
                LocalVisionRuntime.releaseIfIdle()
            }
        } } }.also { active = it }
    }

    @Synchronized fun cancel() {
        active?.cancel()
        signal.get()?.cancel()
        // Some document providers block inside read; close away from the UI thread.
        val input = stream.getAndSet(null)
        if (input != null) scope.launch { runCatching { input.close() } }
    }
    fun delete(context: Context, id: String): Job = scope.launch { mutex.withLock {
        try {
            val storage = store(context)
            val files = storage.files(id)
            if (files != null) LocalVisionRuntime.withModelReleased(files.modelPath, files.projectorPath) { storage.delete(id) }
            else storage.delete(id)
            mutableModels.value = storage.list()
            mutableStatus.value = LocalImportStatus(message = "Model removed. Saved conversations are kept.")
        } catch (failure: Exception) { mutableStatus.value = LocalImportStatus(LocalImportPhase.ERROR, message = failure.message ?: "Could not remove this model.") }
    } }

    private suspend fun validateNative(context: Context, paths: LocalModelFiles) = withTimeout(180_000) {
        LocalVisionRuntime.initialize(context)
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val image = try {
            Canvas(bitmap).apply { drawColor(Color.WHITE); drawRect(16f, 16f, 80f, 80f, Paint().apply { color = Color.RED }) }
            ByteArrayOutputStream().use { bytes ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)) throw IOException("Could not prepare the local compatibility check.")
                bytes.toByteArray()
            }
        } finally { bitmap.recycle() }
        // These tiny synthetic checks force both the model and projector to load.
        // They test runtime compatibility, not the accuracy of user-provided weights.
        ChatHistoryOptimizer.foregroundRequest {
            LocalVisionRuntime.generate(paths.modelPath, paths.projectorPath, "Answer briefly.",
                listOf(LocalVisionMessage("user", "Say hello.")), maxOutputTokens = 16) { }
            currentCoroutineContext().ensureActive()
            LocalVisionRuntime.generate(paths.modelPath, paths.projectorPath, "Answer briefly.",
                listOf(LocalVisionMessage("user", "Name the color of the square.", listOf(image))), maxOutputTokens = 16) { }
        }
    }
}
