package com.plasticbuild.ripple

import java.util.Locale

internal data class PublicHtmlLink(val title: String, val href: String)
internal data class PublicHtmlImage(val title: String, val href: String, val src: String)

/** A forward-only HTML scanner for bounded public evidence. It does not run
 * scripts or build a DOM. Oversized tags, excessive nesting and malformed raw
 * script/style blocks discard the document, rather than exposing their text.
 */
internal object BoundedHtml {
    private const val MAX_TAG = 8192
    private const val MAX_DEPTH = 128
    private const val MAX_TOKENS = 100_000
    private const val MAX_LINKS = 64
    private val voids = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")
    private val hiddenTags = setOf("script", "style", "noscript", "template", "svg")
    private val chromeTags = setOf("head", "nav", "header", "footer", "form")
    private val attributes = setOf("href", "src", "data-src", "alt", "class", "role", "hidden", "aria-hidden", "style")
    private val entities = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "ndash" to "–", "mdash" to "—", "hellip" to "…", "copy" to "©", "reg" to "®", "trade" to "™")
    private data class Tag(val name: String, val attrs: Map<String, String>, val closing: Boolean, val selfClosing: Boolean) {
        fun classes() = attrs["class"].orEmpty().split(' ', '\t', '\r', '\n', '\u000c').filter { it.isNotEmpty() }.toSet()
    }
    private data class Frame(val name: String, val hidden: Boolean, val chrome: Boolean)
    private interface Visitor {
        fun open(tag: Tag, depth: Int, hidden: Boolean, chrome: Boolean) {}
        fun close(name: String, fromDepth: Int) {}
        fun text(raw: String, depth: Int, hidden: Boolean, chrome: Boolean) {}
    }

    /** Actual linked image elements only. Script strings, hidden content and site chrome are excluded. */
    fun imageLinks(html: String, checkpoint: () -> Unit = {}): List<PublicHtmlImage> {
        val result = mutableListOf<PublicHtmlImage>()
        var anchor: Pair<String, Int>? = null
        val complete = walk(html, checkpoint, object : Visitor {
            override fun open(tag: Tag, depth: Int, hidden: Boolean, chrome: Boolean) {
                if (hidden || chrome) return
                if (tag.name == "a") anchor = tag.attrs["href"]?.let { it to depth }
                if (tag.name == "img" && result.size < MAX_LINKS) anchor?.let { link ->
                    result += PublicHtmlImage(tag.attrs["alt"].orEmpty().take(240), link.first,
                        tag.attrs["data-src"] ?: tag.attrs["src"].orEmpty())
                }
            }
            override fun close(name: String, fromDepth: Int) {
                if (anchor?.second?.let { it >= fromDepth } == true) anchor = null
            }
        })
        return if (complete) result else emptyList()
    }

    fun links(html: String, source: OnlineSource, checkpoint: () -> Unit = {}): List<PublicHtmlLink> {
        data class Anchor(val href: String, val depth: Int, val accepted: Boolean,
            val text: NormalText = NormalText(240, checkpoint), val heading: NormalText = NormalText(240, checkpoint),
            var headingDepth: Int? = null, var headingChosen: Boolean = false)
        val result = mutableListOf<PublicHtmlLink>()
        var anchor: Anchor? = null
        val complete = walk(html, checkpoint, object : Visitor {
            override fun open(tag: Tag, depth: Int, hidden: Boolean, chrome: Boolean) {
                if (hidden || chrome) return
                val classes = tag.classes()
                if (tag.name == "a") {
                    anchor = tag.attrs["href"]?.takeIf { result.size < MAX_LINKS }?.let { href ->
                        Anchor(href, depth, when (source) {
                            OnlineSource.DUCKDUCKGO -> "result__a" in classes || "result-link" in classes
                            OnlineSource.BRAVE -> "heading-serpresult" in classes
                            OnlineSource.GOOGLE, OnlineSource.SEARXNG, OnlineSource.BRAVE_AI -> false
                        })
                    }
                }
                val active = anchor ?: return
                val heading = when (source) {
                    OnlineSource.BRAVE -> tag.name in setOf("h2", "h3") || "search-snippet-title" in classes
                    OnlineSource.GOOGLE -> tag.name == "h3" || tag.attrs["role"].equals("heading", true) || "vvjwJb" in classes
                    OnlineSource.DUCKDUCKGO, OnlineSource.SEARXNG, OnlineSource.BRAVE_AI -> false
                }
                if (heading && !active.headingChosen) { active.headingChosen = true; active.headingDepth = depth }
            }
            override fun close(name: String, fromDepth: Int) {
                val active = anchor ?: return
                if ((active.headingDepth ?: -1) >= fromDepth) active.headingDepth = null
                if (active.depth >= fromDepth) {
                    if (name == "a" && active.depth == fromDepth) {
                        val title = if (active.headingChosen) active.heading.value() else active.text.value()
                        if ((active.accepted || active.headingChosen) && title.isNotBlank()) result += PublicHtmlLink(title, active.href)
                    }
                    anchor = null
                }
            }
            override fun text(raw: String, depth: Int, hidden: Boolean, chrome: Boolean) {
                if (hidden || chrome) return
                anchor?.let { active ->
                    active.text.append(raw)
                    if (active.headingDepth != null) active.heading.append(raw)
                }
            }
        })
        return if (complete) result else emptyList()
    }

    fun text(html: String, limit: Int, checkpoint: () -> Unit = {}): String {
        val fallback = NormalText(limit, checkpoint)
        val main = NormalText(limit, checkpoint)
        var rootDepth: Int? = null
        var rootChosen = false
        val complete = walk(html, checkpoint, object : Visitor {
            override fun open(tag: Tag, depth: Int, hidden: Boolean, chrome: Boolean) {
                if (!hidden && !chrome && !rootChosen && tag.name in setOf("main", "article")) { rootChosen = true; rootDepth = depth }
            }
            override fun close(name: String, fromDepth: Int) { if ((rootDepth ?: -1) >= fromDepth) rootDepth = null }
            override fun text(raw: String, depth: Int, hidden: Boolean, chrome: Boolean) {
                if (hidden || chrome) return
                fallback.append(raw)
                if (rootDepth != null) main.append(raw)
            }
        })
        return if (!complete) "" else main.value().ifBlank { fallback.value() }
    }

    fun plain(text: String, limit: Int, checkpoint: () -> Unit = {}): String = NormalText(limit, checkpoint).apply { append(text) }.value()

    private fun walk(html: String, checkpoint: () -> Unit, visitor: Visitor): Boolean {
        checkpoint()
        if (html.length > PublicWebReader.MAX_BYTES) return false
        val stack = ArrayList<Frame>()
        var at = 0
        var tokens = 0
        fun tick(index: Int) { if (index % 1024 == 0) checkpoint() }
        while (at < html.length) {
            tick(at)
            if (++tokens > MAX_TOKENS) return false
            if (html[at] != '<') {
                val start = at
                while (at < html.length && html[at] != '<') { tick(at); at++ }
                val frame = stack.lastOrNull()
                visitor.text(html.substring(start, at), stack.size, frame?.hidden == true, frame?.chrome == true)
                continue
            }
            if (html.startsWith("<!--", at)) {
                at += 4
                while (at < html.length && !html.startsWith("-->", at)) { tick(at); at++ }
                if (at == html.length) return false
                at += 3; continue
            }
            val start = at++
            var quote: Char? = null
            while (at < html.length) {
                tick(at)
                if (at - start > MAX_TAG) return false
                val c = html[at]
                if (quote != null) { if (c == quote) quote = null }
                else if (c == '\'' || c == '"') quote = c
                else if (c == '>') break
                else if (c == '<') return false
                at++
            }
            if (at == html.length) return false
            val tag = tag(html.substring(start + 1, at), checkpoint)
            at++
            if (tag == null) continue
            if (tag.closing) {
                val position = stack.indexOfLast { it.name == tag.name }
                if (position >= 0) {
                    visitor.close(tag.name, position + 1)
                    while (stack.size > position) stack.removeAt(stack.lastIndex)
                }
                continue
            }
            val parent = stack.lastOrNull()
            val style = tag.attrs["style"].orEmpty().lowercase(Locale.ROOT).filterNot(Char::isWhitespace)
            val hidden = parent?.hidden == true || tag.name in hiddenTags || "hidden" in tag.attrs ||
                tag.attrs["aria-hidden"].equals("true", true) || "display:none" in style || "visibility:hidden" in style
            val chrome = parent?.chrome == true || tag.name in chromeTags
            // HTML script/style (and hidden containers) do not become safe
            // leaf elements merely because an opener ends with '/>'.
            val leaf = tag.name in voids
            if (!leaf) {
                if (stack.size >= MAX_DEPTH) return false
                stack += Frame(tag.name, hidden, chrome)
            }
            visitor.open(tag, stack.size, hidden, chrome)
            if (leaf) visitor.close(tag.name, stack.size + 1)
            if (!leaf && tag.name in setOf("script", "style")) {
                // Raw text can contain '<' operators and fake HTML. Search only
                // for this block's closing tag, once, without backtracking.
                val marker = "</${tag.name}"
                while (at < html.length) {
                    tick(at)
                    if (html.regionMatches(at, marker, 0, marker.length, true) &&
                        html.getOrNull(at + marker.length)?.let { it == '>' || it == '/' || it.isWhitespace() } == true) break
                    at++
                }
                if (at == html.length) return false
            }
        }
        checkpoint()
        // An unterminated excluded block cannot release hidden text. Ordinary
        // optional HTML closing tags may remain on the bounded stack.
        return stack.none { it.hidden }
    }

    private fun tag(raw: String, checkpoint: () -> Unit): Tag? {
        var at = 0
        while (at < raw.length && raw[at].isWhitespace()) at++
        val closing = raw.getOrNull(at) == '/'
        if (closing) at++
        val nameStart = at
        if (raw.getOrNull(at)?.isLetter() != true) return null
        while (at < raw.length && (raw[at].isLetterOrDigit() || raw[at] in "-:")) { if (at % 256 == 0) checkpoint(); at++ }
        val name = raw.substring(nameStart, at).lowercase(Locale.ROOT)
        if (name.length > 64) return null
        val attrs = linkedMapOf<String, String>()
        while (at < raw.length) {
            if (at % 256 == 0) checkpoint()
            while (at < raw.length && (raw[at].isWhitespace() || raw[at] == '/')) at++
            if (at == raw.length) break
            val keyStart = at
            while (at < raw.length && (raw[at].isLetterOrDigit() || raw[at] in "-_:")) { if (at % 256 == 0) checkpoint(); at++ }
            if (at == keyStart) { at++; continue }
            val key = raw.substring(keyStart, at).lowercase(Locale.ROOT)
            while (at < raw.length && raw[at].isWhitespace()) at++
            var value = ""
            if (raw.getOrNull(at) == '=') {
                at++; while (at < raw.length && raw[at].isWhitespace()) at++
                val quote = raw.getOrNull(at)?.takeIf { it == '\'' || it == '"' }
                if (quote != null) at++
                val valueStart = at
                while (at < raw.length && if (quote == null) !raw[at].isWhitespace() else raw[at] != quote) { if (at % 256 == 0) checkpoint(); at++ }
                val uriAttribute = key in setOf("href", "src", "data-src")
                if (key in attributes && (!uriAttribute || at - valueStart <= 2048))
                    value = decode(raw.substring(valueStart, minOf(at, valueStart + if (uriAttribute) 2048 else 1024)), checkpoint)
                if (quote != null && at < raw.length) at++
            }
            if (key in attributes && key !in attrs) attrs[key] = value
        }
        return Tag(name, attrs, closing, raw.trimEnd().endsWith('/'))
    }

    private fun entity(text: String, start: Int): Pair<String, Int>? {
        var end = start + 1
        while (end < minOf(text.length, start + 18) && text[end] != ';') {
            if (text[end].isWhitespace() || text[end] in "&<>") return null
            end++
        }
        if (text.getOrNull(end) != ';') return null
        val name = text.substring(start + 1, end)
        val decoded = entities[name] ?: if (name.startsWith('#')) {
            val hex = name.startsWith("#x", true)
            val value = name.substring(if (hex) 2 else 1).toIntOrNull(if (hex) 16 else 10)
            if (value == null || value !in 1..0x10ffff || value in 0xd800..0xdfff) null else String(Character.toChars(value))
        } else null
        return decoded?.let { it to (end + 1) }
    }

    private fun decode(text: String, checkpoint: () -> Unit): String = buildString {
        var at = 0
        while (at < text.length) {
            if (at % 256 == 0) checkpoint()
            val decoded = if (text[at] == '&') entity(text, at) else null
            if (decoded == null) append(text[at++]) else { append(decoded.first); at = decoded.second }
        }
    }

    private class NormalText(private val limit: Int, private val checkpoint: () -> Unit) {
        private val value = StringBuilder()
        private var space = false
        fun append(raw: String) {
            var at = 0
            while (at < raw.length && value.length < limit) {
                if (at % 256 == 0) checkpoint()
                val decoded = if (raw[at] == '&') entity(raw, at) else null
                val units = if (decoded == null && raw[at].isHighSurrogate() && raw.getOrNull(at + 1)?.isLowSurrogate() == true) 2 else 1
                val piece = decoded?.first ?: raw.substring(at, at + units)
                at = decoded?.second ?: at + units
                if (piece.length == 2 && Character.isSurrogatePair(piece[0], piece[1]) && value.length + (if (space) 1 else 0) + 2 > limit) break
                for (c in piece) {
                    if (c.isWhitespace() || c == '\u00a0') { space = value.isNotEmpty(); continue }
                    if (c.isISOControl()) continue
                    if (space && value.length < limit) value.append(' ')
                    space = false
                    if (value.length < limit) value.append(c)
                }
            }
            if (value.isNotEmpty()) space = true
        }
        fun value() = value.toString().trim()
    }
}
