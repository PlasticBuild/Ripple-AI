package com.plasticbuild.ripple

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** Exact source admission and per-request execution evidence; not an inferred catalog qualification. */
internal object DirectHexagonPolicy {
    const val RUNTIME_REVISION = "r10"
    const val RESULT_CONTRACT = "r8-template-vision-thinking-scheduled"
    const val COMMIT = "7d7f0287530bc8981690f361d8c1627dbae1c99a"
    const val MAX_CONTEXT = 2048
    const val MEDIA_MARKER = "<ripple_direct_image_3642238>"
    fun context(profile: RustInferenceWorkerProfile) = if (profile == RustInferenceWorkerProfile.MINICPM3) 1024 else MAX_CONTEXT
    fun requireEnabled(enabled: Boolean = BuildConfig.DIRECT_HEXAGON_ENABLED) {
        check(enabled) { "Direct Hexagon is not enabled in this build." }
    }
    fun usesEngine(backend: RustInferenceWorkerBackend) = backend == RustInferenceWorkerBackend.QUALCOMM_NPU ||
        backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON

    /** The pinned b12211 Hexagon engine has no LFM3 or MiniCPM5 backend kernels, and the
     * Qwen3.5-2B VL pack still awaits its own measured admission; fail before any native load.
     * Bonsai 2 (qwen35 architecture, Q2_0 + Hadamard-folded weights, SSM/GDN layers) is covered
     * by the pinned HTP kernels and is admitted through the standard exact-catalog path. */
    private val NEWER_THAN_HEXAGON = setOf(RustInferenceWorkerProfile.LFM3_VL_2B, RustInferenceWorkerProfile.QWEN35_2B,
        RustInferenceWorkerProfile.LFM3_TEXT, RustInferenceWorkerProfile.MINICPM5)

    /** Catalog rows whose GGUF architecture postdates the pinned Hexagon engine. */
    fun newerArchitecture(profile: LocalModelProfile): Boolean {
        val wire = if (profile.supportsImages)
            runCatching { RustInferenceWorkerProfile.forCatalogId(profile.id) }.getOrNull()
        else runCatching { RustInferenceModelAssets.nativeTextProfile(profile.id) }.getOrNull()
        return wire in NEWER_THAN_HEXAGON
    }

    /** Exact managed catalog pair; imported or renamed weights never acquire a catalog identity. */
    fun catalog(model: RustInferenceWorkerModel): LocalModelProfile {
        require(model.backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON && model.cache == RustInferenceWorkerCache.DENSE)
        require(model.profile != RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) { "LiteRT-LM is a different runtime and format." }
        require(model.profile !in NEWER_THAN_HEXAGON) { "This pack's architecture is newer than the pinned Hexagon engine. Use CPU or Vulkan." }
        // Wire paths are Android absolute paths; keep this pure check independent of the host JVM OS.
        val parent = model.model.substringBeforeLast('/', "")
        val name = model.model.substringAfterLast('/')
        val profile = LocalModelCatalog.profiles.singleOrNull { row ->
            row.files.first().name == name && row.directoryName == parent.substringAfterLast('/') &&
                row.files.all { it.name.endsWith(".gguf") } &&
                (if (row.supportsImages) row.id == model.profile.id else RustInferenceModelAssets.nativeTextProfile(row.id) == model.profile)
        } ?: throw IllegalArgumentException("Direct Hexagon requires an exact managed GGUF catalog pack.")
        // Identity stays the original catalog row. The separate context-backed
        // native-load resolver must prove Orca's fixed derived cache before open.
        require(if (profile.supportsImages) model.projector == "$parent/${profile.files[1].name}" else model.projector.isEmpty())
        return profile
    }
    fun validate(request: RustInferenceWorkerRequest) {
        catalog(RustInferenceWorkerModel.from(request))
        val coordinator = request.outputMode == RustInferenceWorkerOutputMode.TASK_ROUTE &&
            request.profile == RustInferenceWorkerProfile.BONSAI2_4B
        require((request.outputMode == RustInferenceWorkerOutputMode.NONE || coordinator) &&
            request.system.toByteArray(Charsets.UTF_8).size <= 32768)
        require(!coordinator || (request.system == LocalTaskRouter.SYSTEM &&
            request.maxOutputTokens == LocalTaskRouter.OUTPUT_TOKENS && request.messages.singleOrNull()?.images?.isEmpty() == true))
        require(MEDIA_MARKER !in request.system && request.messages.none { MEDIA_MARKER in it.text })
        require(request.maxOutputTokens in 2..1024) { "Direct Hexagon needs at least two output tokens to verify decode placement." }
        require(request.sampler.topK <= 1000 && request.sampler.temperature <= 5f && request.sampler.repeatPenalty <= 3f &&
            request.sampler.presencePenalty in -2f..2f && (request.sampler.seed == null || request.sampler.seed <= 0xffffffffL))
    }
    fun verifyModel(model: RustInferenceWorkerModel, noBackup: File, current: () -> Unit) {
        val profile = catalog(model)
        val first = managedFile(noBackup, "local-vision/${profile.directoryName}/${profile.files.first().name}", model.model)
        val directory = first.parentFile!!
        for (pin in profile.files) {
            val file = File(directory, pin.name)
            require(file == file.canonicalFile && file.isFile && file.length() == pin.size)
            require(sha(file, current) == pin.sha256) { "Direct Hexagon model identity changed." }
        }
        current()
    }
    /** Only Android's trusted base alias is normalized; every catalog child stays exact. */
    internal fun managedFile(noBackup: File, relative: String, requested: String): File {
        require(relative.split('/').all { it.isNotEmpty() && it != "." && it != ".." })
        val canonicalBase = noBackup.canonicalFile
        val canonical = File(canonicalBase, relative)
        val trusted = File(noBackup.absoluteFile, relative)
        require(requested == trusted.absolutePath || requested == canonical.absolutePath) { "A different managed model path is not admitted." }
        require(canonical == canonical.canonicalFile) { "Managed model children must not be aliases." }
        return canonical
    }
    internal fun sha(file: File, current: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        try { file.inputStream().use { input -> while (true) {
            current(); val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count)
        } } } finally { buffer.fill(0) }
        current()
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    /** Nine inspected GGUFs have no embedded default; no guessed generic template. */
    private val missingTemplates = mapOf(
        RustInferenceWorkerProfile.MOBILEVLM to "vicuna",
        RustInferenceWorkerProfile.LLAMA2BASE to "base",
        RustInferenceWorkerProfile.ORCAMINI7 to "orca_v3",
        RustInferenceWorkerProfile.ORCAMINI7Q4 to "orca_v3",
        RustInferenceWorkerProfile.ORCAMINI3 to "orca_v1",
        RustInferenceWorkerProfile.NEURALDAREDEVIL to "llama3",
        RustInferenceWorkerProfile.OPENHERMES to "chatml",
        RustInferenceWorkerProfile.ROCKET to "chatml",
        RustInferenceWorkerProfile.SILICONMAID to "alpaca",
    )
    fun fallbackTemplate(profile: RustInferenceWorkerProfile): String? = missingTemplates[profile]
    fun templateMode(profile: RustInferenceWorkerProfile): String = fallbackTemplate(profile) ?: "embedded"

