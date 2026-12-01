package com.plasticbuild.ripple

/** Ephemeral UTF-16 selection offsets. Text and IME composition remain owned by the actual editor. */
internal data class ChatComposerSelection(val start: Int = 0, val end: Int = start) {
    fun clamped(textLength: Int): ChatComposerSelection {
        require(textLength >= 0)
        val safeStart = start.coerceIn(0, textLength)
        val safeEnd = end.coerceIn(0, textLength)
        return if (safeStart == start && safeEnd == end) this else ChatComposerSelection(safeStart, safeEnd)
    }
}
