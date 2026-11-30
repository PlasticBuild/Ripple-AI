package com.plasticbuild.ripple

import java.net.URI
import java.util.Locale

/** Static bundle paths only. No app files, document bytes, or network fallback are addressable. */
internal object OfflinePdfAssets {
    const val ROOT = "offline-pdf/"
    val headers = mapOf(
        "Cache-Control" to "no-store",
        "X-Content-Type-Options" to "nosniff",
        "X-DNS-Prefetch-Control" to "off",
        "Cross-Origin-Opener-Policy" to "same-origin",
        "Cross-Origin-Embedder-Policy" to "require-corp",
        "Cross-Origin-Resource-Policy" to "same-origin",
        "Document-Isolation-Policy" to "isolate-and-require-corp",
        "Referrer-Policy" to "no-referrer",
        "Content-Security-Policy" to "default-src 'self' blob: data:; connect-src 'self' blob: data:; script-src 'self' 'unsafe-inline' 'unsafe-eval' blob:; worker-src 'self' blob:; style-src 'self' 'unsafe-inline'; img-src 'self' blob: data:; font-src 'self' blob: data:; frame-src 'self' blob: data:; object-src 'self' blob: data:; form-action 'none'; base-uri 'self'"
    )

    internal fun path(value: String): String? = try {
        val uri = URI(value)
        if (uri.isAbsolute || uri.rawAuthority != null || uri.rawFragment != null || uri.rawPath == null ||
            Regex("%2f|%5c|%00", RegexOption.IGNORE_CASE).containsMatchIn(uri.rawPath)) null
        else {
            val decoded = uri.path
            val segments = decoded.removePrefix("/").split('/')
            if (!decoded.startsWith('/') || decoded.contains('\\') || decoded.any { it.isISOControl() } ||
                decoded.contains('%') || segments.any { it == "." || it == ".." } ||
                segments.dropLast(1).any(String::isEmpty)) null else decoded.removePrefix("/")
        }
    } catch (_: Exception) { null }

    internal fun candidates(path: String): List<String> =
        if (path.isEmpty() || path.endsWith('/')) listOf(path + "index.html")
        else if (path.substringAfterLast('/').contains('.')) listOf(path)
        else listOf(path, "$path.html", "$path/index.html")

    // Android's asset merger decodes every physical .gz file and strips its suffix.
    // Exact Office aliases retain the original compressed bytes under a safe suffix.
    // Only the two OCR aliases address assets outside the public web bundle;
    // Tesseract sniffs gzip magic and accepts their existing raw model data.
    internal fun source(path: String): String = when (path) {
        "libreoffice-wasm/soffice.wasm.gz" -> ROOT + "libreoffice-wasm/soffice.wasm.ripple-gzip"
        "libreoffice-wasm/soffice.data.gz" -> ROOT + "libreoffice-wasm/soffice.data.ripple-gzip"
        "wasm/ocr/lang-data/eng.traineddata.gz" -> "ocr-quality/eng.traineddata"
        "wasm/ocr/lang-data/tur.traineddata.gz" -> "ocr-quality/tur.traineddata"
        else -> ROOT + (OfflinePdfSharedAssets.sources[path] ?: path)
    }

    // These two packaged payloads are gzip streams used directly by the Office loader.
    // OCR's .gz URLs are deliberately different: their aliases serve existing raw model bytes.
    internal fun contentEncoding(path: String): String? = when (path) {
        "libreoffice-wasm/soffice.wasm.gz", "libreoffice-wasm/soffice.data.gz" -> "gzip"
        else -> null
    }

    internal fun mime(path: String): String = when {
        path == "libreoffice-wasm/soffice.wasm.gz" -> "application/wasm"
        path == "libreoffice-wasm/soffice.data.gz" || source(path).startsWith("ocr-quality/") -> "application/octet-stream"
        isTextNotice(path) -> "text/plain; charset=utf-8"
        else -> when (path.substringAfterLast('.').lowercase(Locale.ROOT)) {
        "html", "htm" -> "text/html; charset=utf-8"
        "js", "mjs", "cjs" -> "text/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "json", "map" -> "application/json"
        "wasm" -> "application/wasm"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "ico" -> "image/x-icon"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "pdf" -> "application/pdf"
        "gz" -> "application/gzip"
        "xml" -> "application/xml"
        "txt", "csv" -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
        }
    }

    private fun isTextNotice(path: String): Boolean {
        if (!path.startsWith("notices/runtime/")) return false
        val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
        val extension = name.substringAfterLast('.', "")
        if (extension in setOf("json", "map", "html", "htm")) return false
        return extension in setOf("md", "markdown", "txt", "rst") || name == "zlib.h" ||
            Regex("^(licenses?|licences?|notice|copying|authors|readme|unlicense|copyright)([._-].*)?$").matches(name) ||
            name.endsWith("-license")
    }
}
