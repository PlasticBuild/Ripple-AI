package com.plasticbuild.ripple

/**
 * Native generation budget for a visible local answer. Thinking permits a longer answer;
 * it does not enable or display the private reasoning channel. Its explicit captured policy
 * applies only at visible ANSWER/FINAL call sites, and mere tool hints must not reduce it.
 * Internal decisions and callers without a visible Thinking policy keep their default.
 * Ordinary character-limited answers still preserve the existing structured-prompt guard.
 * The new higher allowance is conservatively fitted to the concrete text context. Native
 * exact token admission remains authoritative; a baseline request may still not fit.
 * Primary visible replies now retain typed finish reasons for bounded continuation.
 * Their captured character preference guides each segment; accepted aggregate text is not clipped.
 * Utilities and internal decisions retain their existing strict budgets and display policy.
 */
internal object LocalReplyTokenBudget {
    const val DEFAULT = 256 // LocalVisionRuntime.DEFAULT_OUTPUT_TOKENS
    const val THINKING = 1024 // Existing Kotlin/Rust request ceiling; context limits are unchanged.
    private const val NPU_MAX = 512 // Both concrete Qualcomm NPU engines retain their existing limit.
    private const val TEXT_CONTEXT = 4096 // Pinned Rust ModelProfile::context_tokens default.
    private const val TEMPLATE_RESERVE = 256L
    private const val MESSAGE_RESERVE = 24L
    private const val NATIVE_CONTEXT_MARGIN = 8L // Pinned typed_prompt_fits_context admission.
    private const val MARGIN = 32
    private val PROTOCOL = Regex("ripple_[a-z]", RegexOption.IGNORE_CASE)

    fun forCharacters(limit: Int): Int = minOf(DEFAULT, (limit + 1) / 2 + MARGIN)

    fun forRequest(policy: LocalReplyPolicy?, internalDecision: Boolean, nativePrompt: String): Int {
        if (internalDecision) return DEFAULT
        if (policy?.thinking == true) return THINKING
        val limit = policy?.maxCharacters ?: return DEFAULT
        if (PROTOCOL.containsMatchIn(nativePrompt)) return DEFAULT
        return forCharacters(limit)
    }

    /** Only the new Thinking allowance is adapted. Legacy utility budgets keep strict validation. */
    fun forConcreteBackend(requested: Int, backend: RustInferenceWorkerBackend): Int {
        require(requested in 1..THINKING)
        return if (requested == THINKING && backend == RustInferenceWorkerBackend.QUALCOMM_NPU) NPU_MAX else requested
    }

    /** Must receive the exact native system/messages, after prompt and model/backend selection. */
    fun forConcreteRequest(requested: Int, profile: RustInferenceWorkerProfile,
        backend: RustInferenceWorkerBackend, system: String, messages: List<LocalVisionMessage>): Int {
        require(requested in 1..THINKING)
        if (requested != THINKING) return requested
        // The LiteRT SDK uses its packaged default KV size. Its 4,096 prefill-count
        // guard is not proof of compiled prompt-plus-output capacity. Preserve the old
        // Thinking allowance until that exact managed model/runtime is qualified.
        if (profile == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) return DEFAULT
        // Expanded image tokens depend on tiling/projector preprocessing. The old 256 is
        // safer than treating the retrieval heuristic's 1,024/image as a proven bound.
        if (messages.any { it.images.isNotEmpty() }) return DEFAULT
        val available = contextTokens(profile, backend).toLong() - textPromptUpperBound(system, messages) - NATIVE_CONTEXT_MARGIN
        val fitted = available.coerceIn(DEFAULT.toLong(), THINKING.toLong()).toInt()
        return minOf(forConcreteBackend(requested, backend), fitted)
    }

