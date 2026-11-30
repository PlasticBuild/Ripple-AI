package com.plasticbuild.ripple

import org.junit.Assert.*
import org.json.JSONObject
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URLEncoder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class InlinePdfVisualPageTest {
    private val origin = "http://127.0.0.1:12345"
    private val token = "a".repeat(64)
    private val theme = InlinePdfVisualTheme("#000000", "#000000", "#ffffff", "#aabbcc", "#123456", "#112233", true)
    private fun page(route: String = "form-filler", title: String = "Form Filler") =
        InlinePdfVisualPage(AssistantPdfVisualTools.Selection(route, title), theme)
    private fun fileQuery(value: String) = "?file=" + URLEncoder.encode(value, "UTF-8")

    @Test fun onlyRouteSpecificLocalViewerFramesCanLoad() {
        val request = "$origin/pdfjs-viewer/viewer.html" + fileQuery("blob:$origin/synthetic")
        assertTrue(page().permitsFrame(origin, request))
        assertTrue(page("sign-pdf").permitsFrame(origin, request))
        assertFalse(page("edit-pdf").permitsFrame(origin, request))
        val annotation = "$origin/pdfjs-annotation-viewer/web/viewer.html" + fileQuery("blob:$origin/synthetic")
        assertTrue(page("add-stamps").permitsFrame(origin, annotation))
        assertFalse(page().permitsFrame(origin, annotation))
    }

    @Test fun foreignBlobQueriesEncodedPathsNewDocumentsAndDuplicateFieldsAreDenied() {
        val path = "$origin/pdfjs-viewer/viewer.html"
        listOf("https://outside.invalid/pdfjs-viewer/viewer.html", "http://127.0.0.1:12346/pdfjs-viewer/viewer.html",
            "$origin/index.html", "$origin/pdfjs-viewer/../viewer.html", "$origin/pdfjs-viewer/%76iewer.html",
            "blob:$origin/synthetic", path + fileQuery("blob:http://127.0.0.1:12346/x"),
            path + fileQuery("https://outside.invalid/document.pdf"), path + fileQuery("blob:$origin/a") + "&file=x",
            path + fileQuery("blob:$origin/a") + "&url=https%3A%2F%2Foutside.invalid")
            .forEach { assertFalse(it, page().permitsFrame(origin, it)) }
    }

    @Test fun bootstrapIsEarlyBoundedEscapedAndReachesOwnedViewerRealm() {
        val html = "<!DOCTYPE html><html><head><script src=\"/tool.js\"></script></head><body>Original</body></html>"
        val dangerousTitle = "</script><script>unsafe</script>&payload"
        val output = page(title = dangerousTitle).inject("/form-filler.html", token, html.byteInputStream()).toString(Charsets.UTF_8)
        assertTrue(output.startsWith("<!DOCTYPE html>"))
        assertTrue(output.indexOf("ripple-inline-document-config") < output.indexOf("/tool.js"))
        val bootstrap = output.substringAfter("<script id=\"ripple-inline-document-config\" type=\"application/json\">")
            .substringBefore("</script>")
        assertFalse("HTML metacharacters must be escaped inside the bootstrap", bootstrap.any { it in "<>&" })
        val decoded = JSONObject(bootstrap)
        assertEquals(dangerousTitle, decoded.getString("title"))
        assertEquals(token, decoded.getString("job"))
        assertFalse(output.contains("<script>unsafe</script>"))
        assertTrue(output.contains("/ripple-chat-visual.css")); assertTrue(output.contains("/ripple-chat-visual.js"))
        val viewer = page().inject("/pdfjs-viewer/viewer.html", token, html.byteInputStream()).toString(Charsets.UTF_8)
        assertTrue(viewer.contains("ripple-inline-document-config"))
    }

    @Test fun duplicateOversizedAndUnownedDocumentsFailClosed() {
        fun rejects(path: String, bytes: ByteArray) {
            try { page().inject(path, token, ByteArrayInputStream(bytes)); fail("accepted invalid document") }
            catch (_: IllegalArgumentException) { }
            catch (_: IOException) { }
        }
        rejects("/index.html", "<head></head>".toByteArray())
        rejects("/form-filler.html", "<head>ripple-inline-document-config</head>".toByteArray())
        rejects("/form-filler.html", ByteArray(2 * 1024 * 1024 + 1) { 65 })
        rejects("/form-filler.html", "<html>no head</html>".toByteArray())
    }

    @Test fun themeAllowsOnlyFixedColorsAndTimestampCanNeverConstructALaunch() {
        try { theme.copy(accent = "url(https://outside.invalid)"); fail("accepted stylesheet input") }
        catch (_: IllegalArgumentException) { }
        try { AssistantPdfVisualTools.Selection("timestamp-pdf", "Timestamp PDF"); fail("allowed online timestamp") }
        catch (_: IllegalArgumentException) { }
        try { AssistantPdfVisualTools.Selection("../other", "Other"); fail("allowed path") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun ownedPrintPolicyClosesGeneratedStreamsAndReturnsNoPrintDialog() {
        var closed = 0
        fun stream() = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
            override fun close() { closed++; super.close() }
        }
        InlinePdfVisualPrintPolicy.onPrint(stream())
        var dialog: Boolean? = null
        InlinePdfVisualPrintPolicy.onPrintWithStatus(stream()).accept { dialog = it }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, closed)
        assertEquals(false, dialog)
    }

}
