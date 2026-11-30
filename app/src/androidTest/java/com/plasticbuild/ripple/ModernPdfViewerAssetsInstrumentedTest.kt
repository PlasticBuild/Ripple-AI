package com.plasticbuild.ripple

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest

/** Resolves the actual packaged viewer defaults and verifies their loopback HTTP bytes. */
@RunWith(AndroidJUnit4::class)
class ModernPdfViewerAssetsInstrumentedTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = app.assets
    private var packLease: java.io.Closeable? = null
    @Before fun requireExplicitImportedDocumentPack() {
        assertEquals("Import the matching local document pack explicitly before this real asset test", "true",
            InstrumentationRegistry.getArguments().getString("documentToolPackImported"))
        assertTrue(DocumentToolPack.INSTALL_MESSAGE, DocumentToolPack.installed(app))
        packLease = DocumentToolPack.lease(app)
    }
    @After fun releaseImportedDocumentPack() {
        try { packLease?.close() } finally { packLease = null }
    }
    private data class Resource(val option: String, val directory: String, val name: String, val sha256: String)

    private fun get(server: OfflinePdfServer, path: String): ByteArray = Socket().use { socket ->
        socket.connect(InetSocketAddress("127.0.0.1", server.authority.substringAfter(':').toInt()), 3_000)
        socket.soTimeout = 5_000
        socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: ${server.authority}\r\n\r\n".toByteArray(Charsets.US_ASCII))
        val bytes = socket.getInputStream().readBytes()
        val split = (0 until minOf(bytes.size - 3, 16_384)).firstOrNull { offset ->
            bytes[offset] == 13.toByte() && bytes[offset + 1] == 10.toByte() &&
                bytes[offset + 2] == 13.toByte() && bytes[offset + 3] == 10.toByte()
        } ?: error("Missing bounded HTTP header separator")
        val headers = bytes.copyOfRange(0, split).toString(Charsets.US_ASCII)
        assertTrue(path, headers.startsWith("HTTP/1.1 200 OK\r\n"))
        assertFalse(path, headers.contains("Location:", ignoreCase = true))
        return bytes.copyOfRange(split + 4, bytes.size)
    }

    @Test fun actualModernViewerDefaultsResolveToPackagedCmapsFontsIccAndWasm() {
        val resources = listOf(
            Resource("cMapUrl", "cmaps", "78-EUC-H.bcmap", "d92a261336dc18b8c03a46eb4d462382d33f4338fa195d303256b2031434c874"),
            Resource("standardFontDataUrl", "standard_fonts", "LiberationSans-Regular.ttf", "f8ace1f892b2bd9dc1792ba7f097fa7588f84fed48321480e04de5390828221f"),
            Resource("iccUrl", "iccs", "CGATS001Compat-v2-micro.icc", "73e1ba37d2bad5bab2a964f40a9eed96209666efc067c3322626214bbef234a0"),
            Resource("wasmUrl", "wasm", "qcms_bg.wasm", "6017eca5939cde1836e88e6d8cd27ae039246f206515ea4487bdfd0e3fb16e26")
        )
        OfflinePdfServer { DocumentToolPack.open(app, it) }.use { server ->
            val viewer = get(server, "/pdfjs-viewer/viewer.mjs").toString(Charsets.UTF_8)
            val base = URI("http://${server.authority}/pdfjs-viewer/viewer.html")
            for (resource in resources) {
                val declarations = Regex("\\b${resource.option}:\\s*\\{\\s*value:\\s*\"([^\"]+)\"")
                    .findAll(viewer).toList()
                assertEquals(resource.option, 1, declarations.size)
                val prefix = declarations.single().groupValues[1]
                assertEquals(resource.option, "./${resource.directory}/", prefix)
                val url = base.resolve(prefix + resource.name)
                assertEquals(resource.option, server.authority, url.authority)
                assertEquals(resource.option, "/pdfjs-viewer/${resource.directory}/${resource.name}", url.rawPath)
                val actual = get(server, url.rawPath)
                val canonical = DocumentToolPack.open(app, "offline-pdf${url.rawPath}").use { it.readBytes() }
                assertArrayEquals(resource.option, canonical, actual)
                val hash = MessageDigest.getInstance("SHA-256").digest(actual)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                assertEquals(resource.option, resource.sha256, hash)
            }
        }
    }
}
