package com.plasticbuild.ripple

import android.graphics.Rect
import android.graphics.RectF

/** Local value/geometry routing only. No recognition, model, clipboard, settings or capture owner. */
internal object AutomaticCaptureCopy {
    enum class Kind { TEXT, TABLE, FORMULA }
    /** FORMULA keeps the exact ordinary OCR text for unavailable/failed recognition. */
    data class Selection(val kind: Kind, val text: String)

    enum class AreaKind { TEXT, TABLE, FORMULA, NONE }
    /** text is exact ACCEPTED OCR only, including when FORMULA has no accepted fallback. */
    data class AreaSelection(val kind: AreaKind, val text: String, val formulaArea: Rect? = null,
        val unverifiedNumericEvidence: Boolean = false)

    /** One cached original-coordinate scan, never assisted text, another scan or raw-text fallback. */
    fun prepareArea(read: CaptureTextRead, area: Rect): AreaSelection {
        if (read.inputWidth <= 0 || read.inputHeight <= 0 || area.left < 0 || area.top < 0 ||
            area.right > read.inputWidth || area.bottom > read.inputHeight || area.width() < 2 || area.height() < 3)
            return AreaSelection(AreaKind.NONE, "")
        fun valid(box: RectF) = box.left.isFinite() && box.top.isFinite() && box.right.isFinite() &&
            box.bottom.isFinite() && box.left >= 0 && box.top >= 0 && box.right <= read.inputWidth &&
            box.bottom <= read.inputHeight && box.right > box.left && box.bottom > box.top
        fun overlaps(left: Int, top: Int, right: Int, bottom: Int) = right > area.left && left < area.right &&
            bottom > area.top && top < area.bottom
        val selected = read.nodes.flatMap { it.words }.filter { word -> valid(word.bounds) &&
            word.bounds.centerX() >= area.left && word.bounds.centerX() < area.right &&
            word.bounds.centerY() >= area.top && word.bounds.centerY() < area.bottom }
        val plain = CopyOcr.selectionText(selected)
        val numeric = read.tableEvidence?.let { evidence -> !evidence.complete || evidence.rejectedDigits.any {
            overlaps(it.left, it.top, it.right, it.bottom)
        } } ?: false
        val fallback = AreaSelection(if (plain.isBlank()) AreaKind.NONE else AreaKind.TEXT, plain,
            unverifiedNumericEvidence = numeric)
        if (read.nodes.any { node -> node.words.any { word ->
                val box = word.bounds
                valid(box) && box.right > area.left && box.left < area.right &&
                    box.bottom > area.top && box.top < area.bottom &&
                    (box.left < area.left || box.top < area.top || box.right > area.right || box.bottom > area.bottom)
            } }) return fallback
        val accepted = prepare(selected)
        if (accepted.kind == Kind.TABLE)
            return if (numeric) fallback else AreaSelection(AreaKind.TABLE, accepted.text)
        if (accepted.kind == Kind.FORMULA)
            return AreaSelection(AreaKind.FORMULA, plain, Rect(area), numeric)

        val evidence = read.mathEvidence ?: return fallback
        if (!evidence.primaryCompleted || !evidence.complete || evidence.inputWidth != read.inputWidth ||
            evidence.inputHeight != read.inputHeight) return fallback
        fun fragmentedFallback(): AreaSelection =
            if (FragmentedMathRouting.match(read, area) != null)
                AreaSelection(AreaKind.FORMULA, plain, Rect(area), numeric)
            else fallback
        // A single whole primary line must explain this region; nearby prose/conflicts cannot disappear.
        val lines = evidence.primaryLines.filter { overlaps(it.left, it.top, it.right, it.bottom) }
        if (lines.size != 1) return fragmentedFallback()
        val line = lines.single()
        if (line.clipped || line.left < area.left || line.top < area.top || line.right > area.right ||
            line.bottom > area.bottom || !line.confidence.isFinite() || line.confidence !in .60f..1f ||
            code.containsMatchIn(line.text) || !formula(line.text, line.text.trim().split(Regex("\\s+")).size)) return fallback
        if (selected.any { it.bounds.left < line.left || it.bounds.top < line.top || it.bounds.right > line.right ||
                it.bounds.bottom > line.bottom } || code.containsMatchIn(plain) || identifiers.findAll(plain).any {
                val value = it.value.lowercase(); value in prose || value.length > 2 && value !in functions
            }) return fallback
        return AreaSelection(AreaKind.FORMULA, plain, Rect(area), numeric)
    }

