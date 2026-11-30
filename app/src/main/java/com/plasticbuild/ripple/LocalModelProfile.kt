package com.plasticbuild.ripple

/** Pinned local packs. Capabilities and labels do not promise measured speed or accuracy. */
class LocalModelProfile internal constructor(
    val id: String, val title: String, val summary: String, val source: String,
    val revision: String, internal val directoryName: String, internal val files: List<LocalModelFile>,
    val modelName: String, val optionalLarge: Boolean = false, val minimumMemoryMiB: Long? = null,
    val supportsImages: Boolean = true, val automaticEligible: Boolean = true,
    internal val preserveHiddenSelection: Boolean = true,
    /** Managed only from Developer options; never listed in setup, ordinary pickers or the settings assistant. */
    internal val developerOnly: Boolean = false,
) {
    val totalBytes: Long get() = files.sumOf { it.size }
    val megabytes: Long get() = (totalBytes + 999_999) / 1_000_000
}

internal object LocalModelCatalog {
    private fun file(repository: String, revision: String, name: String, size: Long, sha: String) =
        LocalModelFile(name, size, sha, "https://huggingface.co/$repository/resolve/$revision/$name")
    val quality = LocalModelProfile("quality", "Balanced", "A compact Qwen model for chat and photos; accuracy depends on the task.",
        "Qwen3.5-0.8B · Q4_K_M + F16 vision projector · unsloth/Qwen3.5-0.8B-GGUF · Apache 2.0",
        LocalModelManager.REVISION, LocalModelManager.REVISION, listOf(
            file("unsloth/Qwen3.5-0.8B-GGUF", LocalModelManager.REVISION, "Qwen3.5-0.8B-Q4_K_M.gguf", 532517120L, "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517"),
            file("unsloth/Qwen3.5-0.8B-GGUF", LocalModelManager.REVISION, "mmproj-F16.gguf", 204987232L, "56e4c6cfe73b0c82e3e82bc518d7591997e61d81f723fc41a586f4fa69ea2453")), "Qwen3.5-0.8B")
    // Build 73: both LFM2.5 packs are retired to storage-only tombstones. Their
    // download IDs never name another model; LFM3-VL-2B and Qwen3.5-2B replace them.
    private const val BALANCED_REVISION = "1abed04b6fe71314d8c446a1371c03d7c332266d"
    /** Storage-only tombstone: exact old pack identity for accounting/removal, never active admission. */
    val balanced = LocalModelProfile("balanced", "Fast", "The smallest current pack for simple chat and photo questions; results can miss details.",
        "Liquid AI LFM2.5-VL-450M · Q8 chat + vision · LiquidAI/LFM2.5-VL-450M-GGUF · LFM Open License v1.0",
        BALANCED_REVISION, "balanced-$BALANCED_REVISION", listOf(
            file("LiquidAI/LFM2.5-VL-450M-GGUF", BALANCED_REVISION, "LFM2.5-VL-450M-Q8_0.gguf", 379219104L, "263aca93039e22140d55e046831c700c796affa8143d7638581c488a30c712bc"),
            file("LiquidAI/LFM2.5-VL-450M-GGUF", BALANCED_REVISION, "mmproj-LFM2.5-VL-450m-Q8_0.gguf", 102815168L, "ebfc428baa37efad8bae93864f914b2634a09009f91ad59f974fe1a1565d8561")), "LFM2.5-VL-450M",
        automaticEligible = false)
    private const val HIGH_QUALITY_REVISION = "6f730e9a2c454e8af9adc29db58e638e01e5957f"
    /** Storage-only tombstone: exact old pack identity for accounting/removal, never active admission. */
    val highQuality = LocalModelProfile("high_quality", "Quality", "A 3B chat and photo model in the standard download; needs more free memory.",
        "Liquid AI LFM2.5-VL-3B · Q4_K_M chat + Q8_0 vision projector · LiquidAI/LFM2.5-VL-3B-GGUF · LFM Open License v1.0",
        HIGH_QUALITY_REVISION, "high-quality-$HIGH_QUALITY_REVISION", listOf(
            file("LiquidAI/LFM2.5-VL-3B-GGUF", HIGH_QUALITY_REVISION, "LFM2.5-VL-3B-Q4_K_M.gguf", 1674455072L, "2436cf4bbac9a16e5dfc7799a140e583c2bc15958f4b24a391f8a8b10ecb8884"),
            file("LiquidAI/LFM2.5-VL-3B-GGUF", HIGH_QUALITY_REVISION, "mmproj-LFM2.5-VL-3B-Q8_0.gguf", 583109984L, "ecbbe7097f696dba67172738d79c9f01132cdb6c0b457606315e268df3d67e64")), "LFM2.5-VL-3B",
        minimumMemoryMiB = 4096, automaticEligible = false)
    private const val MAX_QUALITY_REVISION = "e87f176479d0855a907a41277aca2f8ee7a09523"
    val maxQuality = LocalModelProfile("max_quality", "High Quality", "Optional 4B chat and photo model. Photo requests need at least 10 GiB of available RAM; text has a separate memory check. Speed depends on the device and request.",
        "Qwen3.5-4B · Q4_K_M + F16 vision projector · unsloth/Qwen3.5-4B-GGUF · Apache 2.0",
        MAX_QUALITY_REVISION, "max-quality-$MAX_QUALITY_REVISION", listOf(
            file("unsloth/Qwen3.5-4B-GGUF", MAX_QUALITY_REVISION, "Qwen3.5-4B-Q4_K_M.gguf", 2740937888L, "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4"),
            file("unsloth/Qwen3.5-4B-GGUF", MAX_QUALITY_REVISION, "mmproj-F16.gguf", 672423616L, "cd88edcf8d031894960bb0c9c5b9b7e1fea6ebee02b9f7ce925a00d12891f864")), "Qwen3.5-4B", optionalLarge = true, minimumMemoryMiB = 5600)
    private const val ULTRA_QUALITY_REVISION = "3885219b6810b007914f3a7950a8d1b469d598a5"
    val ultraQuality = LocalModelProfile("ultra_quality", "Ultra Efficient 9B", "Optional lower-precision 9B chat and photo pack for the qualified Hexagon NPU on supported SM8750 phones. Its IQ2/IQ3 quantization is not supported by the Rust CPU or Vulkan loader. Text and photo memory checks remain separate. A larger model does not guarantee a better answer.",
        "Qwen3.5-9B · UD-IQ2_XXS + F16 vision projector · unsloth/Qwen3.5-9B-GGUF · Apache 2.0",
        ULTRA_QUALITY_REVISION, "ultra-quality-$ULTRA_QUALITY_REVISION", listOf(
            file("unsloth/Qwen3.5-9B-GGUF", ULTRA_QUALITY_REVISION, "Qwen3.5-9B-UD-IQ2_XXS.gguf", 3190613216L, "570ce2bbc92545cffbcb01df43cba59d86093dadc34c25da9f554d256bc70b91"),
            file("unsloth/Qwen3.5-9B-GGUF", ULTRA_QUALITY_REVISION, "mmproj-F16.gguf", 918166080L, "f70dc3509053962b0d0d3ee8a7eacebf5d60aa560cad78254ae8698516ae029f")), "Qwen3.5-9B", optionalLarge = true, minimumMemoryMiB = 6016)
    private const val QWEN35_Q5_REVISION = "4168f45a16a1290d65a4ec0fa312ae917a4c15d6"
    val qwen35Text = LocalModelProfile("qwen35_4b_q5_text", "Qwen3.5 4B Q5_K_M (text)",
        "Optional 4B text-only model with Q5_K_M weights. Photos are unavailable in this pack. Needs substantial free memory; speed depends on the device.",
        "Qwen/Qwen3.5-4B · bartowski/Qwen_Qwen3.5-4B-GGUF · Apache 2.0",
        QWEN35_Q5_REVISION, "qwen35-4b-q5-text-$QWEN35_Q5_REVISION", listOf(
            file("bartowski/Qwen_Qwen3.5-4B-GGUF", QWEN35_Q5_REVISION, "Qwen_Qwen3.5-4B-Q5_K_M.gguf",
                3443763168L, "21c4643259ce62ffd979848e5819ce03823fd9e9902279ab54cc0d572d83d33e")),
        "Qwen3.5-4B", optionalLarge = true, minimumMemoryMiB = 5600,
        supportsImages = false, automaticEligible = false, preserveHiddenSelection = false)
    val qwen35Q4Text = LocalModelProfile("qwen35_08b_q4_0_text", "Qwen3.5 0.8B Q4_0 (text)",
        "Optional text-only Qwen pack. Photos are unavailable. Select it manually; speed and backend availability depend on the device.",
        "Qwen3.5-0.8B · Q4_0 · unsloth/Qwen3.5-0.8B-GGUF · Apache 2.0",
        LocalModelManager.REVISION, "qwen35-08b-q4-0-text-${LocalModelManager.REVISION}", listOf(
            file("unsloth/Qwen3.5-0.8B-GGUF", LocalModelManager.REVISION, "Qwen3.5-0.8B-Q4_0.gguf",
                507154688L, "444406ddd926550c724ec18d5120a9d40ded44908a063b0e66e9a7e5464c652c")),
        "Qwen3.5-0.8B", optionalLarge = true, minimumMemoryMiB = 3072,
        supportsImages = false, automaticEligible = false, preserveHiddenSelection = false)
    /** Storage-only tombstone: exact old pack identity for accounting/removal, never active admission. */
    val liteRtGemma4Sm8750 = LocalModelProfile(LiteRtNpuPolicy.PROFILE_ID, "Gemma 4 E2B NPU (LiteRT-LM, text)",
        "Developer-only text pack for the official LiteRT-LM Qualcomm NPU provider on Snapdragon 8 Elite (SM8750). Photos, Thinking, Automatic and Fusion are unavailable. It uses the model's packaged sampling. Free-memory requirement is an estimate, not a speed or OOM guarantee.",
        "${LiteRtNpuPolicy.REPOSITORY} · apache-2.0 (model card tag)",
        LiteRtNpuPolicy.REVISION, LiteRtNpuPolicy.DIRECTORY, listOf(
            file(LiteRtNpuPolicy.REPOSITORY, LiteRtNpuPolicy.REVISION, LiteRtNpuPolicy.FILE, LiteRtNpuPolicy.BYTES, LiteRtNpuPolicy.SHA)),
        "Gemma 4 E2B LiteRT-LM SM8750", optionalLarge = true, minimumMemoryMiB = 4608,
        supportsImages = false, automaticEligible = false, preserveHiddenSelection = false, developerOnly = true)
    private const val LFM3_VL_REVISION = "1add221a5ea6c047fcf1eaaf2d247939d7cf8849"
    val lfm3Vl2b = LocalModelProfile("lfm3_vl_2b_q4", "LFM3 VL 2B", "A 2B Liquid chat and photo model on the newer LFM3 architecture, in the standard download. CPU and Vulkan backends; the NPU engines do not support this architecture. Speed depends on the device.",
        "Liquid AI LFM3-VL-2B · Q4_K_M + Q8_0 vision projector · LiquidAI/LFM3-VL-2B-GGUF · LFM Open License v1.0",
        LFM3_VL_REVISION, "lfm3-vl-2b-$LFM3_VL_REVISION", listOf(
            file("LiquidAI/LFM3-VL-2B-GGUF", LFM3_VL_REVISION, "LFM3-VL-2B-Q4_K_M.gguf", 1099627808L, "56dac2e192ff0d9ab8507f4f1aeb4aed0463449bbbefaac79497f041c95f21eb"),
            file("LiquidAI/LFM3-VL-2B-GGUF", LFM3_VL_REVISION, "mmproj-LFM3-VL-2B-Q8_0.gguf", 203031872L, "c5c5b58d544a18da919172d2d0368090ea1a4a351b6feb7f8a326a264a5918ab")), "LFM3-VL-2B",
        minimumMemoryMiB = 3400)
    private const val QWEN35_2B_REVISION = "f6d5376be1edb4d416d56da11e5397a961aca8ae"
    val qwen352b = LocalModelProfile("qwen35_2b_q4", "Qwen3.5 2B VL", "A 2B Qwen chat and photo model in the standard Q4_K_M + F16 layout, in the standard download. CPU and Vulkan backends; the NPU engines do not support this architecture. Speed depends on the device and request.",
        "Qwen3.5-2B · Q4_K_M + F16 vision projector · unsloth/Qwen3.5-2B-GGUF · Apache 2.0",
        QWEN35_2B_REVISION, "qwen35-2b-$QWEN35_2B_REVISION", listOf(
            file("unsloth/Qwen3.5-2B-GGUF", QWEN35_2B_REVISION, "Qwen3.5-2B-Q4_K_M.gguf", 1280835840L, "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223"),
            file("unsloth/Qwen3.5-2B-GGUF", QWEN35_2B_REVISION, "mmproj-F16.gguf", 668227264L, "7035e9cb8d7c6a9681d07eef9a364783e86ea4cd73faab2eabb4f43a101830c7")), "Qwen3.5-2B",
        minimumMemoryMiB = 4000)
    private const val BONSAI2_REVISION = "50ebba61be85e5be07e8083db468ace0fc1bac43"
    val bonsai2 = LocalModelProfile("bonsai2_4b_q2", "Bonsai 2 4B (ternary)", "Optional PrismML ternary 4B chat and photo model at Q2_0, derived from Qwen3.5-4B. Rust CPU and the Hexagon NPU on qualified SM8750 phones are supported; this engine has no Vulkan offload for Q2_0. Quality and speed depend on the device and request.",
        "PrismML Ternary-Bonsai-2-4B · Q2_0 + Q8_0 vision projector · prism-ml/Ternary-Bonsai-2-4B-gguf · Apache 2.0",
        BONSAI2_REVISION, "bonsai2-4b-$BONSAI2_REVISION", listOf(
            file("prism-ml/Ternary-Bonsai-2-4B-gguf", BONSAI2_REVISION, "Ternary-Bonsai-2-4B-Q2_0.gguf", 1212103520L, "64a5183b44921bdb5ac4a6f5f92007821d6ebe5c66997d3c147fd214ab9433d4"),
            file("prism-ml/Ternary-Bonsai-2-4B-gguf", BONSAI2_REVISION, "Ternary-Bonsai-2-4B-mmproj-Q8_0.gguf", 366894624L, "db939d5f9b7014137810205e91d05e5f54afd72b0b3af9d33bd7d82f7906a55d")), "Bonsai 2 4B",
        optionalLarge = true, minimumMemoryMiB = 3000)
    // Build 74: the retired LFM2.5-VL-3B Quality tier gets its LFM3 successor. Same
    // architecture, framing and metadata as the standard LFM3 VL pack at Q8_0, so it
    // shares that pack's wire profile; only the pinned weights differ.
    val lfm3Vl2bQ8 = LocalModelProfile("lfm3_vl_2b_q8", "LFM3 VL 2B Q8", "Optional 2B Liquid chat and photo model on the newer LFM3 architecture at the higher-fidelity Q8_0 quant. CPU and Vulkan backends; the NPU engines do not support this architecture. Speed depends on the device.",
        "Liquid AI LFM3-VL-2B · Q8_0 + Q8_0 vision projector · LiquidAI/LFM3-VL-2B-GGUF · LFM Open License v1.0",
        LFM3_VL_REVISION, "lfm3-vl-2b-q8-$LFM3_VL_REVISION", listOf(
            file("LiquidAI/LFM3-VL-2B-GGUF", LFM3_VL_REVISION, "LFM3-VL-2B-Q8_0.gguf", 1846238496L, "e138e54189a751d90ea8c0b236360490613ecd465d28d68fa6094d3db7fa6727"),
            file("LiquidAI/LFM3-VL-2B-GGUF", LFM3_VL_REVISION, "mmproj-LFM3-VL-2B-Q8_0.gguf", 203031872L, "c5c5b58d544a18da919172d2d0368090ea1a4a351b6feb7f8a326a264a5918ab")), "LFM3-VL-2B",
        optionalLarge = true, minimumMemoryMiB = 4300)
    // Stable IDs and directories preserve surviving installed packs. Display tiers
    // shift independently; a retired download ID must never name another model.
    val smallestProfile get() = quality
    // Default roles follow the final Build 76 phone measurements: Balanced is fastest/most
    // memory-efficient, Bonsai is the Fusion primary, High Quality is the mid-tier Hexagon
    // balance, and Ultra Efficient 9B is the largest complex-work option. No quality score is implied.
    val defaultModelIds = listOf("quality", "bonsai2_4b_q2", "max_quality", "ultra_quality")
    fun defaultModel(profile: LocalModelProfile): Boolean = profile.id in defaultModelIds
    // The ordinary two-pack setup covers Balanced + Bonsai. Other packs never download automatically.
    val standardProfiles = listOf(quality, bonsai2)
    val profiles = listOf(quality, bonsai2, maxQuality, ultraQuality, lfm3Vl2b, qwen352b,
        lfm3Vl2bQ8, qwen35Text, qwen35Q4Text) + OptionalTextModelCatalog.profiles
    /** Retired bytes remain recognizable until the user explicitly removes them. */
    val storageProfiles = profiles + listOf(liteRtGemma4Sm8750, balanced, highQuality)
    /** The standard download bundle. Since Build 60 this is no longer a Fusion requirement. */
    val requiredFusionIds: Set<String> get() = standardProfiles.map { it.id }.toSet()
    /**
     * Fusion picks one installed pack per request, including photo and vision tasks, so it routes only between
     * chat-and-photo packs that have an admission footprint in LocalFusionPolicy.
     * Text-only, imported and Qualcomm NPU (LiteRT-LM) packs cannot answer photo requests and stay manual choices.
     */
    const val MIN_FUSION_MODELS = 2
    val fusionCandidates: List<LocalModelProfile> get() = profiles.filter { it.automaticEligible && it.supportsImages && !it.developerOnly }
    // Generic catalog checks include all compatible packs; app callers pass the actual user toggle.
    fun fusionReady(installed: Set<String>, showOptional: Boolean = true): Boolean =
        fusionCandidates.count { (showOptional || defaultModel(it)) && it.id in installed } >= MIN_FUSION_MODELS
    /**
     * Build 60: all ordinary text-only packs, including the two earlier Qwen packs and the Private AI catalog,
     * are retired from ordinary model choices but retain their active GGUF identities.
     * The removed LiteRT and LFM2.5 packs exist only in storageProfiles for accounting and removal.
     */
    fun retiredFromChoices(profile: LocalModelProfile): Boolean =
        profile.id == qwen35Text.id || profile.id == qwen35Q4Text.id ||
            OptionalTextModelCatalog.profiles.any { it.id == profile.id }
    fun ordinaryChoice(profile: LocalModelProfile): Boolean = !profile.developerOnly && !retiredFromChoices(profile)
    fun migratedSelection(id: String?): String? = when (id) {
        "fast" -> smallestProfile.id
        "balanced" -> lfm3Vl2b.id
        "high_quality" -> qwen352b.id
        "text_mistral03_7b_q8", "text_mistral03_7b_q4" -> "text_mistral03_7b_q3kl"
        "text_orcamini3_7b_q5", "text_orcamini3_7b_q4" -> "text_orcamini3_7b_q3km"
        else -> id
    }
    fun profileForTitle(title: String): LocalModelProfile? = profiles.firstOrNull { it.title.equals(title.trim(), true) }
    fun requireProfile(id: String): LocalModelProfile = profiles.firstOrNull { it.id == id }
        ?: throw IllegalArgumentException("Unknown Local AI model choice")
    /** Removal/accounting only. Inference, selection and downloads must use requireProfile. */
    fun storageProfile(id: String): LocalModelProfile = storageProfiles.firstOrNull { it.id == id }
        ?: throw IllegalArgumentException("Unknown Local AI storage model")
}

/** Late completion/cancellation of an old download cannot label another model Ready. */
internal class LocalModelStatusTracker {
    private val mutable = kotlinx.coroutines.flow.MutableStateFlow(LocalModelStatus())
    val state: kotlinx.coroutines.flow.StateFlow<LocalModelStatus> = mutable
    private var generation = 0L
    @Synchronized fun begin(profile: LocalModelProfile): Long {
        generation++
        mutable.value = LocalModelStatus(totalBytes = profile.totalBytes, profileId = profile.id)
        return generation
    }
    @Synchronized fun publish(ticket: Long, value: LocalModelStatus): Boolean {
        if (generation != ticket || mutable.value.profileId != value.profileId) return false
        mutable.value = value
        return true
    }
    /** A single queue may preserve a changed selected profile without starting a new owner. */
    @Synchronized fun publishQueueSelection(ticket: Long, value: LocalModelStatus): Boolean {
        if (generation != ticket) return false
        mutable.value = value
        return true
    }
}
