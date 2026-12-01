package com.plasticbuild.ripple

/** Direct-only cold admission. Shape is numeric; no prompts, images or paths are retained. */
internal object DirectHexagonAdmission {
    private const val MIB = 1024L * 1024L
    data class Shape(val context: Int, val imageSizes: List<Pair<Int, Int>>, val maxOutputTokens: Int,
        val textPromptUpperBound: Long? = null) {
        init {
            require(context in 1..DirectHexagonPolicy.MAX_CONTEXT && maxOutputTokens in 2..1024)
            require(textPromptUpperBound == null || textPromptUpperBound >= 0L)
            require(imageSizes.size <= RustInferenceWorkerProtocol.MAX_IMAGES && imageSizes.all {
                it.first in 1..RustInferenceWorkerProtocol.MAX_EDGE && it.second in 1..RustInferenceWorkerProtocol.MAX_EDGE
            })
        }
        val pixels: Long get() = imageSizes.sumOf { it.first.toLong() * it.second }
    }
    // Exact R9 operating points. Production capability and single-photo budget approval are separate.
    const val TRIAL_MANIFEST = "952be9b0529103f4cf899ca14b1ae11a87742a943cacc673e0b552c130ee2e53"
    const val TRIAL_PROVENANCE = "R9_SCOPED_CPU_PHOTO_AND_AUTHENTICATED_TEXT_20261024"
    /** This exact debug-only transform preserves every runtime segment. The original
     * measurements stay bound to TRIAL_MANIFEST; a new manifest cannot inherit them
     * implicitly. Build 66 physical smoke is a separate, still-required delivery check. */
    internal fun operatingPointProvenance(runtime: String): String? =
        if (runtime == "24df33214cea2b9920215794ccc5e85340546b8d6484857e3877b74f2a72c5ea" &&
            runtime == DirectHexagonRuntimePack.MANIFEST_SHA) TRIAL_MANIFEST else null
    data class OperatingPoint(val runtime: String, val device: String, val context: Int, val encoder: String,
        val singleCpuImageQualified: Boolean = false)
    enum class ReserveScope { BASELINE_COLD, QA_R8_9B_PHOTO_COLD, QA_R8_LIVE_INCREMENTAL, QA_R9_ORCA_TEXT_LIVE,
        SCOPED_R9_CPU_SINGLE_PHOTO_COLD, SCOPED_R10_R5_TEXT_LIVE, SCOPED_R10_SHORT_TEXT_LIVE,
        SCOPED_R10_CATALOG_IMAGE_LIVE, SCOPED_R10_BASE_COMPLETION_LIVE }

