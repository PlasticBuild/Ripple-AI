package com.plasticbuild.ripple

import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class PublicHttpHeadersTest {
    private fun input(text: String) = ByteArrayInputStream(text.toByteArray(Charsets.ISO_8859_1))

    @Test fun threeSupportedInterimBlocksReturnFinalHeadersAndLeaveBodyUnread() {
        val stream = input("HTTP/1.1 100 Continue\r\nX-Interim: first\r\n\r\n" +
            "HTTP/1.1 102 Processing\r\nX-Interim: second\r\n\r\n" +
            "HTTP/1.1 103 Early Hints\r\nLink: </style.css>; rel=preload\r\n\r\n" +
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nhello")
        val head = PublicHttpHeaders.read(stream)
        assertEquals(200, head.status)
        assertEquals(mapOf("content-type" to "text/plain", "content-length" to "5"), head.headers)
        assertEquals("hello", stream.readBytes().toString(Charsets.ISO_8859_1))
    }

    @Test fun fourthInterimBlockIsRejected() {
        val failure = runCatching {
            PublicHttpHeaders.read(input("HTTP/1.1 100 Continue\r\n\r\n".repeat(4) + "HTTP/1.1 200 OK\r\n\r\n"))
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("Too many interim page responses", failure?.message)
    }

    @Test fun upgradesAndUnsupportedInformationalStatusesAreRejected() {
        listOf(101, 104, 199).forEach { status ->
            val failure = runCatching { PublicHttpHeaders.read(input("HTTP/1.1 $status Interim\r\n\r\n")) }.exceptionOrNull()
            assertTrue("status $status", failure is IOException)
            assertEquals("Unsupported interim page response", failure?.message)
        }
    }

    @Test fun headerByteBudgetIncludesEveryInterimBlock() {
        val interim = "HTTP/1.1 103 Early Hints\r\nX-Pad: ${"x".repeat(8100)}\r\n\r\n"
        val final = "HTTP/1.1 200 OK\r\nX-Pad: ${"x".repeat(8100)}\r\n\r\n"
        assertEquals(200, PublicHttpHeaders.read(input(interim + final)).status)
        val failure = runCatching {
            PublicHttpHeaders.read(input(interim + "HTTP/1.1 200 OK\r\nX-Pad: ${"x".repeat(8300)}\r\n\r\nbody"))
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("Page headers too large", failure?.message)
    }

    @Test fun exactHeaderByteLimitLeavesBodyUnread() {
        val prefix = "HTTP/1.1 200 OK\r\nX-Pad: "
        val ending = "\r\n\r\n"
        val stream = input(prefix + "x".repeat(16 * 1024 - prefix.length - ending.length) + ending + "body")
        assertEquals(200, PublicHttpHeaders.read(stream).status)
        assertEquals("body", stream.readBytes().toString(Charsets.ISO_8859_1))
    }

    @Test fun duplicateCriticalHeadersAreRejectedInFinalAndInterimBlocks() {
        listOf("Content-Length", "Transfer-Encoding", "Location", "Content-Type", "Content-Encoding").forEach { name ->
            listOf("HTTP/1.1 200 OK", "HTTP/1.1 103 Early Hints").forEach { statusLine ->
                val failure = runCatching {
                    PublicHttpHeaders.read(input("$statusLine\r\n$name: value\r\n${name.lowercase()}: value\r\n\r\n"))
                }.exceptionOrNull()
                assertTrue("$statusLine $name", failure is IOException)
                assertEquals("Ambiguous page headers", failure?.message)
            }
        }
    }

    @Test fun cookiesAreIgnoredAndInterimHeadersDoNotLeakIntoFinalResponse() {
        val head = PublicHttpHeaders.read(input("HTTP/1.1 103 Early Hints\r\nContent-Type: text/css\r\n\r\n" +
            "HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\nSet-Cookie: private=one\r\nset-cookie: private=two\r\n\r\n"))
        assertEquals(mapOf("content-type" to "text/plain"), head.headers)
    }

    @Test fun onlyHttp10Or11AndThreeDigitStatuses100Through599AreAccepted() {
        listOf("HTTP/1.0 200 OK", "HTTP/1.1 599 Last", "HTTP/1.1 204").forEach { line ->
            assertTrue(PublicHttpHeaders.read(input("$line\r\n\r\n")).status in 200..599)
        }
        listOf("HTTP/1.2 200 OK", "HTTP/2 200 OK", "HTTP/1.1 099 Early", "HTTP/1.1 600 Late",
            "HTTP/1.1 2000 Wrong", "HTTP/1.1 +200 Wrong", "HTTP/1.1  200 Wrong").forEach { line ->
            assertTrue(line, runCatching { PublicHttpHeaders.read(input("$line\r\n\r\n")) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun cancellationCheckpointStopsScanningWithoutConsumingTheRemainingBytes() {
        val response = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nbody"
        val stream = input(response)
        val cancellation = CancellationException("Revoked")
        var checkpoints = 0
        val failure = runCatching {
            PublicHttpHeaders.read(stream) { if (++checkpoints == 12) throw cancellation }
        }.exceptionOrNull()
        assertSame(cancellation, failure)
        assertEquals(response.length - 11, stream.available())
    }
}
