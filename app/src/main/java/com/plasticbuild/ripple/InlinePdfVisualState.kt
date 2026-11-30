package com.plasticbuild.ripple

import android.content.Context
import org.json.JSONObject
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoResult
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/** In-memory UI capability only. Never serialize a GeckoSession, owner, or document URL. */
internal data class InlinePdfVisualState(val requestOwner: String, val title: String, val session: GeckoSession) {
    /** Retire native focus before Compose removes its AndroidView during applyChanges. */
    fun retireViewFocus() {
        val view = session.textInput.view as? org.mozilla.geckoview.GeckoView ?: return
        if (view.session !== session) return
        // Only this retiring view is blocked. New/current document editors keep normal text input.
        view.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        view.isFocusableInTouchMode = false
        view.isFocusable = false
        view.clearFocus()
    }
}

internal data class InlinePdfVisualTheme(
    val background: String, val surface: String, val text: String, val muted: String,
    val accent: String, val border: String, val dark: Boolean,
) {
    init { require(listOf(background, surface, text, muted, accent, border).all { Regex("#[a-f0-9]{6}").matches(it) }) }
    fun json() = JSONObject().put("background", background).put("surface", surface).put("text", text)
        .put("muted", muted).put("accent", accent).put("border", border).put("dark", dark)
    companion object {
        fun snapshot(context: Context): InlinePdfVisualTheme {
            val dark = ThemeSupport.isDark(context)
            val foreground = if (dark) 0xfff5f5f7.toInt() else 0xff18191c.toInt()
            val background = ThemeSupport.canvasColor(context)
            fun hex(color: Int) = String.format(Locale.ROOT, "#%06x", color and 0xffffff)
            return InlinePdfVisualTheme(hex(background), hex(ThemeSupport.copyGlass(context)), hex(foreground),
                hex(ThemeSupport.mix(foreground, background, .35f)), hex(ThemeSupport.accent(context)),
                hex(ThemeSupport.mix(foreground, background, .8f)), dark)
        }
    }
}

/** Inject only the selected entry and its two known local PDF viewer documents. */
internal class InlinePdfVisualPage(
    val selection: AssistantPdfVisualTools.Selection,
    private val theme: InlinePdfVisualTheme,
) {
    val entryPath = "/${selection.route}.html"
    private val viewerPaths = when (selection.route) {
        "add-stamps" -> setOf("/pdfjs-annotation-viewer/web/viewer.html")
        "form-filler", "sign-pdf" -> setOf("/pdfjs-viewer/viewer.html")
        else -> emptySet()
    }
    fun ownsHtml(path: String): Boolean = path == entryPath || path in viewerPaths
    fun permitsFrame(origin: String, value: String): Boolean = runCatching {
        val uri = URI(value); val owned = URI(origin)
        if (uri.scheme != owned.scheme || uri.rawAuthority != owned.rawAuthority || uri.rawUserInfo != null ||
            uri.rawPath !in viewerPaths) return@runCatching false
        val query = uri.rawQuery ?: return@runCatching true
        if (query.length > 2048) return@runCatching false
        val fields = query.split('&').map { pair ->
            require('=' in pair)
            URLDecoder.decode(pair.substringBefore('='), "UTF-8") to URLDecoder.decode(pair.substringAfter('='), "UTF-8")
        }
        fields.map { it.first }.distinct().size == fields.size && fields.all { (key, field) ->
            key == "file" && field.startsWith("blob:$origin/") && field.length <= 512
        }
    }.getOrDefault(false)

    fun inject(path: String, token: String, input: InputStream): ByteArray {
        require(ownsHtml(path) && Regex("[a-f0-9]{64}").matches(token))
        val bytes = ByteArrayOutputStream().use { output ->
            val buffer = ByteArray(8192)
            while (output.size() <= MAX_HTML) {
                val count = input.read(buffer, 0, minOf(buffer.size, MAX_HTML + 1 - output.size()))
                if (count < 0) break
                if (count == 0) throw IOException("Incomplete inline tool document")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        if (bytes.size > MAX_HTML) throw IOException("Inline tool document exceeds its limit")
        val html = bytes.toString(Charsets.UTF_8)
        if (html.contains("ripple-inline-document-config")) throw IOException("Duplicate document capability")
        val head = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE).find(html) ?: throw IOException("Missing document head")
        val config = JSONObject().put("version", 1).put("job", token).put("route", selection.route)
            .put("title", selection.title).put("theme", theme.json()).put("limits", JSONObject()
                .put("fileBytes", 12 * 1024 * 1024).put("totalBytes", 24 * 1024 * 1024).put("files", 6))
        // JSON is text in an HTML script element: prevent a trusted future manifest title from closing it.
        val safeJson = config.toString().replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
        val insert = "<script id=\"ripple-inline-document-config\" type=\"application/json\">$safeJson</script>" +
            "<link rel=\"stylesheet\" href=\"/ripple-chat-visual.css\"><script src=\"/ripple-chat-visual.js\"></script>"
        return (html.substring(0, head.range.last + 1) + insert + html.substring(head.range.last + 1)).toByteArray(Charsets.UTF_8)
    }
    companion object { private const val MAX_HTML = 2 * 1024 * 1024 }
}

/** Keep GeckoView from substituting its default print/export delegate when a view attaches. */
internal object InlinePdfVisualPrintPolicy : GeckoSession.PrintDelegate {
    override fun onPrint(session: GeckoSession) { /* Printing is an explicit app Save/Share action. */ }
    override fun onPrint(pdfInputStream: InputStream) { runCatching { pdfInputStream.close() } }
    override fun onPrintWithStatus(pdfInputStream: InputStream): GeckoResult<Boolean> {
        onPrint(pdfInputStream)
        return GeckoResult.fromValue(false)
    }
}
