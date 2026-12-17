/* PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple

import java.util.Collections
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Value-only screenshot coordinates. No bitmap, reader, Activity or capture owner is retained. */
internal data class CaptureTableBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerY: Float get() = (top + bottom) * .5f
    internal fun valid(): Boolean = listOf(left, top, right, bottom).all { it.isFinite() && it in 0f..1_000_000f } &&
        right > left && bottom > top
}

/** The text is never trimmed, normalized, corrected or deduplicated. Confidence is optional provenance. */
internal data class CaptureTableWord(
    val text: String,
    val bounds: CaptureTableBounds,
    val confidence: Float = Float.NaN,
)

internal enum class CaptureTableIssue {
    EMPTY, INPUT_LIMIT, INVALID_INPUT, SINGLE_ROW, SINGLE_COLUMN, SPARSE_COLUMN,
    AMBIGUOUS_ROWS, AMBIGUOUS_COLUMNS, OVERLAPPING_WORDS, MERGED_OR_WRAPPED, MULTILINE_TEXT, RTL, SELECTION_EDGE, LOW_CONFIDENCE_NUMERIC, NUMERIC_UNRESOLVED,
}

internal enum class CaptureTableFormat { TSV, CSV, MARKDOWN }

/** sourceIndices refer to originalWords, including repeated identical values. Empty cells have no indices. */
internal data class CaptureTableCell(val text: String, val sourceIndices: List<Int>)

internal class CaptureTableResult internal constructor(
    val rows: List<List<CaptureTableCell>>,
    val originalWords: List<CaptureTableWord>,
    val sourceWordCount: Int,
    val issues: Set<CaptureTableIssue>,
) {
    val columnCount: Int get() = rows.firstOrNull()?.size ?: 0
    val canExport: Boolean get() = rows.isNotEmpty() && columnCount >= 2 &&
        CaptureTableIssue.INPUT_LIMIT !in issues && CaptureTableIssue.INVALID_INPUT !in issues
    val reviewRequired: Boolean get() = issues.isNotEmpty()

    /** Source-token view for review, not a claim about inferred inter-word whitespace or reading order. */
    val originalText: String get() = originalWords.joinToString("\n") { it.text }

    /** The selection owner may mark whole accepted words which intersect its crop boundary. */
    fun withIssue(issue: CaptureTableIssue): CaptureTableResult = CaptureTableResult(
        rows, originalWords, sourceWordCount, Collections.unmodifiableSet(LinkedHashSet(issues).apply { add(issue) }),
    )

    /** CSV-style field quoting also applies to TSV: tabs, quotes and embedded CR/LF round-trip. */
    fun export(format: CaptureTableFormat): String {
        check(canExport) { "No bounded table candidate to export" }
        return when (format) {
            CaptureTableFormat.CSV -> delimited(',')
            CaptureTableFormat.TSV -> delimited('\t')
            CaptureTableFormat.MARKDOWN -> buildString {
                // OCR alone does not identify a header. Keep every source row as data.
                append(List(columnCount) { "" }.joinToString(" | ", "| ", " |\n"))
                append(List(columnCount) { "---" }.joinToString(" | ", "| ", " |\n"))
                rows.forEach { row -> append(row.joinToString(" | ", "| ", " |\n") { markdown(it.text) }) }
            }
        }
    }

    private fun delimited(separator: Char): String = rows.joinToString("\r\n") { row ->
        row.joinToString(separator.toString()) { cell ->
            val text = cell.text
            val quote = text.any { it == separator || it == '"' || it == '\r' || it == '\n' } ||
                text.firstOrNull()?.isWhitespace() == true || text.lastOrNull()?.isWhitespace() == true
            if (quote) "\"${text.replace("\"", "\"\"")}\"" else text
        }
    }

    private fun markdown(text: String): String = buildString {
        var index = 0
        while (index < text.length) {
            when (val char = text[index++]) {
                '\r' -> { if (index < text.length && text[index] == '\n') index++; append("<br>") }
                '\n' -> append("<br>")
                '\t' -> append("&#9;")
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '\\', '|', '`', '*', '_', '[', ']', '{', '}', '(', ')', '#', '+', '-', '.', '!', '~', '$' -> {
                    append('\\'); append(char)
                }
                else -> append(char)
            }
        }
    }
}

/**
 * A conservative geometric suggestion, not a second OCR engine or semantic table recognizer.
 * Rows use vertical alignment; columns need repeated left OR right edges, so numeric right-aligned
 * columns and empty cells retain their position. Unsupported layouts are visible review issues.
 * Runtime is bounded by MAX_WORDS/MAX_ROWS/MAX_COLUMNS; overflow refuses export, never truncates it.
 */
internal object CaptureTable {
    const val MAX_WORDS = 2048
    const val MAX_ROWS = 128
    const val MAX_COLUMNS = 32
    const val MAX_CHARACTERS = 131_072

