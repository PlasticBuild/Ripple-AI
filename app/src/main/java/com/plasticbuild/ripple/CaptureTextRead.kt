package com.plasticbuild.ripple

import com.plasticbuild.ripple.ui.components.TextNode

/** Metadata travels with the accepted words, never with another settings read or bitmap copy. */
internal data class CaptureTextRead(
    val nodes: List<TextNode>,
    val reader: String,
    val profile: String,
    val elapsedMillis: Long,
    val inputWidth: Int,
    val inputHeight: Int,
    val stages: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val tableEvidence: CopyOcr.TableEvidence? = null,
    val mathEvidence: CopyOcr.MathEvidence? = null,
) {
    companion object { val Unavailable = CaptureTextRead(emptyList(), "Unavailable", "", 0, 0, 0) }
}
