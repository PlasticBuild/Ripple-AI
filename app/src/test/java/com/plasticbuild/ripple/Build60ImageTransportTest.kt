package com.plasticbuild.ripple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException

/** Actual HTTP header/body policy and image parser together, with bounded synthetic wire bytes.
 * No injected pre-decoded 202 document, network connection, or downloaded photo. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class Build60ImageTransportTest {
    private val imageUrl = "https://duckduckgo.com/i.js?q=synthetic&vqd=4-123&p=1"
    private val challenge = """{"challenge":true,"response_type":"image"}"""
    private val result = """{"results":[{"title":"Synthetic","url":"https://example.org/article","thumbnail":"https://images.example.org/photo.jpg"}]}"""

    private fun wire(status: Int, body: String, type: String = "application/json", length: String? = null,
                     encoding: String? = null): ByteArrayInputStream {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status Synthetic\r\nContent-Type: $type\r\nContent-Length: ${length ?: bytes.size}\r\n" +
            encoding?.let { "Content-Encoding: $it\r\n" }.orEmpty() + "\r\n"
        return ByteArrayInputStream(head.toByteArray(Charsets.US_ASCII) + bytes)
    }

    private fun transport(input: ByteArrayInputStream, url: String = imageUrl, kind: String = "json",
                          accepted: Boolean = true, checkpoint: () -> Unit = {}): PublicWebBytes {
        val head = PublicHttpHeaders.read(input, checkpoint)
        return PublicWebReader.responseBytes(url, head, input, kind, accepted, checkpoint)
    }

    private suspend fun lookup(jsonStatus: Int, jsonBody: String): VisualAppearanceLookup.SearchBatch =
        VisualAppearanceLookup.fetchSource(OnlineSource.DUCKDUCKGO, "synthetic", { true },
            read = { url, json, _ ->
                // Apply the same status/body reader the real TLS path calls before
                // converting to text; this catches the former discarded-202 bug.
                val raw = transport(wire(if (json) jsonStatus else 200,
                    if (json) jsonBody else "<script>vqd='4-123';</script>",
                    if (json) "application/json" else "text/html"), url, if (json) "json" else "text", accepted = json)
                PublicWebDocument(raw.url, raw.status, raw.bytes.toString(Charsets.UTF_8), raw.contentType)
            })

    @Test fun exactImageJson202PreservesBoundedBodyAndItsChallengeNeverBecomesAPhoto() = runBlocking {
        val raw = transport(wire(202, challenge))
        assertEquals(202, raw.status)
        assertEquals(challenge, raw.bytes.toString(Charsets.UTF_8))
        val batch = lookup(202, challenge)
        assertTrue(batch.checked)
        assertTrue(batch.results.isEmpty())
        assertEquals("Challenge requires opening the source", batch.detail)
        assertFalse(batch.detail.contains("network unavailable"))
    }

    @Test fun ordinaryFetchesOtherHostsPathsAndStatusesKeepNon200BodiesUnread() {
        val requests = listOf(
            Triple(imageUrl, "json", false),
            Triple(imageUrl, "text", true),
            Triple(imageUrl, "image", true),
            Triple("https://example.org/i.js", "json", true),
            Triple("https://duckduckgo.com/other", "json", true),
            Triple("https://duckduckgo.com/i.js/", "json", true),
            Triple("https://duckduckgo.com:8443/i.js", "json", true),
            Triple("http://duckduckgo.com/i.js", "json", true),
            Triple("https://user@duckduckgo.com/i.js", "json", true))
        for ((url, kind, accepted) in requests) {
            val input = wire(202, challenge)
            assertTrue("Unexpected 202 body admission: $url/$kind/$accepted", transport(input, url, kind, accepted).bytes.isEmpty())
            assertEquals("An unaccepted status must not read its body", challenge.toByteArray().size, input.available())
        }
        for (status in listOf(201, 203, 204, 206, 403, 429, 500)) {
            val input = wire(status, challenge)
            val raw = transport(input)
            assertEquals(status, raw.status)
            assertTrue(raw.bytes.isEmpty())
            assertEquals(challenge.toByteArray().size, input.available())
        }
    }

    @Test fun accepted202StillEnforcesMimeEncodingFramingSizeAndCancellation() {
        for (input in listOf(
            wire(202, challenge, type = "text/html"),
            wire(202, challenge, encoding = "gzip"),
            wire(202, challenge, length = (challenge.length + 1).toString()),
            wire(202, "", length = (PublicWebReader.MAX_BYTES + 1).toString()))) {
            assertTrue(transportFailure(input) is IOException)
        }
        val failure = runCatching {
            transport(wire(202, challenge), checkpoint = { throw CancellationException("Synthetic consent revocation") })
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    private fun transportFailure(input: ByteArrayInputStream) = runCatching { transport(input) }.exceptionOrNull()

    @Test fun malformedOrEmptyImageJsonIsAnUnreadableResponseWithItsRealStatus() = runBlocking {
        for (status in listOf(200, 202)) for (body in listOf("", "not JSON", "{broken", "[]")) {
            val batch = lookup(status, body)
            assertTrue(batch.results.isEmpty())
            assertTrue(batch.checked)
            assertEquals("Unreadable image response (HTTP $status); open the source", batch.detail)
            assertFalse(batch.detail.contains("network unavailable"))
        }
        val unfinished = lookup(202, """{"results":[]}""")
        assertEquals("HTTP 202 without readable image results; open the source", unfinished.detail)
    }

    @Test fun readable200And202ImageDataRetainValidatedPublicLeadsWhileChallengeWins() = runBlocking {
        for (status in listOf(200, 202)) {
            val batch = lookup(status, result)
            assertEquals(1, batch.results.size)
            assertEquals("Image result links checked", batch.detail)
        }
        val mixed = lookup(202, result.dropLast(1) + ",\"challenge\":true}")
        assertTrue("A challenge cannot authorize even otherwise readable leads", mixed.results.isEmpty())
        assertEquals("Challenge requires opening the source", mixed.detail)
    }
}