    /** Adapter for the existing accepted CopyOcr result. Does not read the screenshot or run OCR. */
    fun fromOcrWords(words: List<OcrWord>): CaptureTableResult {
        if (words.size > MAX_WORDS) return refused(CaptureTableIssue.INPUT_LIMIT, words.size)
        val values = ArrayList<CaptureTableWord>(words.size)
        for (word in words) {
            val text = word.text() ?: return refused(CaptureTableIssue.INVALID_INPUT, words.size)
            val box = word.bounds() ?: return refused(CaptureTableIssue.INVALID_INPUT, words.size)
            values += CaptureTableWord(text, CaptureTableBounds(box.left, box.top, box.right, box.bottom), word.confidence())
        }
        return assemble(values)
    }

    fun assemble(words: List<CaptureTableWord>): CaptureTableResult {
        if (words.isEmpty()) return refused(CaptureTableIssue.EMPTY, 0)
        if (words.size > MAX_WORDS || words.sumOf { it.text.length.toLong() } > MAX_CHARACTERS) {
            return refused(CaptureTableIssue.INPUT_LIMIT, words.size)
        }
        val source = frozen(words)
        if (source.any { !it.bounds.valid() || it.text.isEmpty() }) {
            return CaptureTableResult(emptyList(), source, words.size, setOf(CaptureTableIssue.INVALID_INPUT))
        }
        val issues = linkedSetOf<CaptureTableIssue>()
        if (source.any { '\r' in it.text || '\n' in it.text }) issues += CaptureTableIssue.MULTILINE_TEXT
        if (source.any { rtl(it.text) }) issues += CaptureTableIssue.RTL
        val height = median(source.map { it.bounds.height })
        if (source.any { it.bounds.height > height * 1.8f }) issues += CaptureTableIssue.MERGED_OR_WRAPPED

        val lines = ArrayList<Line>()
        val indexed = source.mapIndexed { index, word -> Indexed(index, word) }
        for (word in indexed.sortedWith(compareBy<Indexed> { it.word.bounds.centerY }
            .thenBy { it.word.bounds.left }.thenBy { it.index })) {
            val box = word.word.bounds
            val matches = lines.filter { line ->
                abs(line.center - box.centerY) <= min(line.height, box.height) * .55f &&
                    min(line.bottom, box.bottom) > max(line.top, box.top)
            }
            if (matches.size > 1) issues += CaptureTableIssue.AMBIGUOUS_ROWS
            val line = matches.minByOrNull { abs(it.center - box.centerY) }
            if (line == null) {
                if (lines.size == MAX_ROWS) return refused(CaptureTableIssue.INPUT_LIMIT, source.size, source)
                lines += Line(mutableListOf(word))
            } else line.words += word
        }
        lines.sortBy { it.center }
        if (lines.any { line ->
                line.words.maxOf { it.word.bounds.centerY } - line.words.minOf { it.word.bounds.centerY } > height * .6f
            }) issues += CaptureTableIssue.AMBIGUOUS_ROWS
        if (lines.size == 1) issues += CaptureTableIssue.SINGLE_ROW

        val runs = ArrayList<Run>()
        lines.forEachIndexed { row, line ->
            val ordered = line.words.sortedWith(compareBy<Indexed> { it.word.bounds.left }.thenBy { it.index })
            var current = mutableListOf<Indexed>()
            var right = Float.NEGATIVE_INFINITY
            for (word in ordered) {
                val box = word.word.bounds
                if (current.isNotEmpty() && box.left < right) issues += CaptureTableIssue.OVERLAPPING_WORDS
                if (current.isNotEmpty() && box.left - right > height * .9f) {
                    runs += Run(row, frozen(current)); current = mutableListOf(); right = Float.NEGATIVE_INFINITY
                }
                current += word; right = max(right, box.right)
            }
            if (current.isNotEmpty()) runs += Run(row, frozen(current))
        }

        val columnRuns = splitAtRepeatedColumns(runs, height)
        // A centered quantity can lie fully inside a wider heading without
        // sharing either edge. Require repeated aligned digits and a unique
        // containing heading. Never move or synthesize an OCR word.
        val headings = columnRuns.filter { it.row == 0 && it.words.size == 1 &&
            it.words.single().word.text.all(Char::isLetter) }
        val numericRuns = columnRuns.filter { it.row > 0 && it.words.size == 1 &&
            it.words.single().word.text.all(Char::isDigit) }
        val centered = numericRuns.groupBy { value ->
            headings.singleOrNull { value.left >= it.left && value.right <= it.right }
        }.filter { (heading, values) ->
            heading != null && values.size >= 2 && values.distinctBy { it.row }.size == values.size &&
                values.maxOf { (it.left + it.right) / 2f } - values.minOf { (it.left + it.right) / 2f } <= height * .65f &&
                values.all { abs(it.left + it.right - heading.left - heading.right) <= height }
        }
        val columns = ArrayList<Column>()
        val alignment = max(2f, height * .65f)
        for (run in columnRuns) {
            val matches = columns.filter { column ->
                column.distance(run) <= alignment || centered[column.runs.first()]?.contains(run) == true
            }
            if (matches.size > 1) issues += CaptureTableIssue.AMBIGUOUS_COLUMNS
            val available = matches.filter { column -> column.runs.none { it.row == run.row } }
            if (available.size != matches.size) issues += CaptureTableIssue.AMBIGUOUS_COLUMNS
            val column = available.minByOrNull { it.distance(run) }
            if (column == null) {
                if (columns.size == MAX_COLUMNS) return refused(CaptureTableIssue.INPUT_LIMIT, source.size, source)
                columns += Column(mutableListOf(run))
            } else column.runs += run
        }
        columns.sortBy { it.left }
        if (columns.size < 2) issues += CaptureTableIssue.SINGLE_COLUMN
        if (columns.any { it.runs.size < 2 }) issues += CaptureTableIssue.SPARSE_COLUMN

        // Do not present a cell stretching over another inferred column as a known merged cell.
        columns.forEachIndexed { index, column ->
            if (column.runs.any { column.distance(it) > alignment &&
                    !(it === column.runs.first() && centered[it]?.size == column.runs.size - 1) }) issues += CaptureTableIssue.AMBIGUOUS_COLUMNS
            val next = columns.getOrNull(index + 1)
            if (next != null && column.runs.any { it.right > next.left + alignment }) {
                issues += CaptureTableIssue.MERGED_OR_WRAPPED
            }
            if (next != null && next.left - column.left <= alignment) issues += CaptureTableIssue.AMBIGUOUS_COLUMNS
        }
        val populated = lines.indices.map { row -> columns.indices.filter { col -> columns[col].runs.any { it.row == row } } }
        // A short one-cell continuation can also be a sparse row; preserve it, but do not silently
        // combine it with a preceding row or claim wrapped-cell reconstruction.
        populated.forEachIndexed { row, cells ->
            if (columns.size >= 2 && cells.size == 1 &&
                (populated.getOrNull(row - 1)?.contains(cells[0]) == true ||
                    populated.getOrNull(row + 1)?.contains(cells[0]) == true)) {
                issues += CaptureTableIssue.MERGED_OR_WRAPPED
            }
        }
        val grid = lines.indices.map { row ->
            frozen(columns.map { column ->
                val tokens = column.runs.filter { it.row == row }.flatMap { it.words }
                CaptureTableCell(join(tokens), frozen(tokens.map { it.index }))
            })
        }
        // Repetition is data: every source position appears exactly once, including equal strings.
        check(grid.flatMap { row -> row.flatMap { it.sourceIndices } }.sorted() == source.indices.toList())
        return CaptureTableResult(frozen(grid), source, source.size, Collections.unmodifiableSet(issues))
    }