    /** Full-prompt HTP encoder correctness failures quarantine vision only, never language. */
    fun visionBackend(profile: RustInferenceWorkerProfile, hasProjector: Boolean): String = if (!hasProjector) "" else when (profile) {
        RustInferenceWorkerProfile.FAST, RustInferenceWorkerProfile.BALANCED, RustInferenceWorkerProfile.QUALITY,
        RustInferenceWorkerProfile.HIGH_QUALITY, RustInferenceWorkerProfile.MAX_QUALITY,
        RustInferenceWorkerProfile.BONSAI2_4B -> "CPU"
        else -> throw IllegalArgumentException("This exact profile has no admitted image encoder route.")
    }

    /** R8 terminal contract. Profiling proves execution; placement is sampled after scheduling. */
    fun verifyResult(json: JSONObject, request: RustInferenceWorkerRequest) {
        require(json.keys().asSequence().toSet() == setOf("abi", "upstreamCommit", "requestedBackend", "requestedVisionBackend",
            "templateMode", "thinkingPrefillClosed", "text", "thinking", "finish", "promptTokens", "outputTokens", "prefillMs", "totalMs", "evidence"))
        require(json.getInt("abi") == 1 && json.getString("upstreamCommit") == COMMIT && json.getString("requestedBackend") == "HTP0")
        val vision = visionBackend(request.profile, request.projector.isNotEmpty())
        require(json.getString("requestedVisionBackend") == vision)
        require(json.getString("templateMode") == templateMode(request.profile)) // App never sends raw completion requests.
        val hasImages = request.messages.any { it.images.isNotEmpty() }
        val closed = request.profile == RustInferenceWorkerProfile.DEEPSEEKQWEN && !request.enableThinking && !hasImages
        require(json.get("thinkingPrefillClosed") == closed)
        require(json.get("thinkingPrefillClosed") != true || (!request.enableThinking && !hasImages))
        val evidence = json.getJSONObject("evidence")
        require(evidence.keys().asSequence().toSet() == setOf("prefill", "decode", "vision", "kernelErrors",
            "diagnosticProfiling", "hardwareQualified", "cpuFallbackExcluded", "bufferPlacementSampling"))
        require(evidence.get("kernelErrors") == false && evidence.get("diagnosticProfiling") == true &&
            evidence.get("hardwareQualified") == false && evidence.get("cpuFallbackExcluded") == false &&
            evidence.get("bufferPlacementSampling") == "scheduled-before-compute")
        for (phase in listOf("prefill", "decode", "vision")) {
            val row = evidence.getJSONObject(phase)
            require(row.keys().asSequence().toSet() == setOf("completedDspCoreProfileOps", "completedDspProfileOps",
                "coreOutputsOnHtpBuffers", "coreOutputsOnOtherBuffers"))
            fun count(key: String): Long = row.get(key).let { value ->
                require(value is Int || value is Long); (value as Number).toLong().also { require(it >= 0) }
            }
            val core = count("completedDspCoreProfileOps"); val all = count("completedDspProfileOps")
            val htp = count("coreOutputsOnHtpBuffers"); val other = count("coreOutputsOnOtherBuffers")
            when {
                phase != "vision" || hasImages && vision == "HTP0" -> require(core > 0 && all >= core && htp > 0 && other == 0L) {
                    "Direct Hexagon did not prove DSP core execution without CPU core fallback."
                }
                !hasImages -> require(core == 0L && all == 0L && htp == 0L && other == 0L)
                else -> require(core == 0L && all == 0L && htp == 0L) // Explicit CPU encoder; its CPU buffers are disclosed, not counted as NPU.
            }
        }
    }

    fun integer(json: JSONObject, key: String, range: IntRange): Int = json.get(key).let { value ->
        require(value is Int || value is Long)
        (value as Number).toLong().also { require(it in range.first.toLong()..range.last.toLong()) }.toInt()
    }
}
