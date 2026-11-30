package com.plasticbuild.ripple

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Public model metadata ships inside the APK. Runtime loading never downloads missing assets. */
internal object RustInferenceModelAssets {
    const val MANIFEST_SHA = "887eb0edb6df5c4e347f7af6307529ca2eb7ce260e7bd43019f6496cd4e599bb"
    private val lock = Any()
    private data class ImportStamp(val model: String, val projector: String, val modelBytes: Long,
                                   val projectorBytes: Long, val modelModified: Long, val projectorModified: Long)
    private val checkedImports = LinkedHashSet<ImportStamp>()
    internal data class Resolved(val profile: RustInferenceWorkerProfile, val originalAssets: String)

    suspend fun resolve(context: Context, modelPath: String, projectorPath: String): Resolved {
        val coroutine = currentCoroutineContext()
        coroutine.ensureActive()
        val app = context.applicationContext
        val model = File(modelPath).canonicalFile
        // Explicit early branch: a .litertlm file never reaches GGUF inspection or pinned GGUF metadata.
        val liteRt = LocalModelCatalog.liteRtGemma4Sm8750
        if (model == File(LocalModelManager.storageDirectory(app, liteRt).canonicalFile, liteRt.files.single().name)) {
            throw IllegalArgumentException("This retired LiteRT model is storage-only and cannot be loaded.")
        }
        val textProfile = LocalModelCatalog.profiles.firstOrNull { profile ->
            !profile.supportsImages && model == File(LocalModelManager.storageDirectory(app, profile).canonicalFile, profile.files.single().name)
        }
        if (textProfile != null) {
            require(projectorPath.isEmpty() && LocalModelManager.installedModel(app, textProfile.id) != null) {
                "Download and verify this text-only pack before starting."
            }
            coroutine.ensureActive()
            val nativeProfile = nativeTextProfile(textProfile.id)
            val metadata = if (nativeProfile == RustInferenceWorkerProfile.ROCKET)
                RocketTokenizerAssets.prepare(app).canonicalPath
            else if (PinnedTextModelMetadata.supports(textProfile.id))
                PinnedTextModelMetadata.prepare(app, textProfile.id).canonicalPath
            else requireNotNull(model.parentFile).canonicalPath
            return Resolved(nativeProfile, metadata)
        }
        val projector = File(projectorPath).canonicalFile
        require(model.parentFile == projector.parentFile) { "Choose a matching local model and vision pack." }
        val builtIn = LocalModelCatalog.profiles.filter { it.supportsImages }.firstOrNull { profile ->
            val directory = LocalModelManager.storageDirectory(app, profile).canonicalFile
            model == File(directory, profile.files[0].name) && projector == File(directory, profile.files[1].name)
        }
        val profile = if (builtIn != null) {
            RustInferenceWorkerProfile.forCatalogId(builtIn.id)
        } else {
            // The existing import validator accepts only the pinned Qwen3.5-0.8B topology.
            // Recheck metadata before assigning that configuration; never guess from a filename.
            val root = File(app.noBackupFilesDir, "imported-local-models").canonicalFile
            val directory = requireNotNull(model.parentFile)
            require(directory.parentFile == root && model.name == "model.gguf" && projector.name == "projector.gguf") {
                "This local model is outside Ripple's verified model storage. Import it again."
            }
            val stamp = ImportStamp(model.path, projector.path, model.length(), projector.length(),
                model.lastModified(), projector.lastModified())
            synchronized(lock) {
                if (stamp !in checkedImports) {
                    ImportedGguf.validatePair(ImportedGguf.inspect(model, ImportedGguf.MAX_MODEL_BYTES) { coroutine.ensureActive() },
                        ImportedGguf.inspect(projector, ImportedGguf.MAX_PROJECTOR_BYTES) { coroutine.ensureActive() })
                    if (checkedImports.size >= 8) checkedImports.remove(checkedImports.first())
                    checkedImports.add(stamp)
                }
            }
            RustInferenceWorkerProfile.BALANCED
        }
        coroutine.ensureActive()
        val assetProfile = when (profile) {
            RustInferenceWorkerProfile.FAST -> "fast"
            RustInferenceWorkerProfile.BALANCED -> "balanced"
            RustInferenceWorkerProfile.QUALITY -> "quality"
            RustInferenceWorkerProfile.HIGH_QUALITY -> "high_quality"
            RustInferenceWorkerProfile.MAX_QUALITY -> "max_quality"
            RustInferenceWorkerProfile.LFM3_VL_2B -> "lfm3_vl_2b"
            RustInferenceWorkerProfile.QWEN35_2B -> "qwen35_2b"
            RustInferenceWorkerProfile.BONSAI2_4B -> "bonsai2_4b"
            else -> error("Text-only metadata is admitted above.")
        }
        val destination = synchronized(lock) {
            val manifest = app.assets.open("rust-inference/manifest.json").use { it.readBytes() }
            check(manifest.size in 1..32 * 1024 && sha(manifest) == MANIFEST_SHA) { "Local engine metadata failed verification. Reinstall this build." }
            val rows = JSONObject(manifest.toString(Charsets.UTF_8)).getJSONArray("files")
            val directory = File(app.noBackupFilesDir, "rust-inference/$MANIFEST_SHA/$assetProfile")
            check(directory.isDirectory || directory.mkdirs()) { "Could not prepare the local model metadata." }
            var files = 0
            for (index in 0 until rows.length()) {
                coroutine.ensureActive()
                val row = rows.getJSONObject(index)
                if (row.getString("profile") != assetProfile) continue
                val name = row.getString("name")
                check(name in setOf("config.json", "processor_config.json", "preprocessor_config.json", "LICENSE"))
                val bytes = row.getInt("bytes"); val hash = row.getString("sha256")
                check(bytes in 1..32 * 1024)
                val file = File(directory, name)
                if (!file.isFile || file.length() != bytes.toLong() || sha(file.readBytes()) != hash) {
                    val contents = app.assets.open("rust-inference/$assetProfile/$name").use { it.readBytes() }
                    check(contents.size == bytes && sha(contents) == hash) { "Local engine metadata failed verification. Reinstall this build." }
                    val atomic = AtomicFile(file)
                    val output = atomic.startWrite()
                    try { output.write(contents); atomic.finishWrite(output) }
                    catch (failure: Throwable) { atomic.failWrite(output); throw failure }
                }
                files++
            }
            check(files == 3) { "This build is missing local model metadata." }
            directory.canonicalPath
        }
        coroutine.ensureActive()
        return Resolved(profile, destination)
    }

    /** Managed Qwen text variants share the architecture-only CPU wire mode. Q3 packs reuse
     *  their Q4 wire profile because architecture, framing and metadata are identical. */
    internal fun nativeTextProfile(profileId: String): RustInferenceWorkerProfile = when (profileId) {
        LocalModelCatalog.qwen35Text.id, LocalModelCatalog.qwen35Q4Text.id -> RustInferenceWorkerProfile.QWEN35_TEXT
        "text_orcamini3_7b_q3km" -> RustInferenceWorkerProfile.ORCAMINI7Q4
        "text_mistral03_7b_q3kl" -> RustInferenceWorkerProfile.MISTRAL03Q4
        else -> RustInferenceWorkerProfile.entries.single { it.id == profileId && !it.supportsImages }
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