    /** Exact warm observations only; none grants cold-load or a different image-shape authority. */
    internal data class R10TextMeasurement(val profileId: String, val revision: String, val context: Int,
        val promptUpperBound: Long, val outputTokens: Int, val reserveBytes: Long)
    internal data class R10ImageMeasurement(val profileId: String, val revision: String, val context: Int,
        val promptUpperBound: Long, val outputTokens: Int, val imageEdge: Int, val encoder: String, val reserveBytes: Long)
    internal const val R10_RUNTIME = "482b5c6e37b74686d488a091a44fe617073f69c8841b3edd2fb9209100e3f75d"
    private const val R10_RESERVE = 2048L * MIB
    internal val R10_TEXT = listOf(
        R10TextMeasurement("max_quality", "e87f176479d0855a907a41277aca2f8ee7a09523", 2048, 1528L, 512, R10_RESERVE),
        R10TextMeasurement("text_gemma4_e2b_q4", "81012ba3538e061d5ee003f11f25335b17f82e2d", 2048, 1528L, 512, R10_RESERVE),
        R10TextMeasurement("text_gemma4_e4b_q5", "029e94146666900b08caf49a3b47b413dfa8ec66", 2048, 1528L, 512, R10_RESERVE),
        R10TextMeasurement("text_minicpm3_4b_q4", "816dc79b35f92827e0d2d87aacea3567e49661a8", 1024, 504L, 512, R10_RESERVE),
        R10TextMeasurement("text_rocket_3b_q8", "23c0500471cb5e466aab7e9ade9b4da32dea43d2", 2048, 1528L, 512, R10_RESERVE),
        // Exact five-profile, three-session adoption b75-r20-five-profile-adoption-r1.
        R10TextMeasurement("text_mistral03_7b_q3kl", "29a785419661afc70b5cd91b5023a835b0092281", 2048, 1528L, 512, R10_RESERVE),
        R10TextMeasurement("text_orcamini3_7b_q3km", "f3c55c908ac84e3627cb41aa4a448d7a9cb16021", 2048, 1528L, 512, R10_RESERVE),
        R10TextMeasurement("text_llama31_8b_q4", "bf5b95e96dac0462e2a09145ec66cae9a3f12067", 2048, 1528L, 512, R10_RESERVE),
        R10TextMeasurement("qwen35_4b_q5_text", "4168f45a16a1290d65a4ec0fa312ae917a4c15d6", 2048, 1528L, 512, R10_RESERVE),
        // Ultra's 2816-MiB text reserve does not grant cold-load or image authority.
        R10TextMeasurement("ultra_quality", "3885219b6810b007914f3a7950a8d1b469d598a5", 2048, 1528L, 512, 2816L * MIB),
    ).associateBy(R10TextMeasurement::profileId)
    internal val R10_SHORT_TEXT = listOf(
        R10TextMeasurement("text_openhermes25_7b_q3", "5682e25bb033d9d21f6d159859e21df4552c1f26", 2048, 425L, 32, R10_RESERVE),
        R10TextMeasurement("text_siliconmaid_7b_q4", "6df8599278ea13d0ff5dfad8408dfb2ee8f87f3b", 2048, 425L, 32, R10_RESERVE),
        R10TextMeasurement("text_llama31_8b_q4", "bf5b95e96dac0462e2a09145ec66cae9a3f12067", 2048, 425L, 32, R10_RESERVE),
        R10TextMeasurement("text_neuraldaredevil_8b_q4", "99fa678faa6a3ae9d34d1cc5f4fb376848b28be7", 2048, 425L, 32, 2304L * MIB),
    ).associateBy(R10TextMeasurement::profileId)
    internal val R10_BASE_COMPLETION = R10TextMeasurement("text_llama2_7b_q4",
        "b4e04e128f421c93a5f1e34ac4d7ca9b0af47b80", 2048, 425L, 32, 2304L * MIB)
    internal val R10_IMAGE = R10ImageMeasurement("max_quality", "e87f176479d0855a907a41277aca2f8ee7a09523",
        2048, 416L, 32, 224, "CPU", R10_RESERVE)
    // Independent three-session Ultra 224px proof b75-r21-ultra-image-adoption-r1.
    // This warm image reserve grants no cold-load or 768px authority.
    internal val R10_ULTRA_IMAGE = R10ImageMeasurement("ultra_quality", "3885219b6810b007914f3a7950a8d1b469d598a5",
        2048, 416L, 32, 224, "CPU", R10_RESERVE)

    fun operatingPoint(profile: RustInferenceWorkerProfile): OperatingPoint? =
        if (DirectHexagonAvailability.operatingPointAllowed() && android.os.Build.VERSION.SDK_INT >= 31 && DirectHexagonRuntimePack.supportedDevice())
            OperatingPoint(DirectHexagonRuntimePack.MANIFEST_SHA, android.os.Build.SOC_MODEL,
                DirectHexagonPolicy.context(profile), DirectHexagonPolicy.visionBackend(profile, profile.supportsImages),
                singleCpuImageQualified = BuildConfig.DEBUG || BuildConfig.DIRECT_HEXAGON_SINGLE_IMAGE_BUDGET_QUALIFIED) else null
    internal fun exactR10TextPoint(profile: LocalModelProfile, wire: RustInferenceWorkerProfile, shape: Shape,
        authenticatedResident: Boolean, point: OperatingPoint?, measured: R10TextMeasurement): Boolean =
        point != null && authenticatedResident && profile.revision == measured.revision &&
            shape.context == measured.context && shape.context == DirectHexagonPolicy.context(wire) &&
            shape.maxOutputTokens <= measured.outputTokens && point.runtime == R10_RUNTIME &&
            R10_RUNTIME == DirectHexagonRuntimePack.MANIFEST_SHA && point.device == "SM8750" &&
            point.context == measured.context && point.encoder == DirectHexagonPolicy.visionBackend(wire, profile.supportsImages) &&
            shape.textPromptUpperBound != null && shape.textPromptUpperBound <= measured.promptUpperBound
    enum class Reason { READY, LOW_MEMORY, HOT, UNKNOWN_MEMORY, INSUFFICIENT_MEMORY, UNSUPPORTED_SHAPE }
    data class Decision(val reason: Reason, val availableBytes: Long?, val requiredBytes: Long?,
        val scope: ReserveScope = ReserveScope.BASELINE_COLD) {
        val accepted get() = reason == Reason.READY
        fun message(): String = when (reason) {
            Reason.READY -> "Ready"
            Reason.LOW_MEMORY -> "Android reports low memory. Try a smaller model."
            Reason.HOT -> "The phone is too hot for this model. Try again after it cools."
            Reason.UNKNOWN_MEMORY -> "Available memory could not be read. Try again."
            Reason.UNSUPPORTED_SHAPE -> "This model does not support the requested images."
            Reason.INSUFFICIENT_MEMORY -> "Not enough available memory for this model (available ${availableBytes?.div(MIB)} MiB; required reserve ${requiredBytes?.let { (it + MIB - 1) / MIB }} MiB). Choose a smaller model."
        }
    }
    /** Manager has no actual decoded image shape. This permits metadata resolution, not LOAD. */
    fun basic(resources: LocalDeviceResources): Decision {
        val reason = when {
            resources.lowMemory -> Reason.LOW_MEMORY
            resources.thermalStatus >= 3 -> Reason.HOT
            resources.availableBytes == null || resources.availableBytes <= 0 -> Reason.UNKNOWN_MEMORY
            resources.availableBytes < 512L * MIB -> Reason.INSUFFICIENT_MEMORY
            else -> Reason.READY
        }
        return Decision(reason, resources.availableBytes, 512L * MIB)
    }
    fun shape(request: RustInferenceWorkerRequest) = Shape(DirectHexagonPolicy.context(request.profile),
        request.messages.flatMap { it.images }.map { it.width to it.height }, request.maxOutputTokens,
        LocalReplyTokenBudget.textPromptUpperBound(request.system, request.messages.map {
            LocalVisionMessage(if (it.role == RustInferenceWorkerRole.USER) "user" else "assistant", it.text)
        }))

