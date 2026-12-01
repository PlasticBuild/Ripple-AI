package com.plasticbuild.ripple

import android.content.Context

/** Native loading is separate from the original catalog/request/deletion identity. */
internal data class DirectHexagonNativeLoad private constructor(
    val original: RustInferenceWorkerModel,
    val modelPath: String,
    val modelBytes: Long,
    val modelSha256: String,
) {
    companion object {
        /** Called after the context-backed verifier has checked the original managed files. */
        fun original(model: RustInferenceWorkerModel): DirectHexagonNativeLoad {
            val profile = DirectHexagonPolicy.catalog(model)
            require(model.profile != RustInferenceWorkerProfile.ORCAMINI7) {
                "Prepare this model for Direct Hexagon before loading it."
            }
            val pin = profile.files.first()
            return DirectHexagonNativeLoad(model, model.model, pin.size, pin.sha256)
        }

        /** Only the fixed, fully verified private cache may supply a different native file. */
        fun prepared(model: RustInferenceWorkerModel, prepared: DirectOrcaPreparation.Prepared, verifiedNoBackupRoot: String): DirectHexagonNativeLoad {
            val profile = DirectHexagonPolicy.catalog(model)
            require(model.profile == RustInferenceWorkerProfile.ORCAMINI7 && profile.id == DirectOrcaPreparation.PROFILE)
            require(prepared.original == DirectOrcaPreparation.Original(model.model, "${profile.id}:${profile.revision}"))
            require(prepared.pins == DirectOrcaProtocol.PINS && profile.files.single().size == prepared.pins.original.bytes &&
                profile.files.single().sha256 == prepared.pins.original.sha256)
            // Storage already verified the exact trusted Android root, original and every child.
            // Keep this comparison OS-independent so Android wire paths stay testable on host JVMs.
            require(verifiedNoBackupRoot.startsWith("/") && !verifiedNoBackupRoot.endsWith("/") &&
                verifiedNoBackupRoot.split('/').drop(1).all { it.isNotEmpty() && it != "." && it != ".." })
            val expected = "$verifiedNoBackupRoot/direct-orca-prepared/${profile.id}/${prepared.pins.original.sha256}/v1-${prepared.pins.derived.sha256}/model.gguf"
            require(prepared.derivedPath == expected) { "A different prepared-model path is not admitted." }
            return DirectHexagonNativeLoad(model, prepared.derivedPath, prepared.pins.derived.bytes, prepared.pins.derived.sha256)
        }
    }
}

/** The private worker resolves bytes, never converts. Caller retains inference/delete ownership. */
internal class DirectHexagonModelResolver(context: Context) {
    private val app = context.applicationContext
    private fun original(): DirectOrcaPreparation.Original = DirectOrcaModelPreparation.captureOriginal(app)
    private val storage by lazy { DirectOrcaStorage(app, installedOriginal = ::original) }

    fun resolve(model: RustInferenceWorkerModel, current: () -> Unit): DirectHexagonNativeLoad {
        current()
        if (model.profile != RustInferenceWorkerProfile.ORCAMINI7) return DirectHexagonNativeLoad.original(model)
        val captured = original()
        require(captured.path == model.model)
        // No converter, model-preparation process or file publication is launched here.
        val prepared = storage.verifiedPrepared(captured, current)
            ?: throw IllegalStateException("Prepare this model for Direct Hexagon before loading it.")
        current()
        return DirectHexagonNativeLoad.prepared(model, prepared, app.noBackupFilesDir.canonicalPath)
    }
}
