package com.plasticbuild.ripple

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Explicit TABLE suggestion only. Never changes ordinary OCR admission or invents a cell value. */
internal object CaptureTableNumericRecovery {
    const val MIN_DIGIT_CONFIDENCE = .35f
    const val MIN_ANCHOR_CONFIDENCE = .75f
    data class Evidence(val primaryLatinAnchors: List<CaptureTableWord>, val rejectedDigits: List<CaptureTableWord>,
        val complete: Boolean)
    data class Result(val table: CaptureTableResult, val recovered: List<CaptureTableWord>, val unresolved: Int)
    private data class Cell(val row: Int, val column: Int, val word: CaptureTableWord)
    private val unsafe = setOf(CaptureTableIssue.INPUT_LIMIT, CaptureTableIssue.INVALID_INPUT,
        CaptureTableIssue.AMBIGUOUS_ROWS, CaptureTableIssue.AMBIGUOUS_COLUMNS, CaptureTableIssue.OVERLAPPING_WORDS,
        CaptureTableIssue.MERGED_OR_WRAPPED, CaptureTableIssue.MULTILINE_TEXT, CaptureTableIssue.RTL)

    fun suggest(base: CaptureTableResult, evidence: Evidence, selection: CaptureTableBounds): Result {
        fun contained(word: CaptureTableWord) = selection.valid() && word.bounds.valid() &&
            word.bounds.left >= selection.left && word.bounds.top >= selection.top &&
            word.bounds.right <= selection.right && word.bounds.bottom <= selection.bottom
        val digits = evidence.rejectedDigits.filter(::contained)
        fun refused() = Result(if (digits.isNotEmpty())
            base.withIssue(CaptureTableIssue.NUMERIC_UNRESOLVED) else base, emptyList(), digits.size)
        if (digits.isEmpty()) return refused()
        if (!evidence.complete || digits.size > 64 || evidence.primaryLatinAnchors.size > 2048 ||
            !base.canExport || base.rows.size < 3 || base.columnCount !in 3..8 || base.issues.any { it in unsafe }) return refused()
        val primary = evidence.primaryLatinAnchors.filter(::contained).toSet()
        fun anchor(row: Int, column: Int): CaptureTableWord? {
            val indices = base.rows[row][column].sourceIndices
            if (indices.size != 1) return null
            val word = base.originalWords[indices.single()]
            return word.takeIf { it in primary && it.bounds.valid() && it.confidence.isFinite() &&
                it.confidence in MIN_ANCHOR_CONFIDENCE..1f && it.text.length in 2..64 &&
                it.text.codePoints().allMatch { cp -> Character.isLetter(cp) &&
                    Character.UnicodeScript.of(cp) == Character.UnicodeScript.LATIN } }
        }
        fun aligned(a: CaptureTableBounds, b: CaptureTableBounds): Boolean {
            val small = min(a.height, b.height); val large = max(a.height, b.height)
            return small >= large * .55f && small <= large &&
                min(a.bottom, b.bottom) - max(a.top, b.top) >= small * .80f &&
                abs(a.centerY - b.centerY) <= large * .25f
        }
        fun columnAligned(a: CaptureTableBounds, b: CaptureTableBounds): Boolean =
            min(abs(a.left - b.left), abs(a.right - b.right)) <= max(a.height, b.height) * .65f
        fun singleDigit(word: CaptureTableWord) = word.text.length == 1 && word.text[0] in '0'..'9' && word.bounds.valid()
        val acceptedBoxes = base.originalWords.map { it.bounds }
        fun overlapsAccepted(box: CaptureTableBounds) = acceptedBoxes.any {
            min(it.right, box.right) > max(it.left, box.left) && min(it.bottom, box.bottom) > max(it.top, box.top)
        }
        val candidates = ArrayList<Cell>()
        for (row in base.rows.indices) for (column in 1 until base.columnCount - 1) {
            if (base.rows[row][column].sourceIndices.isNotEmpty()) continue
            val left = anchor(row, column - 1) ?: continue
            val right = anchor(row, column + 1) ?: continue
            if (!aligned(left.bounds, right.bounds)) continue
            // The same pass must supply stable flanking text columns on at least three rows.
            val support = base.rows.indices.filter { other ->
                val l = anchor(other, column - 1); val r = anchor(other, column + 1)
                l != null && r != null && aligned(l.bounds, r.bounds) &&
                    columnAligned(left.bounds, l.bounds) && columnAligned(right.bounds, r.bounds)
            }
            if (support.size < 3) continue
            // Include weak/zero observations in the conflict pool; never select the prettier of two guesses.
            val pool = digits.filter { singleDigit(it) && it.bounds.left >= left.bounds.right &&
                it.bounds.right <= right.bounds.left && aligned(left.bounds, it.bounds) && aligned(right.bounds, it.bounds) }
            if (pool.size != 1) continue
            val digit = pool.single()
            if (!digit.confidence.isFinite() || digit.confidence !in MIN_DIGIT_CONFIDENCE..1f ||
                digit.bounds.width < 2 || digit.bounds.height < 3 ||
                digit.bounds.width / digit.bounds.height !in .20f..1.25f || overlapsAccepted(digit.bounds)) continue
            val columnAnchor = support.any { other -> other != row && anchor(other, column)?.let {
                columnAligned(it.bounds, digit.bounds) && (it.bounds.bottom <= digit.bounds.top || it.bounds.top >= digit.bounds.bottom)
            } == true }
            if (columnAnchor) candidates += Cell(row, column, digit)
        }
        if (candidates.groupBy { it.word }.values.any { cells -> cells.map { it.row to it.column }.distinct().size > 1 }) return refused()
        // At least two distinct rows independently support the same empty numeric column.
        val recoverable = candidates.groupBy { it.column }.values.filter { group -> group.map { it.row }.distinct().size >= 2 }
            .flatten().distinctBy { it.row to it.column }
        if (recoverable.isEmpty()) return refused()
        val recovered = recoverable.map { it.word }.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        for (i in recovered.indices) for (j in i + 1 until recovered.size) {
            val a = recovered[i].bounds; val b = recovered[j].bounds
            if (min(a.right, b.right) > max(a.left, b.left) && min(a.bottom, b.bottom) > max(a.top, b.top)) return refused()
        }
        val combined = CaptureTable.assemble(base.originalWords + recovered)
        if (combined.rows.size != base.rows.size || combined.columnCount != base.columnCount || combined.issues.any { it in unsafe }) return refused()
        // No original accepted value, sparse position or source index may move/change when digits are added.
        for (row in base.rows.indices) for (column in 0 until base.columnCount) {
            val old = base.rows[row][column]; val new = combined.rows[row][column]
            if (old.sourceIndices != new.sourceIndices.filter { it < base.originalWords.size } ||
                old.sourceIndices.isNotEmpty() && old.text != new.text) return refused()
        }
        var table = combined.withIssue(CaptureTableIssue.LOW_CONFIDENCE_NUMERIC)
        val unresolved = digits.size - recovered.size
        if (unresolved > 0) table = table.withIssue(CaptureTableIssue.NUMERIC_UNRESOLVED)
        return Result(table, java.util.Collections.unmodifiableList(recovered), unresolved)
    }
}
