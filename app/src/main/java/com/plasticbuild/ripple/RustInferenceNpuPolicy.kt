package com.plasticbuild.ripple

import java.io.File
import java.security.MessageDigest

/** Explicit experimental backend; old compute choices and wire ordinals are unchanged. */
internal object RustInferenceNpuPolicy {
    const val PROFILE_ID = "qwen35_08b_q4_0_text"
    const val DIRECTORY = "qwen35-08b-q4-0-text-6ab461498e2023f6e3c1baea90a8f0fe38ab64d0"
    const val FILE = "Qwen3.5-0.8B-Q4_0.gguf"
    const val BYTES = 507154688L
    const val SHA = "444406ddd926550c724ec18d5120a9d40ded44908a063b0e66e9a7e5464c652c"
    const val CONTEXT = 2048
    const val MIN_P = 0.05f

    fun effectiveBackend(saved: RustInferenceWorkerBackend, automatic: Boolean, fusion: Boolean) =
        if (saved == RustInferenceWorkerBackend.QUALCOMM_NPU && (automatic || fusion))
            RustInferenceWorkerBackend.CPU else saved

    fun requiresFreshWorker(previous: RustInferenceWorkerBackend?, next: RustInferenceWorkerBackend) =
        previous != null && previous != next &&
            (previous == RustInferenceWorkerBackend.QUALCOMM_NPU || next == RustInferenceWorkerBackend.QUALCOMM_NPU)

    fun sampler(backend: RustInferenceWorkerBackend, original: RustInferenceWorkerSampler) =
        if (backend == RustInferenceWorkerBackend.QUALCOMM_NPU) original.copy(presencePenalty = 0f) else original

    fun modelPath(backend: RustInferenceWorkerBackend, path: String) =
        if (backend == RustInferenceWorkerBackend.QUALCOMM_NPU) File(path).canonicalPath else path

    fun validate(model: RustInferenceWorkerModel) {
        require(model.backend == RustInferenceWorkerBackend.QUALCOMM_NPU &&
            model.profile == RustInferenceWorkerProfile.QWEN35_TEXT && model.projector.isEmpty() &&
            model.cache == RustInferenceWorkerCache.DENSE) { "Qualcomm NPU requires the optional Qwen3.5 0.8B Q4_0 text pack." }
        val parent = model.model.substringBeforeLast('/', "")
        require(model.model.substringAfterLast('/') == FILE && parent.substringAfterLast('/') == DIRECTORY &&
            model.originalAssets == parent) {
            "Qualcomm NPU requires its exact verified managed Q4_0 model."
        }
    }

    fun validate(request: RustInferenceWorkerRequest) {
        validate(RustInferenceWorkerModel.from(request))
        require(request.messages.all { it.images.isEmpty() }) { "This NPU backend currently supports text only." }
        val s = request.sampler
        require(request.maxOutputTokens in 1..512 && s.temperature.isFinite() && s.temperature > 0f && s.temperature <= 2f &&
            s.topK in 1..1000 && s.topP.isFinite() && s.topP > 0f && s.topP <= 1f &&
            s.repeatPenalty.isFinite() && s.repeatPenalty in 0.01f..10f && s.presencePenalty == 0f &&
            (s.seed == null || s.seed in 1..Int.MAX_VALUE.toLong())) {
            "The experimental NPU sampler needs positive temperature/seed, top K up to 1000, and zero presence penalty."
        }
    }

    fun validatePin(bytes: Long, sha: String) { require(bytes == BYTES && sha == SHA) { "The NPU model did not match its pinned public file." } }

    fun verifyFile(model: RustInferenceWorkerModel, noBackup: File, checkCurrent: () -> Unit) {
        validate(model)
        val expected = File(noBackup.canonicalFile, "local-vision/$DIRECTORY/$FILE")
        val file = File(model.model).absoluteFile
        require(file == file.canonicalFile && file == expected && file.isFile && file.length() == BYTES)
        require(File(model.originalAssets).absoluteFile == expected.parentFile)
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(1024 * 1024)
            try {
                while (true) { checkCurrent(); val count = input.read(bytes); if (count < 0) break; hash.update(bytes, 0, count) }
            } finally { bytes.fill(0) }
        }
        checkCurrent()
        validatePin(file.length(), hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
    }
}
