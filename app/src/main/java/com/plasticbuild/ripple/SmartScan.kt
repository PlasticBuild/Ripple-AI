package com.plasticbuild.ripple

import android.content.Intent
import android.net.Uri
import android.util.Patterns
import com.plasticbuild.ripple.ui.components.TextNode

internal data class SmartHit(val text: String, val uri: String, val action: String = Intent.ACTION_VIEW)

/** Parse local OCR paragraphs; never join separate columns or run another recognizer. */
internal object SmartScan {
    private val spacedEmail = Regex("""(?<![\p{L}\p{N}_.%+-])[\p{L}\p{N}_.%+-]+\h*@\h*[\p{L}\p{N}-]+(?:\h*\.\h*[\p{L}\p{N}-]+)+""")
    private val spacedWeb = Regex("""(?i)(?:https?\h*:\h*/\h*/\h*|www\h*\.\h*)[\p{L}\p{N}-]+(?:\h*\.\h*[\p{L}\p{N}-]+)+(?:\h*[/\?#]\h*[^\s<>]*)?""")
    private val phone = Regex("""(?<![\p{L}\p{N}])\+?[\d(][\d() .-]{7,22}\d(?![\p{L}\p{N}])""")
    private val upi = Regex("""(?<![\w@])[a-zA-Z0-9.\-_]{2,256}@[a-zA-Z]{2,64}(?![\w.@])""")
    private val whitespace = Regex("\\s+")

    fun read(nodes: List<TextNode>): List<SmartHit> {
        val hits = linkedMapOf<String, SmartHit>()
        fun add(text: String, uri: String, action: String = Intent.ACTION_VIEW) {
            hits.putIfAbsent(uri, SmartHit(text, uri, action))
        }
        nodes.forEach { node -> node.fullText.lineSequence().forEach { line ->
            val emailRanges = mutableListOf<IntRange>()
            spacedEmail.findAll(line).forEach { match ->
                val value = match.value.replace(whitespace, "").trimEnd('.', ',', ';', ':')
                if (Patterns.EMAIL_ADDRESS.matcher(value).matches()) {
                    emailRanges.add(match.range)
                    add(value, "mailto:$value", Intent.ACTION_SENDTO)
                }
            }
            fun insideEmail(start: Int) = emailRanges.any { start in it }
            val spacedLinks = spacedWeb.findAll(line).toList()
            spacedLinks.forEach { match ->
                val value = cleanUrl(match.value.replace(whitespace, ""))
                if (!insideEmail(match.range.first) && Patterns.WEB_URL.matcher(value).matches())
                    add(value, webUri(value))
            }
            val matcher = Patterns.WEB_URL.matcher(line)
            while (matcher.find()) {
                val value = cleanUrl(matcher.group().orEmpty())
                // The host portion of a spaced URL is already covered by its complete match.
                val inSpaced = spacedLinks.any { matcher.start() in it.range }
                if (!insideEmail(matcher.start()) && !inSpaced && value.contains('.'))
                    add(value, webUri(value))
            }
            phone.findAll(line).forEach { match ->
                val value = match.value.trim()
                val digits = value.filter { it.isDigit() }
                if (digits.length in 10..15) add(value, "tel:" + (if (value.startsWith('+')) "+" else "") + digits, Intent.ACTION_DIAL)
            }
            upi.findAll(line).forEach { match ->
                if (!insideEmail(match.range.first)) add(match.value, "upi://pay?pa=${Uri.encode(match.value)}")
            }
        } }
        return hits.values.toList()
    }

    private fun webUri(value: String) = if (value.startsWith("http://", true) || value.startsWith("https://", true)) value else "https://$value"
    private fun cleanUrl(value: String): String {
        var result = value.trimEnd('.', ',', ';', ':', '!', '"', '\'')
        // Keep balanced parentheses used by real links, drop surrounding sentence punctuation.
        while (result.endsWith(')') && result.count { it == ')' } > result.count { it == '(' }) result = result.dropLast(1)
        return result
    }
}
