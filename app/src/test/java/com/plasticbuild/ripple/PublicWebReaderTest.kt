package com.plasticbuild.ripple

import java.io.ByteArrayInputStream
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PublicWebReaderTest {
    @Test fun readerRejectsCredentialsPortsLocalNamesAndNumericPrivateAddresses() {
        listOf("http://example.org/", "https://user:secret@example.org/", "https://example.org:8443/",
            "https://localhost/", "https://a.local/", "https://a.internal/", "https://127.0.0.1/",
            "https://192.168.1.1/", "https://100.64.0.1/", "https://[::1]/", "https://[fc00::1]/",
            "https://2130706433/", "https://0177.0.0.1/", "https://example.org/\r\nAuthorization: secret",
            "https://example.org\\@127.0.0.1/").forEach { assertNull(it, PublicWebReader.safeUrl(it)) }
        assertEquals("https://example.org/a%20b?q=A%26B", PublicWebReader.safeUrl("https://example.org/a%20b?q=A%26B#fragment"))
    }
    @Test fun publicDnsMustNotContainAnyPrivateReservedOrMixedAddress() {
        val public = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        assertEquals(listOf(public), PublicWebReader.checkedAddresses(listOf(public)))
        listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(127, 0, 0, 1), byteArrayOf(169.toByte(), 254.toByte(), 1, 1),
            byteArrayOf(172.toByte(), 16, 0, 1), byteArrayOf(192.toByte(), 168.toByte(), 0, 1),
            byteArrayOf(198.toByte(), 18, 0, 1), byteArrayOf(203.toByte(), 0, 113, 1), byteArrayOf(224.toByte(), 0, 0, 1)).forEach {
            val private = InetAddress.getByAddress(it)
            assertFalse(PublicWebReader.publicAddress(private))
            assertTrue(runCatching { PublicWebReader.checkedAddresses(listOf(public, private)) }.isFailure)
        }
        assertFalse(PublicWebReader.publicAddress(InetAddress.getByName("2001:db8::1")))
        assertFalse(PublicWebReader.publicAddress(InetAddress.getByName("2002:7f00:1::")))
        assertTrue(PublicWebReader.publicAddress(InetAddress.getByName("2606:4700:4700::1111")))
        assertTrue(runCatching { PublicWebReader.checkedAddresses(emptyList()) }.isFailure)
    }
    @Test fun everyRedirectRetainsHttpsAndPublicDestinationPolicy() {
        assertEquals("https://example.org/article", PublicWebReader.redirectUrl("https://example.org/start", "/article"))
        listOf("http://example.org/", "https://127.0.0.1/", "//localhost/path", "https://user@other.example/",
            "https://other.example:444/", "file:///private").forEach { assertNull(it, PublicWebReader.redirectUrl("https://example.org/", it)) }
    }
    @Test fun framingAndByteLimitRejectOversizedTruncatedOrAmbiguousBody() {
        fun input(text: String) = ByteArrayInputStream(text.toByteArray())
        assertEquals("hello", PublicWebReader.readBody(input("hello"), "5", null).toString(Charsets.UTF_8))
        assertEquals("hello", PublicWebReader.readBody(input("5\r\nhello\r\n0\r\n\r\n"), null, "chunked").toString(Charsets.UTF_8))
        assertTrue(runCatching { PublicWebReader.readBody(input("short"), "9", null) }.isFailure)
        assertTrue(runCatching { PublicWebReader.readBody(input(""), "${PublicWebReader.MAX_BYTES + 1}", null) }.isFailure)
        assertTrue(runCatching { PublicWebReader.readBody(input("hello"), "5", "chunked") }.isFailure)
        assertTrue(runCatching { PublicWebReader.readBody(input("100001\r\n"), null, "chunked") }.isFailure)
        assertTrue(runCatching { PublicWebReader.readBody(input("xyz\r\n"), null, "chunked") }.isFailure)
        assertTrue(runCatching { PublicWebReader.readBody(ByteArrayInputStream(ByteArray(PublicWebReader.MAX_BYTES + 1)), null, null) }.isFailure)
    }
    @Test fun readCheckpointsStopBodyWorkWhenConsentIsRevoked() {
        assertTrue(runCatching {
            PublicWebReader.readBody(ByteArrayInputStream(ByteArray(100)), null, null) { throw kotlinx.coroutines.CancellationException("Revoked") }
        }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }
    @Test fun extractionKeepsOnlyBoundedPageTextAndRejectsChallengeOrJavascriptShell() {
        val html = "<header>Menu</header><script>secret code</script><main><h1>News &amp; facts</h1><p>Useful text.</p></main><footer>Footer</footer>"
        assertEquals("News & facts Useful text.", PublicWebReader.text(PublicWebDocument("https://example.org/", 200, html, "text/html")))
        assertEquals(PublicWebReader.MAX_TEXT, PublicWebReader.text(PublicWebDocument("https://example.org/", 200, "x".repeat(10000), "text/plain")).length)
        listOf("<form id='challenge-form'>", "Verify you are human", "/httpservice/retry/enablejs").forEach {
            assertTrue(PublicWebReader.text(PublicWebDocument("https://example.org/", 200, it, "text/html")).isEmpty())
        }
        assertTrue(PublicWebReader.text(PublicWebDocument("https://example.org/", 403, "Forbidden", "text/plain")).isEmpty())
    }
}
