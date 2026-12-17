package com.plasticbuild.ripple

/** Reflow only high-confidence English prose wraps. Clipboard export is the sole caller. */
internal object CopyClipboardProse {
    private val connective = Regex("""\b(?:and|or|the|to|for|of|with|from|by|on|that|a|an)$""", RegexOption.IGNORE_CASE)
    private val continuation = Regex("""^[a-z][a-z'-]*(?:\s|[,.!?]|$)""")
    private val layoutMarker = Regex("""^\s*(?:[•●▪*–—>-]|\(?\d+[.)]\s)|[\t|;{}=`]| {2,}""")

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
                        connective.containsMatchIn(previous) &&
                        continuation.containsMatchIn(line)
                    append(if (softWrap) " " else separator)
                }
                append(line)
            }
        }
    }
}
