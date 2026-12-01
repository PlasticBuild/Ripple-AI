package com.plasticbuild.ripple

import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.abs

/** Experimental routing hint only. No OCR, model, bitmap, text reconstruction or clipboard access. */
internal object FragmentedMathRouting {
    /** No raw strings escape this helper. The existing caller keeps its accepted-only fallback. */
    data class Match(val elevatedFragments: Int, val operatorFragments: Int, val hasRelation: Boolean)

    private val exponent = Regex("[0-9⁰¹²³⁴⁵⁶⁷⁸⁹]{1,2}")
    private val variable = Regex("[A-Za-z]")
    private val relation = Regex("[A-Za-z]?[=≈≃≤≥≠∝][A-Za-z]?")
    private val binary = setOf("+", "-", "−", "×", "*", "·", "/")
    private val identifiers = Regex("[\\p{L}]+")
    private val forbiddenWords = setOf("is", "it", "of", "to", "in", "on", "or", "an", "as", "at", "we",
        "by", "be", "do", "no", "my", "he", "us", "if", "ok")
    private val code = Regex("https?://|www\\.|mailto:|@|==|!=|=>|->|&&|\\|\\||:=|\\+=|-=|\\*\\*|//|[`{};#]", RegexOption.IGNORE_CASE)

    /**
     * Only a whole, compact, same-primary-pass cluster may supply this hint. Missing base letters are
     * not invented. Three raised numeric fragments plus a lower binary operator can be sufficient;
     * with two raised fragments, both a binary operator and a relation are required.
     */
    fun match(read: CaptureTextRead, area: Rect): Match? {
        val evidence = read.mathEvidence ?: return null
        if (!evidence.primaryCompleted || !evidence.complete || read.inputWidth <= 0 || read.inputHeight <= 0 ||
            evidence.inputWidth != read.inputWidth || evidence.inputHeight != read.inputHeight ||
            area.left < 0 || area.top < 0 || area.right > read.inputWidth || area.bottom > read.inputHeight ||
            area.width() < 2 || area.height() < 3) return null
        fun overlaps(left: Float, top: Float, right: Float, bottom: Float) =
            right > area.left && left < area.right && bottom > area.top && top < area.bottom
        fun valid(box: RectF) = box.left.isFinite() && box.top.isFinite() && box.right.isFinite() && box.bottom.isFinite() &&
            box.left >= 0 && box.top >= 0 && box.right <= read.inputWidth && box.bottom <= read.inputHeight &&
            box.width() > 0 && box.height() > 0
        // Preserve the existing area membership and clipped-word rule, including center-outside words.
        val accepted = read.nodes.flatMap { it.words }
        if (accepted.any { word -> word.bounds.let { box -> valid(box) &&
                overlaps(box.left, box.top, box.right, box.bottom) &&
                (box.left < area.left || box.top < area.top || box.right > area.right || box.bottom > area.bottom) } }) return null
        val plain = CopyOcr.selectionText(accepted.filter { word -> word.bounds.let { box -> valid(box) &&
            box.centerX() >= area.left && box.centerX() < area.right && box.centerY() >= area.top && box.centerY() < area.bottom } })
        if (plain.length > 64 || code.containsMatchIn(plain) || identifiers.findAll(plain).any {
                it.value.length > 2 || it.value.lowercase() in forbiddenWords
            } || plain.any { !it.isLetterOrDigit() && !it.isWhitespace() &&
                it !in "+−-*/^_=≈≃≤≥≠∝().,|⁰¹²³⁴⁵⁶⁷⁸⁹ⁿ₀₁₂₃₄₅₆₇₈₉" }) return null

        val lines = evidence.primaryLines.filter {
            overlaps(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat())
        }
        if (lines.size !in 4..12 || lines.any { it.clipped || it.left < area.left || it.top < area.top ||
                it.right > area.right || it.bottom > area.bottom || !it.confidence.isFinite() }) return null
        val powers = ArrayList<CopyOcr.MathLine>()
        val operators = ArrayList<CopyOcr.MathLine>()
        val variables = ArrayList<CopyOcr.MathLine>()
        var hasRelation = false
        var hasBinary = false
        for (line in lines) {
            val token = line.text.trim().replace(Regex("\\s+"), "")
            when {
                exponent.matches(token) && line.confidence in .75f..1f -> powers.add(line)
                (token in binary || relation.matches(token)) && line.confidence in .40f..1f -> {
                    operators.add(line)
                    hasBinary = hasBinary || token in binary
                    hasRelation = hasRelation || relation.matches(token)
                }
                variable.matches(token) && line.confidence in .60f..1f -> variables.add(line)
                else -> return null // Never drop prose, prices, dates, code, buttons or weak conflicting lines.
            }
        }
        if (powers.size !in 2..8 || operators.size !in 1..4 || variables.size > 4 || !hasBinary ||
            powers.size < 3 && !hasRelation) return null
        fun height(line: CopyOcr.MathLine) = (line.bottom - line.top).toFloat()
        fun centerX(line: CopyOcr.MathLine) = (line.left.toFloat() + line.right) / 2f
        fun centerY(line: CopyOcr.MathLine) = (line.top.toFloat() + line.bottom) / 2f
        fun median(values: List<Float>): Float = values.sorted().let {
            if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2f
        }
        val powerHeight = median(powers.map(::height))
        val baselineHeight = median(operators.map(::height))
        val baselineY = median(operators.map(::centerY))
        if (powerHeight / baselineHeight !in .35f.. .85f ||
            powers.maxOf { it.top } - powers.minOf { it.top } > .35f * powerHeight) return null
        if (powers.any { height(it) / powerHeight !in .65f..1.45f ||
                it.right - it.left > 1.5f * height(it) ||
                (baselineY - centerY(it)) / powerHeight !in .55f..1.65f }) return null
        val ordered = powers.sortedBy(::centerX)
        if (ordered.zipWithNext().any { (left, right) ->
                left.right >= right.left || (centerX(right) - centerX(left)) / powerHeight !in 1.25f..8f }) return null
        if ((operators + variables).any { height(it) / powerHeight !in 1.18f..2.8f ||
                abs(centerY(it) - baselineY) > .40f * baselineHeight }) return null
        if (operators.any { centerX(it) <= centerX(ordered.first()) || centerX(it) >= centerX(ordered.last()) }) return null
        // A separately read base variable may sit immediately before its raised exponent.
        if (variables.any { base -> ordered.none { power ->
                (power.left - base.right) / powerHeight in -.35f..1.2f && centerX(base) < centerX(power)
            } }) return null
        // At least one actual binary glyph must fit between adjacent raised fragments.
        if (operators.none { op -> op.text.trim() in binary && ordered.zipWithNext().any { (left, right) ->
                op.left >= left.right && op.right <= right.left } }) return null
        val clusterWidth = lines.maxOf { it.right } - lines.minOf { it.left }
        val clusterHeight = lines.maxOf { it.bottom } - lines.minOf { it.top }
        if (clusterWidth < 2f * baselineHeight || area.width() > 2f * clusterWidth ||
            area.height() > 3f * clusterHeight) return null
        return Match(powers.size, operators.size, hasRelation)
    }
}