    /** Mirror known Rust/GenieX contexts only; LiteRT's compiled context is unverified. */
    fun contextTokens(profile: RustInferenceWorkerProfile, backend: RustInferenceWorkerBackend): Int {
        require(profile != RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) { "LiteRT compiled context is not verified." }
        return when {
            backend == RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON -> DirectHexagonPolicy.context(profile)
            backend == RustInferenceWorkerBackend.QUALCOMM_NPU && profile == RustInferenceWorkerProfile.QWEN35_TEXT ->
                RustInferenceNpuPolicy.CONTEXT
            profile == RustInferenceWorkerProfile.MINICPM3 -> 1024
            profile in setOf(RustInferenceWorkerProfile.TINYLLAMA, RustInferenceWorkerProfile.MOBILEVLM,
                RustInferenceWorkerProfile.ORCAMINI3) -> 2048
            else -> TEXT_CONTEXT
        }
    }

    /** UTF-8 bytes conservatively cover text tokens; pinned-template framing gets extra headroom. */
    fun textPromptUpperBound(system: String, messages: List<LocalVisionMessage>): Long =
        system.toByteArray(Charsets.UTF_8).size.toLong() +
            messages.sumOf { it.text.toByteArray(Charsets.UTF_8).size.toLong() } +
            TEMPLATE_RESERVE + MESSAGE_RESERVE * (messages.size.toLong() + 1L)
}

/** Applies only at the visible local ANSWER/FINAL boundary, after the complete output guard. */
internal data class LocalReplyPolicy(val maxCharacters: Int?, val thinking: Boolean = false) {
    init {
        require(maxCharacters == null || maxCharacters in LocalReplyLimitPreferences.MIN_LIMIT..LocalReplyLimitPreferences.MAX_LIMIT)
        require(!thinking || maxCharacters == null)
    }

    fun instructions(): String = maxCharacters?.let {
        "Keep the final plain-language answer within $it Unicode characters. Use concise, complete sentences and finish the answer. " +
            "For requested lists or plans, fit every requested item in the budget; shorten each item and omit introductions. " +
            "Keep required structured tool requests complete and unchanged."
    }.orEmpty()

    /** Do not cut JSON, tool records, markup or fenced code into a different executable record. */
    fun apply(answer: String): String {
        val limit = maxCharacters ?: return answer
        if (structured(answer) || answer.codePointCount(0, answer.length) <= limit) return answer
        val boundedPrefix = answer.substring(0, answer.offsetByCodePoints(0, limit))
        val clippedList = LIST_ITEM.containsMatchIn(boundedPrefix)
        val completePrefix = answer.substring(0, answer.offsetByCodePoints(0, limit - if (clippedList) 1 else 0)).trimEnd()
        val sentence = SENTENCE.findAll(completePrefix).lastOrNull { match ->
            val lineStart = completePrefix.lastIndexOf('\n', match.range.first) + 1
            !NUMBERED_MARKER.matches(completePrefix.substring(lineStart, match.range.first + 1))
        }?.range?.last?.plus(1)
        if (sentence != null && sentence >= completePrefix.length / 2) {
            val retained = completePrefix.substring(0, sentence).trimEnd()
            return retained + if (clippedList) "…" else ""
        }
        val end = answer.offsetByCodePoints(0, limit - 1) // Incomplete text still reserves an ellipsis.
        val prefix = answer.substring(0, end).trimEnd()
        val minimum = prefix.length / 2
        val word = prefix.indexOfLast(Char::isWhitespace)
        val boundary = if (word >= minimum) word else prefix.length
        return prefix.substring(0, boundary).trimEnd() + "…"
    }

    private fun structured(answer: String): Boolean {
        val start = answer.trimStart()
        return start.startsWith('{') || start.startsWith('[') || start.startsWith('<') || start.startsWith("```")
    }

    private companion object {
        val SENTENCE = Regex("[.!?。！？](?:[\\\"'’”)]?)(?=\\s|$)")
        val LIST_ITEM = Regex("(?m)^[ \t]*(?:[0-9]+[.)]|[-*+])(?:[ \t]+|$)")
        val NUMBERED_MARKER = Regex("[ \t]*[0-9]+[.]")
    }
}
