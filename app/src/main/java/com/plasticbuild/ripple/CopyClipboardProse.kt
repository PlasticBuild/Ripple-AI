package com.plasticbuild.ripple

/** Reflow only high-confidence English prose wraps. Clipboard export is the sole caller. */
internal object CopyClipboardProse {
    private val connective = Regex("""\s(?:and|or|the|to|for|of|with|from|by|on|that|a|an)$""", RegexOption.IGNORE_CASE)
    private val continuation = Regex("""^[a-z][a-z'-]*[,.!?]?(?:\s|$)""")
    private val layoutMarker = Regex("""^\s*(?:[•●▪*–—>-]|~~~|\(?(?:\d+|[a-zA-Z])[.)]\s)|[\t|;{}=`]| {2,}""")

    // Keep a URL, drive path or SQL clause separate even when it ends in a common word.
    private val structuredLine = Regex("""^(?:[a-z][a-z0-9+.-]*://|[a-z]:[\\/]|select\s+.+\s+from$)""", RegexOption.IGNORE_CASE)

    fun reflow(value: String): String {
        if ('\n' !in value) return value
        val separator = if ("\r\n" in value) "\r\n" else "\n"
        if (separator.length == 2 && value.replace(separator, "").any { it == '\r' || it == '\n' }) return value
        if (separator.length == 1 && '\r' in value) return value
        val lines = value.split(separator)
        if (lines.any { layoutMarker.containsMatchIn(it) }) return value
        return buildString(value.length) {
            lines.forEachIndexed { index, line ->
                if (index > 0) {
                    val previous = lines[index - 1]
                    val softWrap = line.firstOrNull()?.isLowerCase() == true && previous.length >= 30 &&
                        previous.firstOrNull()?.isLetter() == true &&
                        connective.containsMatchIn(previous) && !structuredLine.containsMatchIn(previous) &&
                        continuation.containsMatchIn(line)
                    append(if (softWrap) " " else separator)
                }
                append(line)
            }
        }
    }
}
