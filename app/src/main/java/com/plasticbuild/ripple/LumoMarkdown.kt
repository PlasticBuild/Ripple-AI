package com.plasticbuild.ripple

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import java.net.URI
import java.net.URL

/**
 * A small native Markdown subset for streamed chat. It creates only text and explicit
 * HTTP(S) link annotations: no HTML, remote images, scripts, or automatic network work.
 * Incomplete inline markup stays readable until its closing delimiter arrives.
 */
internal fun lumoMarkdownText(value: String, linkColor: Color, onOpen: (String) -> Unit): AnnotatedString =
    LumoMarkdown(value.replace("\r\n", "\n"), linkColor, onOpen).render()

private class LumoMarkdown(private val source: String, private val linkColor: Color, private val onOpen: (String) -> Unit) {
    private val output = AnnotatedString.Builder()
    private val code = SpanStyle(fontFamily = FontFamily.Monospace, background = linkColor.copy(alpha = .09f))
    // Bound rescanning of malformed/unfinished delimiters, including streamed responses.
    private var work = source.length.toLong() * 12 + 1024

    fun render(): AnnotatedString {
        var position = 0
        var fence: Char? = null
        var fenceSize = 0
        var codeStart = 0
        while (position < source.length) {
            val newline = source.indexOf('\n', position)
            val end = if (newline < 0) source.length else newline
            val line = source.substring(position, end)
            val currentFence = fence
            if (currentFence != null) {
                val trimmed = line.trim()
                if (trimmed.length >= fenceSize && trimmed.all { it == currentFence }) {
                    if (output.length > codeStart) output.addStyle(code, codeStart, output.length)
                    fence = null
                } else {
                    output.append(line)
                    if (newline >= 0) output.append('\n')
                }
            } else {
                val opener = fencePattern.matchEntire(line)
                if (opener != null) {
                    fence = opener.groupValues[1][0]
                    fenceSize = opener.groupValues[1].length
                    codeStart = output.length
                } else {
                    renderLine(line)
                    if (newline >= 0) output.append('\n')
                }
            }
            position = end + 1
        }
        if (fence != null && output.length > codeStart) output.addStyle(code, codeStart, output.length)
        return output.toAnnotatedString()
    }

