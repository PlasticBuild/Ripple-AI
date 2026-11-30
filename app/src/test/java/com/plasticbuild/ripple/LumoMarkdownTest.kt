package com.plasticbuild.ripple

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.*
import org.junit.Test

class LumoMarkdownTest {
    private fun render(text: String, onOpen: (String) -> Unit = {}) = lumoMarkdownText(text, Color.Blue, onOpen)
    private fun links(text: AnnotatedString) = text.getLinkAnnotations(0, text.length).map { it.item as LinkAnnotation.Url }

    @Test fun headingsEmphasisAndListsBecomeNativeTextStyles() {
        val result = render("## What it is\n\n- **Oak tree**: a common species.\n2. Look at the *leaves*.")
        assertEquals("What it is\n\n• Oak tree: a common species.\n2. Look at the leaves.", result.text)
        assertTrue(result.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold && result.text.substring(it.start, it.end) == "What it is" })
        assertTrue(result.spanStyles.any { it.item.fontWeight == FontWeight.Bold && result.text.substring(it.start, it.end) == "Oak tree" })
        assertTrue(result.spanStyles.any { it.item.fontStyle == FontStyle.Italic && result.text.substring(it.start, it.end) == "leaves" })
        assertEquals(2, result.paragraphStyles.size)
    }

    @Test fun nestedBoldAndItalicStayReadable() {
        val result = render("**Bold and *italic***; *italic and **bold***; ***both***.")
        assertEquals("Bold and italic; italic and bold; both.", result.text)
        assertTrue(result.spanStyles.any { it.item.fontWeight == FontWeight.Bold && it.item.fontStyle == FontStyle.Italic && result.text.substring(it.start, it.end) == "both" })
    }

    @Test fun codeDelimiterCharactersDoNotEndSurroundingEmphasis() {
        val result = render("*Use `*` as the marker*.")
        assertEquals("Use * as the marker.", result.text)
        assertTrue(result.spanStyles.any { it.item.fontStyle == FontStyle.Italic && result.text.substring(it.start, it.end) == "Use * as the marker" })
        assertTrue(result.spanStyles.any { it.item.fontFamily == FontFamily.Monospace && result.text.substring(it.start, it.end) == "*" })
    }

    @Test fun codeIsLiteralAndCannotOpenLinks() {
        val result = render("Use `**literal** https://example.org`\n\n```kotlin\nval text = \"[source](https://example.org)\"\n```\nDone.")
        assertEquals("Use **literal** https://example.org\n\nval text = \"[source](https://example.org)\"\nDone.", result.text)
        assertTrue(links(result).isEmpty())
        assertEquals(2, result.spanStyles.count { it.item.fontFamily == FontFamily.Monospace })
    }

    @Test fun linksRetainBalancedParenthesesQueryAndFragment() {
        val clicked = mutableListOf<String>()
        val result = render("See [**the source**](https://example.org/wiki/Tree_(plant)?a=1&b=2#leaf).", clicked::add)
        val link = links(result).single()
        link.linkInteractionListener!!.onClick(link)
        assertEquals("See the source.", result.text)
        assertEquals(listOf("https://example.org/wiki/Tree_(plant)?a=1&b=2#leaf"), clicked)
        assertTrue(result.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
    }

    @Test fun bareUrlsKeepBalancedParenthesesButExcludeSentencePunctuation() {
        val result = render("(https://example.org/Tree_(plant)). Next: https://example.org/q?a=1&b=2#leaf,")
        assertEquals(listOf("https://example.org/Tree_(plant)", "https://example.org/q?a=1&b=2#leaf"), links(result).map { it.url })
        assertEquals("(https://example.org/Tree_(plant)). Next: https://example.org/q?a=1&b=2#leaf,", result.text)
    }

    @Test fun incompleteStreamingMarkupStaysVisibleAndCompleteLinkIsImmediatelyActive() {
        val message = "Here is **a tree** and [a source](https://example.org/tree)."
        for (length in 0..message.length) render(message.take(length))
        val pending = render("Here is **a tree** and [a source](https://example.org/tree")
        assertEquals("Here is a tree and [a source](https://example.org/tree", pending.text)
        assertTrue(links(pending).isEmpty())
        assertEquals("https://example.org/tree", links(render(message)).single().url)
    }

    @Test fun unfinishedCodeFenceIsStyledWithoutReinterpretingItsContents() {
        val result = render("Earlier answer.\n```text\n**not bold**\nhttps://example.org")
        assertEquals("Earlier answer.\n**not bold**\nhttps://example.org", result.text)
        assertEquals(FontFamily.Monospace, result.spanStyles.single().item.fontFamily)
        assertTrue(links(result).isEmpty())
    }

    @Test fun escapedMarkersAndIdentifiersAreNotAccidentallyFormatted() {
        val result = render("\\*literal\\* file_name_here \\[source\\] and \\`code\\`.")
        assertEquals("*literal* file_name_here [source] and `code`.", result.text)
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test fun unsupportedSchemesAndHtmlRemainInertText() {
        val input = "[bad](javascript:alert(1)) [file](file:///sdcard/a) [data](data:text/html,test) <script>alert(1)</script> <img src=\"https://example.org/private\">"
        val result = render(input)
        assertEquals(input, result.text)
        assertTrue(links(result).isEmpty())
    }

    @Test fun imageMarkdownDoesNotFetchMediaAndOnlyCreatesExplicitLink() {
        val result = render("![Map](https://example.org/map.png)")
        assertEquals("Image: Map", result.text)
        assertEquals("https://example.org/map.png", links(result).single().url)
    }

    @Test fun unicodeAndEmojiKeepAccurateLinkAnnotationOffsets() {
        val result = render("🌿 **sakalı** — [kaynak kaynak](https://example.org/çay) مرحبا")
        assertEquals("🌿 sakalı — kaynak kaynak مرحبا", result.text)
        val annotation = result.getLinkAnnotations(0, result.length).single()
        assertEquals("kaynak kaynak", result.text.substring(annotation.start, annotation.end))
        assertEquals("https://example.org/çay", (annotation.item as LinkAnnotation.Url).url)
    }

    @Test fun credentialUrlsNeverReceiveAnActiveAnnotation() {
        val result = render("[bad](https://user:password@example.org/path) [unicode](https://user@bücher.de/path)")
        assertTrue(links(result).isEmpty())
        assertTrue(result.text.contains("user:password"))
    }

    @Test(timeout = 1500) fun longUnclosedMarkupHasBoundedWorkAndRetainsText() {
        val input = "[".repeat(180000) + " unchanged words"
        assertEquals(input, render(input).text)
    }

    @Test(timeout = 1500) fun longEscapedDestinationCannotCauseQuadraticParsing() {
        val input = "[label](" + "\\".repeat(180000)
        assertEquals(input, render(input).text)
    }
}
