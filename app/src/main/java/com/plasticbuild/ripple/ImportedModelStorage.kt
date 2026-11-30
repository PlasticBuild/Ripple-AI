package com.plasticbuild.ripple

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

internal data class LocalImportSource(val size: Long = -1L, val open: () -> InputStream)

/** A new immutable directory per import; nothing overwrites an existing pack. */
internal class ImportedModelStorage(
    private val root: File,
    private val usableSpace: () -> Long = { root.usableSpace },
    private val inspect: (File, File, () -> Unit) -> Unit = { model, projector, cancel ->
        ImportedGguf.validatePair(ImportedGguf.inspect(model, ImportedGguf.MAX_MODEL_BYTES, cancel),
            ImportedGguf.inspect(projector, ImportedGguf.MAX_PROJECTOR_BYTES, cancel))
    },
    private val commit: (File, File) -> Boolean = { stage, destination -> stage.renameTo(destination) },
) {
    companion object {
        const val PROFILE = "qwen35-0.8b-v1"
        private const val RESERVE = 64L * 1024 * 1024
        private val IDS = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val OWNED = listOf("model.gguf", "projector.gguf", "manifest.json", "manifest.json.pending")
        fun validId(id: String) = IDS.matches(id)
    }
    private fun directory(id: String): File? {
        if (!validId(id)) return null
        return File(root, id).takeIf { it.canonicalFile.parentFile == root.canonicalFile }
    }
    fun list(): List<ImportedLocalModel> = (root.listFiles() ?: emptyArray()).asSequence()
        .filter { it.isDirectory && validId(it.name) }.mapNotNull { read(it.name) }
        .sortedByDescending { it.createdAt }.toList()

    fun read(id: String): ImportedLocalModel? { return try {
        val dir = directory(id) ?: return null
        val marker = File(dir, "manifest.json")
        if (!marker.isFile || marker.length() !in 1..8192) return null
        val json = JSONObject(marker.readText(Charsets.UTF_8))
        if (json.getInt("version") != 1 || json.getString("profile") != PROFILE || !json.getBoolean("nativeValidated") || json.getString("id") != id) return null
        val record = ImportedLocalModel(id, json.getString("name"), json.getLong("createdAt"), json.getLong("modelBytes"),
            json.getLong("projectorBytes"), json.getString("modelSha256"), json.getString("projectorSha256"))
        if (record.name.isBlank() || record.name.length > 80 || record.name.any { it.isISOControl() } || record.createdAt <= 0 ||
            !record.modelSha256.matches(Regex("[a-f0-9]{64}")) || !record.projectorSha256.matches(Regex("[a-f0-9]{64}")) ||
            record.modelBytes !in 1..ImportedGguf.MAX_MODEL_BYTES || record.projectorBytes !in 1..ImportedGguf.MAX_PROJECTOR_BYTES) return null
        val model = File(dir, "model.gguf"); val projector = File(dir, "projector.gguf")
        if (!model.isFile || !projector.isFile || model.length() != record.modelBytes || projector.length() != record.projectorBytes ||
            model.canonicalFile.parentFile != dir.canonicalFile || projector.canonicalFile.parentFile != dir.canonicalFile) return null
        record
    } catch (_: Exception) { null } }

    fun files(id: String): LocalModelFiles? {
        val record = read(id) ?: return null
        val dir = directory(record.id) ?: return null
        return LocalModelFiles(File(dir, "model.gguf").absolutePath, File(dir, "projector.gguf").absolutePath)
    }

    suspend fun importModel(
        name: String, model: LocalImportSource, projector: LocalImportSource,
        progress: (LocalImportPhase, Long, Long) -> Unit,
        probe: suspend (LocalModelFiles) -> Unit,
    ): ImportedLocalModel {
        val label = name.trim()
        if (label.isBlank() || label.length > 80 || label.any { it.isISOControl() }) throw IOException("Choose a model name from 1 to 80 characters.")
        if (model.size > ImportedGguf.MAX_MODEL_BYTES || projector.size > ImportedGguf.MAX_PROJECTOR_BYTES) throw IOException("Choose a model up to 2 GB and a vision projector up to 512 MB.")
        if (!root.isDirectory && !root.mkdirs()) throw IOException("Could not create private model storage.")
        val total = if (model.size >= 0L && projector.size >= 0L) model.size + projector.size else 0L
        requireSpace(total)
        val id = UUID.randomUUID().toString()
        val stage = File(root, ".pending-$id")
        val destination = directory(id) ?: throw IOException("Invalid model storage path.")
        if (destination.exists() || !stage.mkdir()) throw IOException("Could not begin a private model import.")
        var committed = false
        try {
            var copied = 0L
            suspend fun copy(source: LocalImportSource, file: File, limit: Long): Pair<Long, String> {
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L; var lastUpdate = 0L
                source.open().use { input -> FileOutputStream(file).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        if (written > limit - count) throw IOException("The selected model file exceeds its size limit.")
                        requireSpace(count.toLong())
                        output.write(buffer, 0, count); digest.update(buffer, 0, count); written += count; copied += count
                        val now = System.nanoTime()
                        if (now - lastUpdate >= 150_000_000L) { progress(LocalImportPhase.COPYING, copied, total); lastUpdate = now }
                    }
                    output.fd.sync()
                } }
                currentCoroutineContext().ensureActive()
                if (written == 0L || (source.size >= 0 && written != source.size)) throw IOException("A selected model file was empty or changed during import.")
                return written to ImportedGguf.hex(digest.digest())
            }
            progress(LocalImportPhase.COPYING, 0, total)
            val modelPath = File(stage, "model.gguf"); val projectorPath = File(stage, "projector.gguf")
            val modelResult = copy(model, modelPath, ImportedGguf.MAX_MODEL_BYTES)
            val projectorResult = copy(projector, projectorPath, ImportedGguf.MAX_PROJECTOR_BYTES)
            progress(LocalImportPhase.VALIDATING, copied, if (total > 0) total else copied)
            val coroutine = currentCoroutineContext()
            inspect(modelPath, projectorPath) { coroutine.ensureActive() }
            coroutine.ensureActive()
            probe(LocalModelFiles(modelPath.absolutePath, projectorPath.absolutePath))
            coroutine.ensureActive()
            val record = ImportedLocalModel(id, label, System.currentTimeMillis(), modelResult.first,
                projectorResult.first, modelResult.second, projectorResult.second)
            val json = JSONObject().put("version", 1).put("profile", PROFILE).put("nativeValidated", true)
                .put("id", id).put("name", label).put("createdAt", record.createdAt).put("modelBytes", record.modelBytes)
                .put("projectorBytes", record.projectorBytes).put("modelSha256", record.modelSha256).put("projectorSha256", record.projectorSha256)
            val pending = File(stage, "manifest.json.pending")
            FileOutputStream(pending).use { output -> output.write(json.toString().toByteArray(Charsets.UTF_8)); output.fd.sync() }
            if (!pending.renameTo(File(stage, "manifest.json"))) throw IOException("Could not finish the model import record.")
            // A transient directory lock may reject an otherwise valid atomic move.
            // Retry only that move; never overwrite a destination or copy a partial pack.
            for (attempt in 0 until 3) {
                coroutine.ensureActive()
                if (!stage.isDirectory || destination.exists()) throw IOException("Could not commit the model import.")
                if (commit(stage, destination)) { committed = true; break }
                coroutine.ensureActive()
                if (!stage.isDirectory || destination.exists()) throw IOException("Could not commit the model import.")
                if (attempt < 2) delay(if (attempt == 0) 20L else 60L)
            }
            if (!committed) throw IOException("Could not commit the model import.")
            return read(id) ?: throw IOException("The imported model could not be reopened.")
        } finally {
            // Cancellation before the atomic directory switch cannot advertise a partial pack.
            if (!committed) cleanup(stage)
        }
    }

    fun delete(id: String) {
        val dir = directory(id) ?: throw IOException("Invalid model identifier.")
        if (!dir.exists()) return
        // Hide readiness first. Only this app's exact recorded files are removed.
        val manifest = File(dir, "manifest.json")
        if (manifest.exists() && !manifest.delete()) throw IOException("Could not remove the model record.")
        cleanup(dir)
    }
    fun cleanupInterrupted() {
        (root.listFiles() ?: emptyArray()).filter { it.name.startsWith(".pending-") && validId(it.name.removePrefix(".pending-")) }.forEach(::cleanup)
    }
    private fun cleanup(dir: File) {
        if (dir.canonicalFile.parentFile != root.canonicalFile) throw IOException("Invalid model cleanup path.")
        OWNED.forEach { name ->
            val file = File(dir, name)
            if (file.exists() && !file.delete()) throw IOException("Could not remove an incomplete model file. Try again.")
        }
        if (dir.exists() && !dir.delete()) throw IOException("Model folder contains unexpected files; it was preserved.")
    }
    private fun requireSpace(bytes: Long) {
        if (bytes < 0 || usableSpace() < bytes + RESERVE) throw IOException("Not enough free storage for this local model. Free some space and retry.")
    }
}