    private fun renderLine(line: String) {
        val start = output.length
        val heading = headingPattern.matchEntire(line)
        if (heading != null) {
            val title = heading.groupValues[2].replace(closingHeadingPattern, "")
            inline(title, 0, title.length)
            val level = heading.groupValues[1].length
            output.addStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontSize = when (level) { 1 -> 1.35.em; 2 -> 1.2.em; 3 -> 1.1.em; else -> 1.em }), start, output.length)
            return
        }
        if (rulePattern.matches(line)) {
            output.append("──────")
            output.addStyle(SpanStyle(color = linkColor.copy(alpha = .55f)), start, output.length)
            return
        }
        val list = listPattern.find(line)
        val quote = quotePattern.find(line)
        when {
            list != null -> {
                output.append(list.groupValues[1])
                val marker = list.groupValues[2]
                output.append(if (marker.length == 1) "• " else "$marker ")
                inline(line, list.range.last + 1, line.length)
                output.addStyle(ParagraphStyle(textIndent = TextIndent(restLine = (16 + list.groupValues[1].length * 4).sp)), start, output.length)
            }
            quote != null -> {
                output.append("▏ ")
                inline(line, quote.range.last + 1, line.length)
                output.addStyle(SpanStyle(fontStyle = FontStyle.Italic), start, output.length)
            }
            else -> inline(line, 0, line.length)
        }
    }

    private fun inline(text: String, start: Int, end: Int, depth: Int = 0, links: Boolean = true) {
        if (start >= end) return
        if (depth >= 12 || work <= 0) { output.append(text.substring(start, end)); return }
        var at = start
        var plain = start
        fun flush(until: Int) { if (until > plain) output.append(text.substring(plain, until)) }
        while (at < end && work-- > 0) {
            val char = text[at]
            if (char == '\\' && at + 1 < end && text[at + 1] in escapable) {
                flush(at); output.append(text[at + 1]); at += 2; plain = at; continue
            }
            if (char == '`') {
                val count = run(text, at, end, char)
                val close = findToken(text, "`".repeat(count), at + count, end)
                if (close > at + count) {
                    flush(at)
                    val codeStart = output.length
                    output.append(text.substring(at + count, close))
                    output.addStyle(code, codeStart, output.length)
                    at = close + count; plain = at; continue
                }
                at += count; continue
            }
            if (links && (char == '[' || char == '!' && at + 1 < end && text[at + 1] == '[')) {
                val image = char == '!'
                val bracket = if (image) at + 1 else at
                val labelEnd = closingBracket(text, bracket + 1, end)
                if (labelEnd >= 0 && labelEnd + 1 < end && text[labelEnd + 1] == '(') {
                    val destinationEnd = closingParenthesis(text, labelEnd + 2, end)
                    if (destinationEnd < 0) {
                        // Do not activate a half-transmitted Markdown destination.
                        flush(end); return
                    }
                    val destination = destination(text.substring(labelEnd + 2, destinationEnd))
                    if (destination != null) {
                        flush(at)
                        if (image) output.append("Image: ")
                        link(destination) {
                            if (labelEnd == bracket + 1) output.append(if (image) "Open image" else destination)
                            else inline(text, bracket + 1, labelEnd, depth + 1, links = false)
                        }
                        at = destinationEnd + 1; plain = at; continue
                    }
                    // An unsupported scheme remains literal, never an active native action.
                    flush(at); output.append(text.substring(at, destinationEnd + 1))
                    at = destinationEnd + 1; plain = at; continue
                }
            }
            if (char == '<') {
                val close = findToken(text, ">", at + 1, end)
                if (close >= 0) {
                    flush(at)
                    val inside = text.substring(at + 1, close)
                    val target = if (links) webUrl(inside) else null
                    if (target != null) link(target) { output.append(inside) }
                    else output.append(text.substring(at, close + 1))
                    at = close + 1; plain = at; continue
                }
            }
            if (links && (text.startsWith("https://", at, true) || text.startsWith("http://", at, true))) {
                var stop = at
                while (stop < end && !text[stop].isWhitespace() && text[stop] !in "<>\"" && work-- > 0) stop++
                val raw = text.substring(at, stop)
                val target = webUrl(trimSentencePunctuation(raw))
                if (target != null) {
                    flush(at)
                    link(target) { output.append(target) }
                    output.append(raw.substring(target.length))
                    at = stop; plain = at; continue
                }
            }
            if (char == '*' || char == '_' || char == '~') {
                val count = run(text, at, end, char)
                val width = when {
                    char == '~' && count == 2 -> 2
                    char != '~' && count in 1..3 -> count
                    else -> 0
                }
                val canOpen = width > 0 && at + width < end && !text[at + width].isWhitespace() &&
                    (char != '_' || at == 0 || !text[at - 1].isLetterOrDigit())
                if (canOpen) {
                    val close = closingEmphasis(text, char, width, at + width, end)
                    if (close > at + width) {
                        flush(at)
                        val styledStart = output.length
                        inline(text, at + width, close, depth + 1, links)
                        val style = when {
                            char == '~' -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                            width == 3 -> SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)
                            width == 2 -> SpanStyle(fontWeight = FontWeight.Bold)
                            else -> SpanStyle(fontStyle = FontStyle.Italic)
                        }
                        output.addStyle(style, styledStart, output.length)
                        at = close + width; plain = at; continue
                    }
                }
                at += count; continue
            }
            at++
        }
        flush(end)
    }

    private fun link(target: String, label: () -> Unit) {
        output.withLink(LinkAnnotation.Url(target, TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
            linkInteractionListener = { onOpen(target) })) { label() }
    }

    private fun findToken(text: String, token: String, from: Int, end: Int): Int {
        var at = from
        while (at + token.length <= end && work-- > 0) {
            if (text.regionMatches(at, token, 0, token.length) && !escaped(text, at)) return at
            at++
        }
        return -1
    }

    private fun closingBracket(text: String, from: Int, end: Int): Int {
        var level = 0
        var at = from
        while (at < end && work-- > 0) {
            if (text[at] in "[]" && !escaped(text, at)) when (text[at]) {
                '[' -> level++
                ']' -> if (level-- == 0) return at
            }
            at++
        }
        return -1
    }

    private fun closingParenthesis(text: String, from: Int, end: Int): Int {
        var level = 0
        var at = from
        while (at < end && work-- > 0) {
            if (text[at] in "()" && !escaped(text, at)) when (text[at]) {
                '(' -> level++
                ')' -> if (level-- == 0) return at
            }
            at++
        }
        return -1
    }

    private fun closingEmphasis(text: String, char: Char, width: Int, from: Int, end: Int): Int {
        var at = from
        while (at < end && work-- > 0) {
            if (text[at] == '`' && !escaped(text, at)) {
                val ticks = run(text, at, end, '`')
                val codeEnd = findToken(text, "`".repeat(ticks), at + ticks, end)
                if (codeEnd >= 0) { at = codeEnd + ticks; continue }
            }
            if (text[at] == char && !escaped(text, at)) {
                val count = run(text, at, end, char)
                val candidate = at + count - width
                if (count >= width && (width != 1 || count % 2 == 1) && candidate > from &&
                    !text[candidate - 1].isWhitespace() &&
                    (char != '_' || candidate + width >= end || !text[candidate + width].isLetterOrDigit())) return candidate
                at += count
            } else at++
        }
        return -1
    }

    private fun run(text: String, from: Int, end: Int, char: Char): Int {
        var at = from
        while (at < end && text[at] == char) at++
        return at - from
    }

    private fun escaped(text: String, at: Int): Boolean {
        var backslashes = 0
        var position = at - 1
        while (position >= 0 && text[position--] == '\\') backslashes++
        return backslashes % 2 == 1
    }

    private fun destination(raw: String): String? {
        val value = raw.trim()
        if (value.startsWith('<')) {
            val close = value.indexOf('>')
            if (close > 0) return webUrl(value.substring(1, close))
            return null
        }
        // Optional Markdown titles follow whitespace; spaces within URLs must be encoded.
        return webUrl(value.takeWhile { !it.isWhitespace() })
    }

    private fun webUrl(value: String): String? = try {
        val uri = URI(value)
        val url = URL(value)
        value.takeIf { uri.scheme?.lowercase() in setOf("https", "http") && url.host.isNotEmpty() && uri.userInfo == null && url.userInfo == null &&
            value.none { it.isWhitespace() || it.isISOControl() } }
    } catch (_: Exception) { null }

    private fun trimSentencePunctuation(value: String): String {
        var trimmed = value.trimEnd('.', ',', ';', ':', '!', '?', '\'', '”', '’')
        for ((open, close) in listOf('(' to ')', '[' to ']', '{' to '}')) {
            var extra = trimmed.count { it == close } - trimmed.count { it == open }
            while (extra > 0 && trimmed.endsWith(close)) { trimmed = trimmed.dropLast(1); extra-- }
        }
        return trimmed
    }

    companion object {
        private const val escapable = "\\`*_{}[]()#+-.!>~"
        private val fencePattern = Regex("^ {0,3}(`{3,}|~{3,})([^`~]*)$")
        private val headingPattern = Regex("^ {0,3}(#{1,6})[ \\t]+(.+)$")
        private val closingHeadingPattern = Regex("[ \\t]+#+[ \\t]*$")
        private val listPattern = Regex("^( {0,24})([-+*]|[0-9]{1,9}[.)])[ \\t]+")
        private val quotePattern = Regex("^ {0,3}>[ \\t]?")
        private val rulePattern = Regex("^ {0,3}(?:-{3,}|\\*{3,}|_{3,})[ \\t]*$")
    }
}