    /**
     * A wide label can leave a smaller gap than ordinary words in two neighboring cells.
     * Only whole runs on OTHER rows may support splitting that label run. Internal words
     * of an ordinary multiword cell cannot corroborate one another. Ambiguous partitions
     * retain the original runs and their review issues; no value or source token is added.
     */
    private fun splitAtRepeatedColumns(runs: List<Run>, height: Float): List<Run> {
        val alignment = max(2f, height * .65f)
        val minimumGap = max(2f, height * .2f)
        var remaining = 131_072 // Bound optional evidence comparisons across the entire input.
        var exhausted = false
        val resolved = ArrayList<Run>(runs.size)
        for (run in runs) {
            val size = run.words.size
            // Large prose runs are never searched for exponentially many partitions.
            if (size !in 2..32) { resolved += run; continue }
            val checked = Array(size) { BooleanArray(size + 1) }
            val candidates = Array(size) { arrayOfNulls<Run>(size + 1) }
            fun supported(start: Int, end: Int): Run? {
                if (checked[start][end]) return candidates[start][end]
                checked[start][end] = true
                val first = run.words[start].word.bounds
                val last = run.words[end - 1].word.bounds
                val lower = if (start == 0) Float.NEGATIVE_INFINITY else {
                    val previous = run.words[start - 1].word.bounds
                    if (first.left - previous.right < minimumGap) return null
                    (previous.right + first.left) * .5f
                }
                val upper = if (end == size) Float.POSITIVE_INFINITY else {
                    val next = run.words[end].word.bounds
                    if (next.left - last.right < minimumGap) return null
                    (last.right + next.left) * .5f
                }
                val part = Run(run.row, frozen(run.words.subList(start, end)))
                val left = ArrayList<Run>()
                val right = ArrayList<Run>()
                for (other in runs) {
                    if (--remaining < 0) { exhausted = true; return null }
                    if (other.row == run.row || other.left < lower || other.right > upper) continue
                    if (abs(other.left - part.left) <= alignment) left += other
                    if (abs(other.right - part.right) <= alignment) right += other
                }
                fun repeated(values: List<Run>, edge: (Run) -> Float): Boolean =
                    values.size >= 2 && values.map { it.row }.distinct().size == values.size &&
                        values.maxOf { edge(it) } - values.minOf { edge(it) } <= alignment
                if (!repeated(left) { it.left } && !repeated(right) { it.right }) return null
                candidates[start][end] = part
                return part
            }
            // Dynamic programming stores at most two paths per word boundary. Two means
            // ambiguity, rather than choosing the partition that happens to be visited first.
            val memo = arrayOfNulls<List<List<Run>>>(size + 1)
            memo[size] = listOf(emptyList())
            fun paths(start: Int): List<List<Run>> {
                memo[start]?.let { return it }
                val found = ArrayList<List<Run>>(2)
                for (end in start + 1..size) {
                    if (exhausted) break
                    if (start == 0 && end == size) continue // A split needs at least two cells.
                    val part = supported(start, end) ?: continue
                    for (tail in paths(end)) {
                        found += listOf(part) + tail
                        if (found.size == 2) break
                    }
                    if (found.size == 2 || exhausted) break
                }
                return found.also { memo[start] = it }
            }
            val possibilities = paths(0)
            if (exhausted) return runs // No partial repair when the optional work budget ends.
            if (possibilities.size == 1) resolved += possibilities.single() else resolved += run
        }
        return resolved
    }