    private val scalar = Regex("[+\\-−]?[\\p{Sc}]?\\s*(?:\\d{1,3}(?:[ ,]\\d{3})+|\\d+)(?:[.,]\\d+)?%?")
    private val code = Regex("(?:https?://|www\\.|mailto:|[\\p{L}\\p{N}._%+-]+@[\\p{L}\\p{N}.-]+|==|!=|=>|->|&&|\\|\\||:=|\\+=|-=|\\*\\*|//|[`{};#])|\\b(?:class|function|def|return|const|var|let|import|SELECT|WHERE|print|if|else|for|while)\\b", RegexOption.IGNORE_CASE)
    private val identifiers = Regex("[\\p{L}]+")
    private val functions = setOf("sin", "cos", "tan", "cot", "sec", "csc", "log", "ln", "lim", "sqrt", "exp", "min", "max", "mod", "arcsin", "arccos", "arctan")
    private val prose = setOf("is", "it", "of", "to", "in", "on", "or", "an", "as", "at", "we", "by", "be", "do", "no", "my", "he", "us")
    private val binary = Regex("[\\p{L}\\p{N})]\\s*[+*/^−-]\\s*[\\p{L}\\p{N}(]")
    private val date = Regex("\\b\\d{1,4}[-/]\\d{1,2}[-/]\\d{1,4}\\b")
    private val mathFunction = Regex("\\b(?:sin|cos|tan|cot|sec|csc|log|ln|lim|sqrt|exp)\\s*\\(", RegexOption.IGNORE_CASE)
    private val strongSymbols = "∫∮∑∏√∛∜∂∇"
    private val powers = "⁰¹²³⁴⁵⁶⁷⁸⁹ⁿ₀₁₂₃₄₅₆₇₈₉"

    /** Selected words must be the accepted original screenshot-coordinate words, not display boxes. */
    fun prepare(selectedWords: List<OcrWord>): Selection {
        val snapshot = selectedWords.toList()
        val plain = CopyOcr.selectionText(snapshot)
        val fallback = Selection(Kind.TEXT, plain)
        if (snapshot.isEmpty() || snapshot.size > CaptureTable.MAX_WORDS ||
            plain.length > CaptureTable.MAX_CHARACTERS || code.containsMatchIn(plain)) return fallback
        val words = try {
            snapshot.map { word ->
                val value = word.text() ?: return fallback
                val box = word.bounds() ?: return fallback
                CaptureTableWord(value, CaptureTableBounds(box.left, box.top, box.right, box.bottom), word.confidence())
            }
        } catch (_: RuntimeException) { return fallback }
        if (words.any { it.text.isEmpty() || !it.bounds.valid() }) return fallback

        // canExport alone permits warned/ambiguous layouts. Automatic copy must not.
        // Scalar cells on independent rows distinguish a data grid from ordinary prose columns.
        val table = CaptureTable.assemble(words)
        if (table.canExport && table.issues.isEmpty() && table.rows.size >= 3 &&
            table.columnCount >= 2 && table.rows.count { row -> row.any { scalar.matches(it.text) } } >= 2 &&
            table.rows.flatten().all { cell -> shortCell(cell.text) }) {
            return Selection(Kind.TABLE, table.export(CaptureTableFormat.TSV))
        }
        return if (formula(plain, words.size)) Selection(Kind.FORMULA, plain) else fallback
    }

    private fun shortCell(text: String): Boolean = text.isEmpty() ||
        (text.length <= 64 && text.split(Regex("\\s+")).size <= 4 &&
            (scalar.matches(text) || text.none { it in ".!?=<>[]" }))

    private fun formula(text: String, words: Int): Boolean {
        if (text.length !in 2..512 || words > 96 || text.count { it == '\n' } > 3 || date.containsMatchIn(text)) return false
        // A recognizer is not a math detector. Reject prose, paths and code rather than
        // running the optional model on arbitrary text and mistaking output for evidence.
        if (identifiers.findAll(text).any { match ->
                val value = match.value.lowercase()
                value in prose || value.length > 2 && value !in functions
            }) return false
        if (text.any { !it.isLetterOrDigit() && !it.isWhitespace() &&
                it !in "+−-*/^_=≈≃≤≥≠∝().,|" && it !in strongSymbols && it !in powers && it != '∞' }) return false
        var depth = 0
        for (char in text) {
            if (char == '(' && ++depth > 8) return false
            if (char == ')' && --depth < 0) return false
        }
        if (depth != 0) return false
        if (text.any { it in strongSymbols } && text.any { it.isLetterOrDigit() }) return true
        val relation = text.indexOfFirst { it in "=≈≃≤≥≠∝" }
        if (relation <= 0 || relation == text.lastIndex || text.count { it in "=≈≃≤≥≠∝" } != 1) return false
        if (text.any { it in powers }) return true
        // A lone ASCII assignment (x=2, result=a+b) is ambiguous with ordinary code.
        // A mathematical left-hand expression/function provides the extra evidence.
        val left = text.substring(0, relation)
        return binary.containsMatchIn(left) || mathFunction.containsMatchIn(left)
    }
}
