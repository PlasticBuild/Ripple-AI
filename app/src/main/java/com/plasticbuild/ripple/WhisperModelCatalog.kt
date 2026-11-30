package com.plasticbuild.ripple

/** Official whisper.cpp quantized files, pinned to the upstream repository and LFS checksums. */
internal data class WhisperModelProfile(
    val id: String,
    val title: String,
    val parameters: String,
    val englishOnly: Boolean,
    val fileName: String,
    val bytes: Long,
    val sha256: String,
    val minimumAvailableMemory: Long = 0L,
    val bundled: Boolean = false,
    val quantization: String = "Q5_1",
) {
    val language: String get() = if (englishOnly) "en" else "auto"
    val url: String get() = "https://huggingface.co/ggerganov/whisper.cpp/resolve/${WhisperModelCatalog.REVISION}/$fileName"
    val sizeLabel: String get() = java.lang.String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)
    fun fileSpec() = LocalModelFile(fileName, bytes, sha256, url)
}

internal enum class WhisperLanguageMode(val language: String, val title: String) {
    ENGLISH("en", "English"), MULTILINGUAL("auto", "Multilingual");

    companion object {
        fun fromLanguage(language: String): WhisperLanguageMode? = entries.firstOrNull { it.language == language }
    }
}

/** One menu row per family. A multilingual-only model can also decode English explicitly. */
internal data class WhisperModelFamily(
    val id: String,
    val title: String,
    val technicalName: String,
    val englishProfileId: String,
    val multilingualProfileId: String,
    val description: String,
) {
    fun profile(mode: WhisperLanguageMode): WhisperModelProfile = requireNotNull(WhisperModelCatalog.profile(
        if (mode == WhisperLanguageMode.ENGLISH) englishProfileId else multilingualProfileId))
}

internal object WhisperModelCatalog {
    const val REVISION = "5359861c739e955e79d9a303bcbc70fb988958b1"
    const val DEFAULT_ID = "tiny.en"
    private const val MIB = 1024L * 1024L
    val profiles: List<WhisperModelProfile> = listOf(
        WhisperModelProfile("tiny.en", "Tiny · English", "39M parameters", true, "ggml-tiny.en-q5_1.bin", 32_166_155L,
            "c77c5766f1cef09b6b7d47f21b546cbddd4157886b3b5d6d4f709e91e66c7c2b", bundled = true),
        WhisperModelProfile("tiny", "Tiny · Multilingual", "39M parameters", false, "ggml-tiny-q5_1.bin", 32_152_673L,
            "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7"),
        WhisperModelProfile("base.en", "Base · English", "74M parameters", true, "ggml-base.en-q5_1.bin", 59_721_011L,
            "4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f", 512L * MIB),
        WhisperModelProfile("base", "Base · Multilingual", "74M parameters", false, "ggml-base-q5_1.bin", 59_707_625L,
            "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898", 512L * MIB),
        WhisperModelProfile("small.en", "Small · English", "244M parameters", true, "ggml-small.en-q5_1.bin", 190_098_681L,
            "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30", 1024L * MIB),
        WhisperModelProfile("small", "Small · Multilingual", "244M parameters", false, "ggml-small-q5_1.bin", 190_085_487L,
            "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", 1024L * MIB),
        WhisperModelProfile("medium.en", "Medium · English", "769M parameters", true, "ggml-medium.en-q5_0.bin", 539_225_533L,
            "76733e26ad8fe1c7a5bf7531a9d41917b2adc0f20f2e4f5531688a8c6cd88eb0", 3072L * MIB, quantization = "Q5_0"),
        WhisperModelProfile("medium", "Medium · Multilingual", "769M parameters", false, "ggml-medium-q5_0.bin", 539_212_467L,
            "19fea4b380c3a618ec4723c3eef2eb785ffba0d0538cf43f8f235e7b3b34220f", 3072L * MIB, quantization = "Q5_0"),
        WhisperModelProfile("large-v3-turbo", "Large-v3 Turbo · Multilingual", "809M parameters", false, "ggml-large-v3-turbo-q5_0.bin", 574_041_195L,
            "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2", 3072L * MIB, quantization = "Q5_0"),
    )
    val families: List<WhisperModelFamily> = listOf(
        WhisperModelFamily("tiny", "Small", "Whisper Tiny", "tiny.en", "tiny", "Smallest download and fastest option."),
        WhisperModelFamily("base", "Balanced", "Whisper Base", "base.en", "base", "A modest increase in size and processing time."),
        WhisperModelFamily("small", "Quality", "Whisper Small", "small.en", "small", "More capacity, with a larger download and slower recognition."),
        WhisperModelFamily("medium", "Advanced", "Whisper Medium", "medium.en", "medium", "Higher capacity; needs more free memory and can take substantially longer."),
        WhisperModelFamily("large-v3-turbo", "Turbo", "Whisper Large-v3 Turbo", "large-v3-turbo", "large-v3-turbo",
            "Higher capacity with fewer decoder layers than Large-v3. Speed and accuracy depend on the phone and speech."),
    )
    fun profile(id: String): WhisperModelProfile? = profiles.firstOrNull { it.id == id }
    fun familyForProfile(id: String): WhisperModelFamily? = families.firstOrNull {
        it.englishProfileId == id || it.multilingualProfileId == id
    }
    val bundled: WhisperModelProfile get() = profiles.single { it.bundled }
}