    private data class Indexed(val index: Int, val word: CaptureTableWord)
    private class Line(val words: MutableList<Indexed>) {
        val center: Float get() = median(words.map { it.word.bounds.centerY })
        val height: Float get() = median(words.map { it.word.bounds.height })
        val top: Float get() = words.minOf { it.word.bounds.top }
        val bottom: Float get() = words.maxOf { it.word.bounds.bottom }
    }
    private data class Run(val row: Int, val words: List<Indexed>) {
        val left: Float = words.minOf { it.word.bounds.left }
        val right: Float = words.maxOf { it.word.bounds.right }
    }
    private class Column(val runs: MutableList<Run>) {
        val left: Float get() = median(runs.map { it.left })
        private val right: Float get() = median(runs.map { it.right })
        fun distance(run: Run): Float = min(abs(run.left - left), abs(run.right - right))
    }
    private fun median(values: List<Float>): Float {
        val sorted = values.sorted(); val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) * .5f
    }
    private fun <T> frozen(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
    private fun refused(issue: CaptureTableIssue, count: Int, source: List<CaptureTableWord> = emptyList()) =
        CaptureTableResult(emptyList(), source, count, setOf(issue))

    private fun rtl(text: String): Boolean {
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset); offset += Character.charCount(cp)
            when (Character.getDirectionality(cp)) {
                Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
                Character.DIRECTIONALITY_RIGHT_TO_LEFT_EMBEDDING, Character.DIRECTIONALITY_RIGHT_TO_LEFT_OVERRIDE,
                Character.DIRECTIONALITY_RIGHT_TO_LEFT_ISOLATE -> return true
            }
        }
        return false
    }

    private fun join(words: List<Indexed>): String = buildString {
        var previous: String? = null
        for (word in words) {
            val text = word.word.text
            val before = previous
            if (before != null && space(before, text)) append(' ')
            append(text); previous = text
        }
    }
    // Match the existing CopyOcr CJK boundary convention without normalizing the source strings.
    private fun space(previous: String, next: String): Boolean {
        val left = previous.codePointBefore(previous.length); val right = next.codePointAt(0)
        if (Character.isWhitespace(left) || Character.isWhitespace(right)) return false
        if (cjk(left) && (cjk(right) || cjkPunctuation(right) || asciiIn(right, ",.!?;:"))) return false
        if (cjk(right) && (cjkPunctuation(left) || asciiIn(left, "([{\"") ||
                previous.codePointCount(0, previous.length) == 1 && asciiIn(left, ",.!?;:"))) return false
        return true
    }
    private fun asciiIn(cp: Int, chars: String): Boolean = cp in 0..127 && chars.indexOf(cp.toChar()) >= 0
    private fun cjk(cp: Int): Boolean = when (Character.UnicodeScript.of(cp)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        else -> cp == 0x30fc || cp == 0xff70 || cp == 0x3099 || cp == 0x309a
    }
    private fun cjkPunctuation(cp: Int): Boolean = cp in 0x3000..0x303f || cp in 0xff00..0xff65
}