    /** Keep original conservative text budgets; charge every extra derived weight byte. No warm credit. */
    fun coldTextBytes(profile: LocalModelProfile): Long {
        require(LocalModelCatalog.profiles.any { it === profile } &&
            (!profile.developerOnly || profile.id == DirectOrcaPreparation.PROFILE))
        val base = if (profile.supportsImages) checkNotNull(LocalFusionPolicy.requiredBytes(profile.id, LocalModelTask.CHAT))
            else Math.multiplyExact(checkNotNull(profile.minimumMemoryMiB), MIB)
        val extra = if (profile.id == DirectOrcaPreparation.PROFILE)
            DirectOrcaProtocol.PINS.derived.bytes - DirectOrcaProtocol.PINS.original.bytes else 0L
        return Math.addExact(base, extra)
    }
    fun evaluate(profile: LocalModelProfile, shape: Shape, resources: LocalDeviceResources,
        authenticatedResident: Boolean = false, point: OperatingPoint? = null): Decision {
        val basic = basic(resources)
        if (!basic.accepted) return basic
        if (shape.imageSizes.isNotEmpty() && !profile.supportsImages)
            return Decision(Reason.UNSUPPORTED_SHAPE, resources.availableBytes, null)
        // Unmeasured image operating points retain the old conservative reserve.
        // A lower value must be a separately reviewed, exact runtime/profile/encoder/context/
        // shape operating point backed by cold device measurements plus an explicit reserve.
        val baseline = if (shape.imageSizes.isEmpty()) coldTextBytes(profile)
            else checkNotNull(LocalFusionPolicy.requiredBytes(profile.id, LocalModelTask.VISION))
        val wire = if (profile.supportsImages) RustInferenceWorkerProfile.forCatalogId(profile.id)
            else RustInferenceModelAssets.nativeTextProfile(profile.id)
        val exactPoint = point != null && point.runtime == DirectHexagonRuntimePack.MANIFEST_SHA &&
            operatingPointProvenance(point.runtime) == TRIAL_MANIFEST &&
            point.device == "SM8750" && point.context == shape.context && shape.context == DirectHexagonPolicy.context(wire) &&
            point.encoder == DirectHexagonPolicy.visionBackend(wire, profile.supportsImages)
        val trial9B = exactPoint && profile.id == "ultra_quality" &&
            profile.files.first().sha256 == "03b74727a860a56338e042c4420bb3f04b2fec5734175f4cb9fa853daf52b7e8" &&
            shape.context == 2048 && shape.imageSizes.size == 1 && point!!.encoder == "CPU" && point.singleCpuImageQualified
        val cold = if (trial9B) 8960L * MIB else baseline
        // Authenticated live context only; no inferred model-byte/RAM credit and no stale-process reuse.
        val liveShapeEligible = profile.id != "ultra_quality" || shape.imageSizes.isEmpty() || trial9B
        val incremental = exactPoint && authenticatedResident && liveShapeEligible && cold > 2560L * MIB
        // Exact SM8750/R9 Orca trial: 858 input/512 output tokens, 2045 memory
        // samples, minimum available 1821073408 bytes; 1-GiB abort guard not crossed.
        // Cold admission still charges every expanded byte. No stale-owner credit,
        // other-model reduction, image authority or output>512 graduation follows.
        val orcaLive = incremental && profile.id == DirectOrcaPreparation.PROFILE &&
            shape.context == 2048 && shape.imageSizes.isEmpty() && shape.maxOutputTokens <= 512 && point!!.encoder.isEmpty()

        // The R9 runtime, its 2560-MiB generic floor, and its Orca floor cannot bind this manifest.
        // Each r10 reduction is a distinct exact warm shape; no field can promote a cold load,
        // another model revision, a larger prompt/output, or a different image shape.
        val r10BaseCompletionLive = profile.id == R10_BASE_COMPLETION.profileId &&
            exactR10TextPoint(profile, wire, shape, authenticatedResident, point, R10_BASE_COMPLETION) &&
            shape.imageSizes.isEmpty() && !profile.supportsImages && point!!.encoder.isEmpty()
        val short = R10_SHORT_TEXT[profile.id]
        val measured = R10_TEXT[profile.id]
        val r10TextLive = measured != null &&
            exactR10TextPoint(profile, wire, shape, authenticatedResident, point, measured) && shape.imageSizes.isEmpty() &&
            (short == null || shape.maxOutputTokens == measured.outputTokens) &&
            if (profile.supportsImages) point!!.encoder == "CPU" else point!!.encoder.isEmpty()
        val r10ShortLive = short != null &&
            exactR10TextPoint(profile, wire, shape, authenticatedResident, point, short) && shape.imageSizes.isEmpty() &&
            !profile.supportsImages && point!!.encoder.isEmpty()
        val measuredImage = if (profile.id == R10_ULTRA_IMAGE.profileId) R10_ULTRA_IMAGE else R10_IMAGE
        val r10ImageLive = authenticatedResident && profile.id == measuredImage.profileId &&
            profile.revision == measuredImage.revision && shape.context == measuredImage.context &&
            shape.context == DirectHexagonPolicy.context(wire) && shape.maxOutputTokens <= measuredImage.outputTokens &&
            shape.imageSizes == listOf(measuredImage.imageEdge to measuredImage.imageEdge) &&
            shape.textPromptUpperBound != null && shape.textPromptUpperBound <= measuredImage.promptUpperBound &&
            point != null && point.runtime == R10_RUNTIME && R10_RUNTIME == DirectHexagonRuntimePack.MANIFEST_SHA &&
            point.device == "SM8750" && point.context == measuredImage.context && point.encoder == measuredImage.encoder &&
            point.encoder == DirectHexagonPolicy.visionBackend(wire, true)
        val reserve = when {
            r10BaseCompletionLive -> R10_BASE_COMPLETION.reserveBytes
            r10ShortLive -> checkNotNull(short).reserveBytes
            r10TextLive -> checkNotNull(measured).reserveBytes
            r10ImageLive -> measuredImage.reserveBytes
            else -> null
        }
        val required = reserve ?: if (orcaLive) 2048L * MIB else if (incremental) 2560L * MIB else cold
        val scope = if (r10BaseCompletionLive) ReserveScope.SCOPED_R10_BASE_COMPLETION_LIVE
            else if (r10ShortLive) ReserveScope.SCOPED_R10_SHORT_TEXT_LIVE
            else if (r10TextLive) ReserveScope.SCOPED_R10_R5_TEXT_LIVE
            else if (r10ImageLive) ReserveScope.SCOPED_R10_CATALOG_IMAGE_LIVE
            else if (orcaLive) ReserveScope.QA_R9_ORCA_TEXT_LIVE else if (incremental) ReserveScope.QA_R8_LIVE_INCREMENTAL
            else if (trial9B) ReserveScope.SCOPED_R9_CPU_SINGLE_PHOTO_COLD else ReserveScope.BASELINE_COLD
        return Decision(if (checkNotNull(resources.availableBytes) >= required) Reason.READY else Reason.INSUFFICIENT_MEMORY,
            resources.availableBytes, required, scope)
    }
}
