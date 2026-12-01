package com.plasticbuild.ripple

import com.plasticbuild.ripple.data.Snapshot
import java.time.Instant

/** Stable source numbering follows the user's selected capture order, never model-generated labels. */
internal object SnapshotQuestion {
    fun draft(previous: String, question: String, sources: List<Snapshot>): String {
        require(question.isNotBlank() && sources.size in 1..6 && sources.map { it.id }.distinct().size == sources.size)
        require(sources.all { it.deletedAt == null })
        val references = sources.mapIndexed { index, source ->
            "[Capture ${index + 1}] ${Instant.ofEpochMilli(source.capturedAt)}; snapshot ${source.id}"
        }.joinToString("\n")
        val text = listOf(previous.trim(), question.trim(),
            "Use the attached captures as reference material. Cite [Capture N] when referring to them.\n$references")
            .filter(String::isNotBlank).joinToString("\n\n")
        require(text.length <= 16000) { "The draft is full. Send or shorten it before adding this question." }
        return text
    }
}
