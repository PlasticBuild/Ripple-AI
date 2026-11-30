package com.plasticbuild.ripple

import java.io.File
import java.security.MessageDigest

/** Named Qualcomm NPU provider. The worker derives it only from the validated wire profile, never from preferences. */
internal enum class LocalNpuProvider {
    GENIEX, LITERT_LM, DIRECT_HEXAGON;
    companion object {
        fun of(profile: RustInferenceWorkerProfile): LocalNpuProvider =
            if (profile == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) LITERT_LM else GENIEX
    }
}

/** One worker process serves one backend and, for NPU, one provider. */
internal data class LocalWorkerIdentity(val backend: RustInferenceWorkerBackend, val provider: LocalNpuProvider?) {
    companion object {
        fun of(model: RustInferenceWorkerModel) = LocalWorkerIdentity(model.backend,
            if (model.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) LocalNpuProvider.DIRECT_HEXAGON
            else if (model.backend == RustInferenceWorkerBackend.QUALCOMM_NPU) LocalNpuProvider.of(model.profile) else null)
        fun requiresFreshWorker(previous: LocalWorkerIdentity?, next: LocalWorkerIdentity) = previous != null &&
            (RustInferenceNpuPolicy.requiresFreshWorker(previous.backend, next.backend) || previous.provider != next.provider)
    }
}

/** Main-process pairing of one captured provider choice with the request's concrete profile and backend. */
internal object LocalNpuPairing {
    const val MODEL_REQUIRES_LITERT = "Gemma 4 E2B LiteRT-LM runs only on Qualcomm NPU compute with the LiteRT-LM provider. Choose them in Developer options, or choose another model."
    const val PROVIDER_REQUIRES_LITERT_MODEL = "The LiteRT-LM NPU provider runs only Gemma 4 E2B LiteRT-LM. Choose that model, or switch the NPU provider to GenieX."

    fun requirePaired(profile: RustInferenceWorkerProfile, backend: RustInferenceWorkerBackend, provider: LocalNpuProvider) {
        if (backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON) {
            require(provider == LocalNpuProvider.DIRECT_HEXAGON && profile != RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750)
        } else if (profile == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) {
            require(backend == RustInferenceWorkerBackend.QUALCOMM_NPU && provider == LocalNpuProvider.LITERT_LM) { MODEL_REQUIRES_LITERT }
        } else if (backend == RustInferenceWorkerBackend.QUALCOMM_NPU) {
            require(provider == LocalNpuProvider.GENIEX) { PROVIDER_REQUIRES_LITERT_MODEL }
        }
    }
}

/** Official LiteRT-LM 0.18.0 NPU path for one pinned SM8750 model. GenieX keeps RustInferenceNpuPolicy unchanged. */
internal object LiteRtNpuPolicy {
    const val PROFILE_ID = "gemma4_e2b_sm8750_litertlm"
    const val REPOSITORY = "litert-community/gemma-4-E2B-it-litert-lm"
    const val REVISION = "b3ca0d2f076785a8f4b2219ddbd2bdb99954eae1"
    const val DIRECTORY = "gemma4-e2b-sm8750-litertlm-$REVISION"
    const val FILE = "gemma-4-E2B-it_qualcomm_sm8750.litertlm"
    const val BYTES = 3_016_294_400L
    const val SHA = "41dd675fbe735b6029012b5576a5716bac614fd8156de0128db4c9dff3cebd4e"
    const val MAX_OUTPUT_TOKENS = 512
    /** Existing service/diagnostics prompt bound; replayed history beyond it fails instead of being truncated. */
    const val MAX_PROMPT_TOKENS = 4096
    /** The SDK exposes no finish reason. This literal is admitted for this engine only; DONE is never mapped to stop/length. */
    const val FINISH_REASON = "unknown"
    const val CACHE_DIRECTORY = "litert-npu"

    internal data class NativePin(val name: String, val bytes: Long, val sha256: String)
    /** Root-proven minimal packaged QNN set (build59-litert-chat-npu-phone-r2): 21,359,548 bytes. */
    val RUNTIME = listOf(
        NativePin("libLiteRtDispatch_Qualcomm.so", 691_040L, "2b39ecf83cc15dd492a4cc0ac8d619582a6ff6a08950ee80625fa63b6c9cc445"),
        NativePin("libQnnHtp.so", 3_786_064L, "a09b3af28342331b3ec9e57ecbe42bfe54a5fff37c4323ce5685c395ae3ee604"),
        NativePin("libQnnSystem.so", 4_072_160L, "536201ed918f4066f9ef35671198c072faf9ef04af24545f5fae0fc79aa05baa"),
        NativePin("libQnnHtpV79Stub.so", 771_928L, "2f61eb5be87b72878e7c2f66ec1967ce34abaa4e6ff25eadcef9212b958cbcbb"),
        NativePin("libQnnHtpV79Skel.so", 12_038_356L, "a2e4f67567a6484b20de557809dd5c1f6dfe9af658a820cd351bcfa7a6b26777"),
    )

