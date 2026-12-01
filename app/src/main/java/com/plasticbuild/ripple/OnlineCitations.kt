package com.plasticbuild.ripple

/** Bind model citation labels to retrieved records, never to a URL invented by a model.
 * This establishes provenance, not whether a source actually proves a particular claim.
 */
internal object OnlineCitations {
    private val marker = Regex("\\[S([0-9]{1,9})]")
    private fun tickRunEnd(line: String, start: Int): Int {
        var end = start
        while (end < line.length && line[end] == '`') end++
        return end
    }
    private fun closingTicks(line: String, start: Int, count: Int): Int {
        var next = line.indexOf('`', start)
        while (next >= 0) {
            val end = tickRunEnd(line, next)
            if (end - next == count) return next
            next = line.indexOf('`', end)
        }
        return -1
    }
    fun bind(text: String, records: List<OnlineEvidenceRecord>): String {
        val links = if (OnlineEvidence.validate(records)) records.associateBy { it.id } else emptyMap()
        val out = StringBuilder(text.length)
        var offset = 0
        var fence: Char? = null
        var fenceSize = 0
        var inlineTicks = 0
        for (line in text.splitToSequence('\n')) {
            if (offset > 0) out.append('\n')
            offset++
            val trimmed = line.trimStart(' ')
            val spaces = line.length - trimmed.length
            val first = trimmed.firstOrNull()
            val run = if (first == '`' || first == '~') trimmed.takeWhile { it == first }.length else 0
            if (fence != null) {
                out.append(line)
                if (spaces <= 3 && first == fence && run >= fenceSize && trimmed.drop(run).isBlank()) fence = null
                continue
            }
            if (inlineTicks == 0 && spaces <= 3 && run >= 3) { fence = first; fenceSize = run; out.append(line); continue }
            if (inlineTicks == 0 && (spaces >= 4 || line.startsWith('\t'))) { out.append(line); continue }
            var i = 0
            while (i < line.length) {
                if (inlineTicks > 0) {
                    val closing = closingTicks(line, i, inlineTicks)
                    if (closing < 0) { out.append(line, i, line.length); break }
                    out.append(line, i, closing + inlineTicks); i = closing + inlineTicks; inlineTicks = 0; continue
                }
                if (line[i] == '\\' && i + 1 < line.length) { out.append(line, i, i + 2); i += 2; continue }
                if (line[i] == '`') {
                    val ticks = tickRunEnd(line, i) - i
                    val closing = closingTicks(line, i + ticks, ticks)
                    val end = if (closing < 0) line.length.also { inlineTicks = ticks } else closing + ticks
                    out.append(line, i, end); i = end; continue
                }
                val found = marker.matchAt(line, i)
                if (found != null) {
                    var end = found.range.last + 1
                    // Replace a model-supplied citation destination as a unit, including nested
                    // parentheses. An unknown ID must not leave an attacker-selected clickable URL.
                    if (end < line.length && line[end] == '(') {
                        var depth = 1; end++
                        while (end < line.length && depth > 0) {
                            if (line[end] == '\\' && end + 1 < line.length) { end += 2; continue }
                            if (line[end] == '(') depth++ else if (line[end] == ')') depth--
                            end++
                        }
                    }
                    links["S${found.groupValues[1]}"]?.let { out.append("[${it.id}](<${it.url}>)") }
                    i = end
                } else { out.append(line[i]); i++ }
            }
        }
        return out.toString()
    }
}
