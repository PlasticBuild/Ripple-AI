package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.RectF
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Actual HTTP framing shared by manual tools and assistant jobs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PdfOcrHttpTest {
    private data class Response(val status: Int, val headers: String, val body: ByteArray)
    private val html = "<!doctype html><html><head><title>Ripple</title></head><body>tools</body></html>".toByteArray()
    private fun asset(name: String) = if (name == "offline-pdf/index.html") ByteArrayInputStream(html) else throw IOException()
    private fun word() = object : OcrWord { override fun text() = "OFFLINE"; override fun bounds() = RectF(2f, 2f, 30f, 12f) }
    private fun png(): ByteArray = ByteArrayOutputStream().use { bytes ->
        val image = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
        try { check(image.compress(Bitmap.CompressFormat.PNG, 100, bytes)) } finally { image.recycle() }
        bytes.toByteArray()
    }
    private fun request(authority: String, target: String, method: String = "GET", bytes: ByteArray = byteArrayOf(),
        token: String? = null, origin: String? = "http://$authority", host: String = authority, contentType: String = "image/png", assetAccess: String? = null): Response =
        Socket("127.0.0.1", authority.substringAfter(':').toInt()).use { client ->
            client.soTimeout = 5000
            client.getOutputStream().apply {
                write(buildString {
                    append("$method $target HTTP/1.1\r\nHost: $host\r\nContent-Length: ${bytes.size}\r\nContent-Type: $contentType\r\n")
                    if (token != null) append("X-Ripple-Ocr: $token\r\n")
                    if (assetAccess != null) append("X-Ripple-Document: $assetAccess\r\n")
                    if (origin != null) append("Origin: $origin\r\n")
                    append("Sec-Fetch-Site: same-origin\r\n\r\n")
                }.toByteArray()); write(bytes); flush()
            }
            val raw = client.getInputStream().readBytes()
            val boundary = raw.indices.first { i -> i + 3 < raw.size && raw[i] == 13.toByte() && raw[i + 1] == 10.toByte() && raw[i + 2] == 13.toByte() && raw[i + 3] == 10.toByte() }
            val headers = String(raw, 0, boundary, Charsets.US_ASCII)
            Response(headers.substringBefore('\r').split(' ')[1].toInt(), headers, raw.copyOfRange(boundary + 4, raw.size))
        }
    private fun token(response: Response) = String(response.body).substringAfter("name=\"ripple-pdf-ocr-token\" content=\"").substringBefore('"')
    private fun job(ocr: PdfNativeOcr, failed: (AssistantPdfJobServer.FailureReason) -> Unit = {}) = AssistantPdfJobServer(
        JSONObject().put("steps", JSONArray()), listOf(AssistantPdfJobServer.Input("synthetic.pdf", "application/pdf", byteArrayOf(1))),
        ::asset, {}, {}, failed, ocr)

    @Test fun manualWorkspaceActuallyRunsTheFrozenNativeProfileWithPrivateHttpHeaders() {
        val profiles = mutableListOf<String>()
        OfflinePdfServer(PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_BALANCED, { _, profile -> profiles += profile; listOf(word()) }), ::asset).use { server ->
            val home = request(server.authority, "/")
            assertEquals(200, home.status); assertTrue(String(home.body).startsWith("<!doctype html>"))
            val token = token(home); assertTrue(token.matches(Regex("[a-f0-9]{64}")))
            val config = request(server.authority, "/_ripple/ocr/$token/config", token = token)
            assertEquals("screen-balanced", JSONObject(String(config.body)).getString("engine"))
            val response = request(server.authority, "/_ripple/ocr/$token/page/${"1".repeat(32)}", "POST", png(), token)
            assertEquals(200, response.status)
            assertEquals("OFFLINE", JSONObject(String(response.body)).getString("text"))
            assertEquals(listOf(OcrProfiles.BALANCED), profiles)
            assertTrue(response.headers.contains("Cache-Control: no-store"))
            assertTrue(response.headers.contains("Cross-Origin-Resource-Policy: same-origin"))
            assertFalse(response.headers.contains("Access-Control-Allow-Origin"))
        }
    }
    @Test fun manualOcrNeverAcceptsForeignOriginMissingTokenOrUnrelatedDocumentPost() {
        OfflinePdfServer(PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> error("Unapproved request") }), ::asset).use { server ->
            val token = token(request(server.authority, "/")); val path = "/_ripple/ocr/$token/page/${"1".repeat(32)}"; val data = png()
            assertEquals(403, request(server.authority, path, "POST", data).status)
            assertEquals(403, request(server.authority, path, "POST", data, token, "https://foreign.invalid").status)
            assertEquals(403, request(server.authority, path, "POST", data, token, null).status)
            assertEquals(400, request(server.authority, path, "POST", data, token, host = "evil.invalid").status)
            assertEquals(400, request(server.authority, "/documents/private.pdf", "POST", data, token).status)
            assertEquals(404, request(server.authority, "/private-document.pdf").status)
        }
    }
    @Test fun assistantHtmlNeedsAssetAuthorityBeforeItCanDiscloseItsIndependentOcrCapability() {
        job(PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> emptyList() })).use { server ->
            val jobToken = URI(server.entryUrl).rawQuery.substringAfter("job=")
            for (credential in listOf(null, "", jobToken, "doc-" + "0".repeat(64))) {
                val denied = request(server.authority, "/", assetAccess = credential)
                assertEquals(403, denied.status); assertEquals(0, denied.body.size)
            }
            val authorized = request(server.authority, "/", assetAccess = server.assetAccess)
            assertEquals(200, authorized.status)
            val ocrToken = token(authorized)
            assertTrue(ocrToken.matches(Regex("[a-f0-9]{64}")))
            assertNotEquals(jobToken, ocrToken); assertFalse(String(authorized.body).contains(server.assetAccess))
            assertEquals(403, request(server.authority, "/_ripple/ocr/$ocrToken/config", token = server.assetAccess).status)
            server.revokeAssetAccess()
            assertEquals(403, request(server.authority, "/", assetAccess = server.assetAccess).status)
        }
    }

    @Test fun assistantOcrUsesItsOwnCapabilityAndDefaultPlanInputContractsStayIntact() {
        job(PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> listOf(word()) })).use { server ->
            val ocrToken = token(request(server.authority, "/", assetAccess = server.assetAccess))
            val jobToken = URI(server.entryUrl).rawQuery.substringAfter("job=")
            assertNotEquals(jobToken, ocrToken)
            assertEquals(403, request(server.authority, "/_ripple/ocr/$ocrToken/config", token = jobToken).status)
            val response = request(server.authority, "/_ripple/ocr/$ocrToken/page/${"1".repeat(32)}", "POST", png(), ocrToken)
            assertEquals(200, response.status)
            assertEquals(403, request(server.authority, "/_ripple/job/$jobToken/inputs/0", token = ocrToken).status)
        }
    }
    @Test fun closingManualOwnerInterruptsOcrAndRefusesFurtherConnections() {
        val entered = CountDownLatch(1); val executor = Executors.newSingleThreadExecutor()
        val server = OfflinePdfServer(PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> entered.countDown(); CountDownLatch(1).await(); listOf(word()) }), ::asset)
        try {
            val token = token(request(server.authority, "/")); val bytes = png()
            val future = executor.submit { runCatching { request(server.authority, "/_ripple/ocr/$token/page/${"1".repeat(32)}", "POST", bytes, token) } }
            assertTrue(entered.await(3, TimeUnit.SECONDS)); server.close()
            future.get(3, TimeUnit.SECONDS)
            assertThrows(IOException::class.java) { Socket("127.0.0.1", server.authority.substringAfter(':').toInt()).close() }
        } finally { server.close(); executor.shutdownNow() }
    }
    @Test fun terminalAssistantCancellationRetiresItsOcrCapabilityToo() {
        var reason: AssistantPdfJobServer.FailureReason? = null
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val executor = Executors.newSingleThreadExecutor()
        try { job(PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ ->
            entered.countDown()
            while (release.count > 0) try { release.await() } catch (_: InterruptedException) { }
            listOf(word())
        }), { reason = it }).use { server ->
            val token = token(request(server.authority, "/", assetAccess = server.assetAccess))
            val jobToken = URI(server.entryUrl).rawQuery.substringAfter("job=")
            val page = png()
            val late = executor.submit<Response> { request(server.authority, "/_ripple/ocr/$token/page/${"1".repeat(32)}", "POST", page, token) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val payload = "{\"cancelled\":true}".toByteArray()
            Socket("127.0.0.1", server.authority.substringAfter(':').toInt()).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().apply {
                    write(("POST /_ripple/job/$jobToken/fail HTTP/1.1\r\nHost: ${server.authority}\r\nOrigin: http://${server.authority}\r\nX-Ripple-Job: $jobToken\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\n\r\n").toByteArray())
                    write(payload); flush()
                }
                assertTrue(socket.getInputStream().readBytes().toString(Charsets.UTF_8).startsWith("HTTP/1.1 200"))
            }
            assertEquals(AssistantPdfJobServer.FailureReason.USER_CANCELLED, reason)
            release.countDown()
            assertEquals(410, late.get(3, TimeUnit.SECONDS).status)
            assertEquals(410, request(server.authority, "/_ripple/ocr/$token/config", token = token).status)
        } } finally { release.countDown(); executor.shutdownNow() }
    }
    @Test fun ownersUseDistinctCapabilitiesAndCannotCancelEachOthersPages() {
        PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> emptyList() }).use { first ->
            PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_QUALITY, { _, _ -> emptyList() }).use { second ->
                OfflinePdfServer(first, ::asset).use { a -> OfflinePdfServer(second, ::asset).use { b ->
                    val firstToken = token(request(a.authority, "/")); val secondToken = token(request(b.authority, "/"))
                    assertNotEquals(firstToken, secondToken)
                    assertEquals(403, request(b.authority, "/_ripple/ocr/$firstToken/cancel/${"1".repeat(32)}", "POST", token = firstToken).status)
                    assertEquals(200, request(b.authority, "/_ripple/ocr/$secondToken/config", token = secondToken).status)
                } }
            }
        }
    }
}
