package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class OfflinePdfAssetsTest {
    @Test fun onlyOriginRelativeSafeBundlePathsResolve() {
        assertEquals("", OfflinePdfAssets.path("/"))
        assertEquals("assets/pdf.worker.mjs", OfflinePdfAssets.path("/assets/pdf.worker.mjs?v=1"))
        assertEquals("fonts/Noto Sans.ttf", OfflinePdfAssets.path("/fonts/Noto%20Sans.ttf"))
        listOf("http://ripple-pdf.local/a", "https://ripple-pdf.local.evil/a", "https://ripple-pdf.local:443/a",
            "https://user@ripple-pdf.local/a", "https://other.test/a", "file:///a", "content://private/a",
            "https://ripple-pdf.local/../a", "https://ripple-pdf.local/%2e%2e/a", "https://ripple-pdf.local/a%2Fb",
            "https://ripple-pdf.local/a%5Cb", "https://ripple-pdf.local/%252e%252e/a", "https://ripple-pdf.local/a%00b",
            "https://ripple-pdf.local/a//b", "//remote.test/asset", "/../a", "/%2e%2e/a",
            "/a%2Fb", "/a%5Cb", "/%252e%252e/a", "/a%00b", "/a//b", "/a#fragment").forEach { assertNull(it, OfflinePdfAssets.path(it)) }
    }

    @Test fun modulesAndWasmHaveExplicitTypesAndIsolationHeaders() {
        assertEquals("text/javascript; charset=utf-8", OfflinePdfAssets.mime("pdf.worker.mjs"))
        assertEquals("application/wasm", OfflinePdfAssets.mime("processor.wasm"))
        assertEquals("font/woff2", OfflinePdfAssets.mime("font.woff2"))
        assertEquals("same-origin", OfflinePdfAssets.headers["Cross-Origin-Opener-Policy"])
        assertEquals("require-corp", OfflinePdfAssets.headers["Cross-Origin-Embedder-Policy"])
        assertEquals("no-store", OfflinePdfAssets.headers["Cache-Control"])
        assertTrue(OfflinePdfAssets.headers.getValue("Content-Security-Policy").contains("connect-src 'self'"))
    }

    @Test fun onlyTheTwoCompressedOfficePayloadsHaveDecodedTypesAndHttpEncoding() {
        assertEquals("offline-pdf/libreoffice-wasm/soffice.wasm.ripple-gzip",
            OfflinePdfAssets.source("libreoffice-wasm/soffice.wasm.gz"))
        assertEquals("offline-pdf/libreoffice-wasm/soffice.data.ripple-gzip",
            OfflinePdfAssets.source("libreoffice-wasm/soffice.data.gz"))
        assertEquals("offline-pdf/libreoffice-wasm/other.wasm.gz",
            OfflinePdfAssets.source("libreoffice-wasm/other.wasm.gz"))
        assertEquals("offline-pdf/other/soffice.data.gz", OfflinePdfAssets.source("other/soffice.data.gz"))
        assertEquals("application/wasm", OfflinePdfAssets.mime("libreoffice-wasm/soffice.wasm.gz"))
        assertEquals("application/octet-stream", OfflinePdfAssets.mime("libreoffice-wasm/soffice.data.gz"))
        listOf("libreoffice-wasm/soffice.wasm.gz", "libreoffice-wasm/soffice.data.gz").forEach {
            assertEquals("gzip", OfflinePdfAssets.contentEncoding(it))
        }
        listOf("wasm/ocr/lang-data/eng.traineddata.gz", "wasm/ocr/lang-data/tur.traineddata.gz",
            "libreoffice-wasm/other.wasm.gz", "libreoffice-wasm/nested/soffice.wasm.gz",
            "other/soffice.data.gz", "archive.gz").forEach { assertNull(it, OfflinePdfAssets.contentEncoding(it)) }
        assertEquals("application/gzip", OfflinePdfAssets.mime("archive.gz"))
        assertEquals("application/octet-stream", OfflinePdfAssets.mime("wasm/ocr/lang-data/eng.traineddata.gz"))
    }

    @Test fun bundledRuntimeNoticesDisplayAsTextWithoutChangingOtherAssetTypes() {
        listOf("npm/package/LICENSE", "npm/package/NOTICE", "npm/package/AUTHORS", "wheels/package/COPYING",
            "npm/package/README.md", "npm/package/LICENSE_FOXIT", "npm/package/LICENSE.embedpdf-mit",
            "npm/package/license_header.js", "npm/package/license-update.mjs", "npm/package/licenses.d.ts",
            "engines/CPython-3.13.2-LICENSE", "engines/BentoPDF-LICENSE", "npm/package/zlib.h").forEach {
            assertEquals(it, "text/plain; charset=utf-8", OfflinePdfAssets.mime("notices/runtime/$it"))
        }
        assertEquals("application/json", OfflinePdfAssets.mime("notices/runtime/LICENSE.json"))
        assertEquals("application/json", OfflinePdfAssets.mime("notices/runtime/copyright.js.map"))
        assertEquals("text/html; charset=utf-8", OfflinePdfAssets.mime("notices/runtime/README.html"))
        assertEquals("application/octet-stream", OfflinePdfAssets.mime("notices/runtime/binary.dat"))
        assertEquals("application/octet-stream", OfflinePdfAssets.mime("elsewhere/LICENSE"))
        assertEquals("text/javascript; charset=utf-8", OfflinePdfAssets.mime("elsewhere/license_header.js"))
    }
}
