package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress

class SourcePatternHttpTest {
    private fun rejected(block: () -> Unit) { try { block(); fail("Accepted unsafe feed/response") } catch (_: Exception) {} }
    @Test fun feedAndRedirectUrlsRejectCredentialsPrivateAddressesAndPlainHttp() {
        listOf("http://example.com/rules", "https://user:password@example.com/rules", "https://127.0.0.1/rules",
            "https://10.0.0.1/rules", "https://169.254.169.254/rules", "https://[::1]/rules", "https://localhost/rules",
            "https://service.internal/rules", "https://example.com:8443/rules", "https://example.com/\n").forEach {
            assertNull(it, SourcePatternUpdater.validFeedUrl(it))
        }
        assertEquals("https://example.com/rules", SourcePatternUpdater.validFeedUrl("https://example.com/rules"))
        assertNull(PublicWebReader.redirectUrl("https://example.com/rules", "http://example.com/next"))
        assertNull(PublicWebReader.redirectUrl("https://example.com/rules", "https://127.0.0.1/next"))
        rejected { PublicWebReader.checkedAddresses(listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("192.168.1.1"))) }
    }
    @Test fun acceptsOnlyJsonUtf8AndUncompressedBodies() {
        SourcePatternHttp.validateContent("application/json; charset=UTF-8", "identity")
        SourcePatternHttp.validateContent("application/vnd.ripple+json", null)
        listOf("text/html", "text/javascript", "text/plain", "application/json; charset=utf-16").forEach {
            rejected { SourcePatternHttp.validateContent(it, null) }
        }
        rejected { SourcePatternHttp.validateContent("application/json", "gzip") }
    }
    @Test fun boundedFramingRejectsOversizeAmbiguousTruncatedAndBadChunks() {
        fun input(text: String) = ByteArrayInputStream(text.toByteArray())
        assertEquals("{}", String(SourcePatternHttp.readBody(input("{}"), "2", null)))
        assertEquals("{}", String(SourcePatternHttp.readBody(input("2\r\n{}\r\n0\r\n\r\n"), null, "chunked")))
        rejected { SourcePatternHttp.readBody(input("{}"), "2", "chunked") }
        rejected { SourcePatternHttp.readBody(input("{}"), "3", null) }
        rejected { SourcePatternHttp.readBody(input(""), "65537", null) }
        rejected { SourcePatternHttp.readBody(ByteArrayInputStream(ByteArray(65537)), null, null) }
        rejected { SourcePatternHttp.readBody(input("10001\r\n"), null, "chunked") }
        rejected { SourcePatternHttp.readBody(input("2\n{}\n0\n"), null, "chunked") }
        rejected { SourcePatternHttp.readBody(input("2\r\n{}xx"), null, "chunked") }
    }
}
