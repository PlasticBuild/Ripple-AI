package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class OfflinePdfServerTest {
    private fun request(server: OfflinePdfServer, target: String = "/", method: String = "GET",
                        host: String = server.authority, extra: String = ""): String {
        return requestBytes(server, target, method, host, extra).toString(Charsets.UTF_8)
    }

    private fun requestBytes(server: OfflinePdfServer, target: String = "/", method: String = "GET",
                             host: String = server.authority, extra: String = ""): ByteArray {
        return Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", server.authority.substringAfter(':').toInt()), 1_000)
            socket.soTimeout = 1_000
            socket.getOutputStream().write("$method $target HTTP/1.1\r\nHost: $host\r\n$extra\r\n".toByteArray())
            socket.getInputStream().readBytes()
        }
    }

    @Test fun actualLoopbackServerStreamsOnlyBundleBytesWithIsolationHeaders() {
        val names = mutableListOf<String>()
        OfflinePdfServer { name ->
            synchronized(names) { names.add(name) }
            when (name) {
                "offline-pdf/index.html" -> ByteArrayInputStream("<html>local</html>".toByteArray())
                "offline-pdf/wasm/engine.wasm" -> ByteArrayInputStream(byteArrayOf(0, 97, 115, 109))
                else -> throw FileNotFoundException()
            }
        }.use { server ->
            assertTrue(server.entryUrl.startsWith("http://127.0.0.1:"))
            val home = request(server, "/?session=owner")
            assertTrue(home.startsWith("HTTP/1.1 200 OK\r\n"))
            assertTrue(home.contains("Cross-Origin-Opener-Policy: same-origin\r\n"))
            assertTrue(home.contains("Cross-Origin-Embedder-Policy: require-corp\r\n"))
            assertTrue(home.contains("Cache-Control: no-store\r\n"))
            assertEquals("<html>local</html>", home.substringAfter("\r\n\r\n"))
            val wasm = request(server, "/wasm/engine.wasm")
            assertTrue(wasm.contains("Content-Type: application/wasm\r\n"))
            assertArrayEquals(byteArrayOf(0, 97, 115, 109), wasm.substringAfter("\r\n\r\n").toByteArray())
            assertTrue(request(server, "/private-document.pdf").startsWith("HTTP/1.1 404"))
            assertTrue(names.all { it.startsWith("offline-pdf/") })
        }
    }

    @Test fun hostRebindingRequestBodiesAbsoluteUrlsAndUnsafePathsNeverOpenAnAsset() {
        val opened = AtomicInteger()
        OfflinePdfServer { opened.incrementAndGet(); ByteArrayInputStream(byteArrayOf()) }.use { server ->
            assertTrue(request(server, host = "evil.test").startsWith("HTTP/1.1 400"))
            assertTrue(request(server, extra = "Host: ${server.authority}\r\n").startsWith("HTTP/1.1 400"))
            assertTrue(request(server, extra = "Content-Length: 1\r\n").startsWith("HTTP/1.1 400"))
            assertTrue(request(server, extra = "Transfer-Encoding: chunked\r\n").startsWith("HTTP/1.1 400"))
            assertTrue(request(server, method = "POST").startsWith("HTTP/1.1 405"))
            listOf("http://127.0.0.1/", "//evil.test/a", "/../data/private", "/a%2fb", "/%252e%252e/a").forEach {
                assertTrue(it, request(server, it).startsWith("HTTP/1.1 400"))
            }
            assertEquals(0, opened.get())
        }
    }

    @Test fun onlyTwoOcrLanguageUrlsAliasExistingRawAssetsWithoutHttpGzipEncoding() {
        val opened = mutableListOf<String>()
        OfflinePdfServer { name ->
            synchronized(opened) { opened.add(name) }
            when (name) {
                "ocr-quality/eng.traineddata" -> ByteArrayInputStream("english-raw".toByteArray())
                "ocr-quality/tur.traineddata" -> ByteArrayInputStream("turkish-raw".toByteArray())
                else -> throw FileNotFoundException()
            }
        }.use { server ->
            listOf("eng" to "english-raw", "tur" to "turkish-raw").forEach { (language, bytes) ->
                val result = request(server, "/wasm/ocr/lang-data/$language.traineddata.gz")
                assertTrue(result.startsWith("HTTP/1.1 200"))
                assertTrue(result.contains("Content-Type: application/octet-stream\r\n"))
                assertFalse(result.contains("Content-Encoding:", ignoreCase = true))
                assertEquals(bytes, result.substringAfter("\r\n\r\n"))
            }
            assertTrue(request(server, "/wasm/ocr/lang-data/fra.traineddata.gz").startsWith("HTTP/1.1 404"))
            assertTrue(request(server, "/ocr-quality/eng.traineddata").startsWith("HTTP/1.1 404"))
            assertEquals(listOf("ocr-quality/eng.traineddata", "ocr-quality/tur.traineddata"),
                opened.filter { it.startsWith("ocr-quality/") })
        }
    }

    @Test fun officeGzipHeadersDescribeTheUnchangedStreamAndOtherGzipFilesStayOrdinaryAssets() {
        val original = ByteArray(4096) { (it % 251).toByte() }
        val compressed = ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { it.write(original) }
        }.toByteArray()
        val opened = mutableListOf<String>()
        OfflinePdfServer { name ->
            synchronized(opened) { opened.add(name) }
            when (name) {
                "offline-pdf/libreoffice-wasm/soffice.wasm.ripple-gzip",
                "offline-pdf/libreoffice-wasm/soffice.data.ripple-gzip",
                "offline-pdf/libreoffice-wasm/other.wasm.gz" -> ByteArrayInputStream(compressed)
                else -> throw FileNotFoundException()
            }
        }.use { server ->
            listOf("soffice.wasm.gz" to "application/wasm", "soffice.data.gz" to "application/octet-stream").forEach { (name, mime) ->
                val raw = requestBytes(server, "/libreoffice-wasm/$name")
                val boundary = (0 until raw.size - 3).first { index ->
                    raw[index] == 13.toByte() && raw[index + 1] == 10.toByte() &&
                        raw[index + 2] == 13.toByte() && raw[index + 3] == 10.toByte()
                }
                val headers = String(raw, 0, boundary, Charsets.US_ASCII)
                val body = raw.copyOfRange(boundary + 4, raw.size)
                assertTrue(headers.startsWith("HTTP/1.1 200"))
                assertTrue(headers.contains("Content-Type: $mime\r\n"))
                assertTrue(headers.contains("Content-Encoding: gzip\r\n"))
                assertArrayEquals(compressed, body)
                assertArrayEquals(original, GZIPInputStream(ByteArrayInputStream(body)).use { it.readBytes() })
                val head = request(server, "/libreoffice-wasm/$name", method = "HEAD")
                assertTrue(head.contains("Content-Encoding: gzip\r\n"))
                assertEquals("", head.substringAfter("\r\n\r\n"))
            }
            val ordinary = request(server, "/libreoffice-wasm/other.wasm.gz")
            assertTrue(ordinary.contains("Content-Type: application/gzip\r\n"))
            assertFalse(ordinary.substringBefore("\r\n\r\n").contains("Content-Encoding:", ignoreCase = true))
            assertEquals(listOf("offline-pdf/libreoffice-wasm/soffice.wasm.ripple-gzip",
                "offline-pdf/libreoffice-wasm/soffice.wasm.ripple-gzip",
                "offline-pdf/libreoffice-wasm/soffice.data.ripple-gzip",
                "offline-pdf/libreoffice-wasm/soffice.data.ripple-gzip",
                "offline-pdf/libreoffice-wasm/other.wasm.gz"), opened)
        }
    }

    @Test fun headClosesTheAssetWithoutReadingItsContents() {
        val reads = AtomicInteger()
        val closes = AtomicInteger()
        OfflinePdfServer {
            object : ByteArrayInputStream("body".toByteArray()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int { reads.incrementAndGet(); return super.read(buffer, offset, length) }
                override fun close() { closes.incrementAndGet(); super.close() }
            }
        }.use { server ->
            val response = request(server, method = "HEAD")
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertEquals("", response.substringAfter("\r\n\r\n"))
            assertEquals(0, reads.get())
            assertEquals(1, closes.get())
        }
    }

    @Test fun closeDisconnectsPendingRequestsAndRejectsFurtherConnections() {
        val server = OfflinePdfServer { ByteArrayInputStream(byteArrayOf()) }
        val endpoint = InetSocketAddress("127.0.0.1", server.authority.substringAfter(':').toInt())
        Socket().use { socket ->
            socket.connect(endpoint, 1_000); socket.soTimeout = 1_000
            socket.getOutputStream().write("GET / HTTP/1.1\r\n".toByteArray())
            server.close()
            try { assertEquals(-1, socket.getInputStream().read()) } catch (_: java.net.SocketException) { }
        }
        try { Socket().use { it.connect(endpoint, 1_000) }; fail("A closed workspace must not accept requests") }
        catch (_: java.io.IOException) { }
        server.close()
    }

    @Test fun parserRejectsOversizedOrIncompleteHeadersWithoutUnboundedReading() {
        val host = "127.0.0.1:12345"
        listOf("GET / HTTP/1.1\r\nHost: $host\r\nX: " + "a".repeat(4_097) + "\r\n\r\n",
            "GET / HTTP/1.1\nHost: $host\n\n", "GET / HTTP/1.1\r\nHost: $host\r\n").forEach { raw ->
            try { OfflinePdfHttp.read(ByteArrayInputStream(raw.toByteArray()), host); fail("Malformed headers must fail") }
            catch (_: IllegalArgumentException) { }
        }
        val parsed = OfflinePdfHttp.read(ByteArrayInputStream("GET /wasm/a.wasm?v=2 HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray()), host)
        assertEquals("/wasm/a.wasm?v=2", parsed.target)
    }
}
