package com.plasticbuild.ripple

/** Expanded, eager F32 MLA cache. This is a manual admission estimate, not an OOM guarantee. */
internal object MiniCpm3MemoryBudget {
    const val contextTokens = 1024L
    const val kvBytesPerToken = 62L * 40L * (96L + 64L) * 4L
    const val kvBytes = kvBytesPerToken * contextTokens
    const val weightBytes = 2_469_791_584L
    // One eager attention-score matrix plus separate allocator/model working reserve.
    const val attentionScratchBytes = 40L * contextTokens * contextTokens * 4L
    const val workspaceMiB = 2048L
    private const val MiB = 1024L * 1024L
    private fun ceilMiB(bytes: Long) = (bytes + MiB - 1) / MiB
    val minimumMiB = ceilMiB(weightBytes) + ceilMiB(kvBytes) + ceilMiB(attentionScratchBytes) + workspaceMiB
}
