package com.plasticbuild.ripple

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

/** Actual packaged bytes and real loopback HTTP. No documents, preferences or external network. */
@RunWith(AndroidJUnit4::class)
class OfflinePdfSharedAssetsInstrumentedTest {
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
    private val manifest by lazy {
        JSONObject(assets.open("offline-pdf/ripple-shared-assets.json").bufferedReader().use { it.readText() })
    }

    private data class Response(val headers: String, val body: ByteArray)

    private fun request(server: OfflinePdfServer, path: String, method: String = "GET"): Response =
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", server.authority.substringAfter(':').toInt()), 3_000)
            socket.soTimeout = 5_000
            socket.getOutputStream().write(
                "$method /$path HTTP/1.1\r\nHost: ${server.authority}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            val bytes = socket.getInputStream().readBytes()
            val split = (0 until minOf(bytes.size - 3, 16_384)).firstOrNull { offset ->
                bytes[offset] == 13.toByte() && bytes[offset + 1] == 10.toByte() &&
                    bytes[offset + 2] == 13.toByte() && bytes[offset + 3] == 10.toByte()
            } ?: error("Missing bounded HTTP header separator")
            Response(bytes.copyOfRange(0, split).toString(Charsets.US_ASCII), bytes.copyOfRange(split + 4, bytes.size))
        }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun assertAbsent(path: String) {
        try {
            assets.open("offline-pdf/$path").use { }
            fail("Redundant physical asset is still packaged: $path")
        } catch (_: IOException) { /* AssetManager must not resolve the omitted physical input. */ }
    }

    @Test fun everySharedUrlServesTheExactCanonicalBytesAndOriginalHttpContract() {
        val aliases = manifest.getJSONArray("aliases")
        assertEquals(188, aliases.length())
        assertEquals(188, OfflinePdfSharedAssets.sources.size)
        OfflinePdfServer { DocumentToolPack.open(app, it) }.use { server ->
            for (index in 0 until aliases.length()) {
                val row = aliases.getJSONObject(index)
                val path = row.getString("requestPath")
                val canonical = row.getString("canonicalSource")
                assertEquals(canonical, OfflinePdfSharedAssets.sources[path])
                assertAbsent(path)
                val expected = DocumentToolPack.open(app, "offline-pdf/$canonical").use { it.readBytes() }
                assertEquals(path, row.getLong("bytes"), expected.size.toLong())
                assertEquals(path, row.getString("sha256"), hash(expected))
                val response = request(server, "$path?asset-version=build57")
                assertTrue(path, response.headers.startsWith("HTTP/1.1 200 OK\r\n"))
                assertArrayEquals(path, expected, response.body)
                assertTrue(path, response.headers.contains("\r\nContent-Type: ${OfflinePdfAssets.mime(path)}\r\n"))
                assertFalse(path, response.headers.contains("Content-Encoding:", ignoreCase = true))
                assertFalse(path, response.headers.contains("Location:", ignoreCase = true))
                OfflinePdfAssets.headers.forEach { (name, value) ->
                    assertTrue("$path/$name", response.headers.contains("\r\n$name: $value"))
                }
                val head = request(server, path, "HEAD")
                assertEquals(path, response.headers, head.headers)
                assertEquals(path, 0, head.body.size)
            }
        }
    }

    @Test fun onlyApprovedCpdfAlternatesAreOmittedAndOfflineCatalogAndNoticesRemainExact() {
        val omissions = manifest.getJSONArray("omitOnly")
        assertEquals(3, omissions.length())
        for (index in 0 until omissions.length()) assertAbsent(omissions.getJSONObject(index).getString("path"))
        val retained = manifest.getJSONArray("retainedProof")
        for (index in 0 until retained.length()) {
            val row = retained.getJSONObject(index)
            val bytes = DocumentToolPack.open(app, "offline-pdf/${row.getString("path")}").use { it.readBytes() }
            assertEquals(row.getString("path"), row.getLong("bytes"), bytes.size.toLong())
            assertEquals(row.getString("path"), row.getString("sha256"), hash(bytes))
        }
        // Keep both independent browser payloads until their wrapper difference is separately resolved.
        assertTrue(DocumentToolPack.open(app, "offline-pdf/wasm/cpdf/coherentpdf.browser.min.js").use { it.read() } >= 0)
        assertTrue(DocumentToolPack.open(app, "offline-pdf/coherentpdf.browser.min.js").use { it.read() } >= 0)
    }
}
