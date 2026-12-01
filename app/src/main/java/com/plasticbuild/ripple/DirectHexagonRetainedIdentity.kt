package com.plasticbuild.ripple

/** Closed identity only. No Android/Binder, request text, timing sample or RAM-credit authority. */
internal data class DirectHexagonRetainedIdentity private constructor(
    val original: RustInferenceWorkerModel,
    val catalogId: String,
    val sourceBytes: Long,
    val sourceSha256: String,
    val projectorBytes: Long,
    val projectorSha256: String,
    val loadedModel: String,
    val loadedBytes: Long,
    val loadedSha256: String,
    val runtimeManifest: String,
    val runtimeRevision: String,
    val context: Int,
    val encoder: String,
    val template: String,
) {
    fun fields(): Map<String, Any> = linkedMapOf(
        "schema" to 1, "profile" to original.profile.name, "catalogId" to catalogId,
        "model" to original.model, "projector" to original.projector, "originalAssets" to original.originalAssets,
        "backend" to original.backend.wireId, "cache" to original.cache.wireId,
        "sourceBytes" to sourceBytes, "sourceSha256" to sourceSha256,
        "projectorBytes" to projectorBytes, "projectorSha256" to projectorSha256,
        "loadedModel" to loadedModel, "loadedBytes" to loadedBytes, "loadedSha256" to loadedSha256,
        "runtimeManifest" to runtimeManifest, "runtimeRevision" to runtimeRevision,
        "context" to context, "encoder" to encoder, "template" to template,
    )

    fun matchesLoaded(value: DirectHexagonNativeLoad): Boolean = value.original == original &&
        value.modelPath == loadedModel && value.modelBytes == loadedBytes && value.modelSha256 == loadedSha256

    companion object {
        const val TERMINAL_KEY = "directRetained"
        const val PID_KEY = "directRetainedPid"
        val TERMINAL_FIELDS = setOf(TERMINAL_KEY, PID_KEY)

        fun expected(model: RustInferenceWorkerModel, canonicalNoBackupRoot: String): DirectHexagonRetainedIdentity {
            val catalog = DirectHexagonPolicy.catalog(model)
            require(canonicalNoBackupRoot.startsWith('/') && canonicalNoBackupRoot.length <= 4096 &&
                canonicalNoBackupRoot.split('/').drop(1).all { it.isNotEmpty() && it != "." && it != ".." })
            require(listOf(model.model, model.projector, model.originalAssets).all { it.length <= 4096 && '\u0000' !in it })
            val source = catalog.files.first()
            val projector = catalog.files.getOrNull(1)
            val derived = if (model.profile == RustInferenceWorkerProfile.ORCAMINI7) DirectOrcaProtocol.PINS else null
            if (derived != null) require(source.size == derived.original.bytes && source.sha256 == derived.original.sha256)
            val path = if (derived == null) model.model else
                "$canonicalNoBackupRoot/direct-orca-prepared/${catalog.id}/${derived.original.sha256}/v1-${derived.derived.sha256}/model.gguf"
            return DirectHexagonRetainedIdentity(model, catalog.id, source.size, source.sha256,
                projector?.size ?: 0L, projector?.sha256 ?: "", path,
                derived?.derived?.bytes ?: source.size, derived?.derived?.sha256 ?: source.sha256,
                DirectHexagonRuntimePack.MANIFEST_SHA, DirectHexagonPolicy.RUNTIME_REVISION,
                DirectHexagonPolicy.context(model.profile), DirectHexagonPolicy.visionBackend(model.profile, model.projector.isNotEmpty()),
                DirectHexagonPolicy.templateMode(model.profile))
        }

        /** Exact typed Map equality rejects extra/missing keys, coercions and different runtime/path/pins. */
        fun decode(fields: Map<String, Any?>, model: RustInferenceWorkerModel, canonicalNoBackupRoot: String): DirectHexagonRetainedIdentity {
            val expected = expected(model, canonicalNoBackupRoot)
            require(fields == expected.fields()) { "Direct retained identity changed" }
            return expected
        }
    }
}