    fun supportedDevice(): Boolean = GenieXRuntimePack.supportedDevice()

    /** Settings display only: names and sizes. The worker still verifies every SHA-256 before the SDK is touched. */
    fun runtimePackaged(nativeLibraryDir: File): Boolean = try {
        RUNTIME.all { pin -> File(nativeLibraryDir, pin.name).let { it.isFile && it.length() == pin.bytes } }
    } catch (_: SecurityException) { false }

    fun validate(model: RustInferenceWorkerModel) {
        require(model.profile == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750 &&
            model.backend == RustInferenceWorkerBackend.QUALCOMM_NPU && model.projector.isEmpty() &&
            model.cache == RustInferenceWorkerCache.DENSE) { LocalNpuPairing.MODEL_REQUIRES_LITERT }
        val parent = model.model.substringBeforeLast('/', "")
        require(model.model.substringAfterLast('/') == FILE && parent.substringAfterLast('/') == DIRECTORY &&
            model.originalAssets == parent) { "LiteRT-LM NPU requires its exact verified managed model." }
    }

    fun validate(request: RustInferenceWorkerRequest) {
        validate(RustInferenceWorkerModel.from(request))
        require(request.messages.all { it.images.isEmpty() }) { "This LiteRT-LM NPU model currently supports text only." }
        // Thinking control waits for a rendered-prefix proof of the Gemma template; nothing is claimed before it.
        require(request.outputMode == RustInferenceWorkerOutputMode.NONE && !request.enableThinking &&
            request.maxOutputTokens in 1..MAX_OUTPUT_TOKENS) {
            "LiteRT-LM NPU supports ordinary text replies with Thinking off and at most $MAX_OUTPUT_TOKENS output tokens."
        }
    }

    fun finishReasonAdmitted(reason: String, profile: RustInferenceWorkerProfile, backend: RustInferenceWorkerBackend) =
        reason != FINISH_REASON || (profile == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750 &&
            backend == RustInferenceWorkerBackend.QUALCOMM_NPU)

    fun validatePin(bytes: Long, sha: String) { require(bytes == BYTES && sha == SHA) { "The LiteRT-LM model did not match its pinned public file." } }

    /** Worker-only: exact canonical managed file, size and full SHA-256 once per process. */
    fun verifyModel(model: RustInferenceWorkerModel, noBackup: File, checkCurrent: () -> Unit) {
        validate(model)
        val expected = File(noBackup.canonicalFile, "local-vision/$DIRECTORY/$FILE")
        val file = File(model.model).absoluteFile
        require(file == file.canonicalFile && file == expected && file.isFile && file.length() == BYTES)
        require(File(model.originalAssets).absoluteFile == expected.parentFile)
        validatePin(file.length(), sha(file, checkCurrent))
    }

    /** Worker-only: the packaged QNN set in the APK's extracted native directory, exact by name, size and SHA-256. */
    fun verifyRuntime(nativeLibraryDir: File, checkCurrent: () -> Unit) {
        val directory = nativeLibraryDir.canonicalFile
        require(directory.isDirectory) { "The LiteRT-LM NPU runtime is not packaged in this build." }
        for (pin in RUNTIME) {
            val file = File(directory, pin.name)
            require(file.isFile && file.canonicalFile.parentFile == directory && file.length() == pin.bytes) {
                "The LiteRT-LM NPU runtime is not packaged in this build."
            }
            require(sha(file, checkCurrent) == pin.sha256) { "The LiteRT-LM NPU runtime did not match its pinned files." }
        }
    }

    /** One owned cache per private worker PID; earlier dead workers' caches are removed best-effort. */
    fun workerCacheDirectory(cacheRoot: File, pid: Int): File {
        require(pid > 0)
        val root = File(cacheRoot.canonicalFile, CACHE_DIRECTORY)
        check(root.isDirectory || root.mkdirs())
        root.listFiles()?.forEach { stale -> if (stale.name != pid.toString()) try { stale.deleteRecursively() } catch (_: Exception) { } }
        return File(root, pid.toString()).also { check(it.isDirectory || it.mkdirs()) }.canonicalFile
    }

    private fun sha(file: File, checkCurrent: () -> Unit): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(1024 * 1024)
            try {
                while (true) { checkCurrent(); val count = input.read(bytes); if (count < 0) break; hash.update(bytes, 0, count) }
            } finally { bytes.fill(0) }
        }
        checkCurrent()
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
