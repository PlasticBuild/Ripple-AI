package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.RectF
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PdfNativeOcrTest {
    private val authority = "127.0.0.1:12345"
    private val first = "a".repeat(32)
    private val second = "b".repeat(32)
    private fun token(owner: PdfNativeOcr): String = owner.injectHtml(ByteArrayInputStream("<!doctype html><html><head></head></html>".toByteArray()))
        .toString(Charsets.UTF_8).substringAfter("content=\"").substringBefore('"')
    private fun word(text: String = "RIPPLE", b: RectF = RectF(2f, 2f, 30f, 12f)) = object : OcrWord {
        override fun text() = text
        override fun bounds() = RectF(b)
    }
    private fun png(): ByteArray = ByteArrayOutputStream().use { bytes ->
        Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).let { image ->
            try { check(image.compress(Bitmap.CompressFormat.PNG, 100, bytes)) } finally { image.recycle() }
        }
        bytes.toByteArray()
    }
    private fun request(owner: PdfNativeOcr, token: String, route: String, bytes: ByteArray = byteArrayOf(),
        method: String = if (route == "config") "GET" else "POST", change: Map<String, String> = emptyMap(), length: Int = bytes.size): PdfNativeOcr.Response {
        val headers = mapOf("host" to authority, "origin" to "http://$authority", "sec-fetch-site" to "same-origin",
            "x-ripple-ocr" to token, "content-type" to "image/png") + change
        return owner.respond(authority, method, "/_ripple/ocr/$token/$route", headers, length, ByteArrayInputStream(bytes))
    }
    @Test fun configFreezesEngineAndAdvertisesExactBoundsWithoutInvokingRecognition() {
        PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_BALANCED, { _, _ -> error("Config started OCR") }).use { owner ->
            val response = request(owner, token(owner), "config")
            assertEquals(200, response.status)
            val config = JSONObject(String(response.bytes))
            assertEquals("screen-balanced", config.getString("engine"))
            assertEquals("auto", config.getString("language"))
            assertEquals(12 * 1024 * 1024, config.getInt("maxImageBytes"))
            assertEquals(16_777_216L, config.getLong("maxPixels"))
        }
    }
    @Test fun tokenOriginFetchSiteAndQueryMustMatchBeforePixelsAreRead() {
        PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> error("Unauthorized OCR") }).use { owner ->
            val token = token(owner)
            listOf(mapOf("x-ripple-ocr" to "0".repeat(64)), mapOf("origin" to "https://foreign.invalid"),
                mapOf("sec-fetch-site" to "cross-site"), mapOf("host" to "wrong-host")).forEach { change ->
                assertEquals(403, request(owner, token, "page/$first", png(), change = change).status)
            }
            assertEquals(403, request(owner, token, "config?extra=1").status)
        }
    }
    @Test fun defaultEngineNeverCallsNativeAndBodyLimitsRejectBeforeDecode() {
        PdfNativeOcr(PdfOcrSettings.Engine.TESSERACT, { _, _ -> error("Default engine changed") }).use { owner ->
            assertEquals(409, request(owner, token(owner), "page/$first", png()).status)
        }
        PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> error("Rejected pixels decoded") }).use { owner ->
            val token = token(owner)
            assertEquals(400, request(owner, token, "page/$first", length = PdfNativeOcr.MAX_IMAGE_BYTES + 1).status)
            assertEquals(400, request(owner, token, "page/$first", png(), change = mapOf("content-type" to "image/jpeg")).status)
            assertEquals(422, request(owner, token, "page/$first", byteArrayOf(1, 2, 3)).status)
        }
    }
    @Test fun dimensionsBoundAllocationWithoutMultiplicationOverflow() {
        assertTrue(PdfNativeOcr.validDimensions(4096, 4096))
        assertTrue(PdfNativeOcr.validDimensions(8192, 2048))
        assertFalse(PdfNativeOcr.validDimensions(8192, 8192))
        assertFalse(PdfNativeOcr.validDimensions(Int.MAX_VALUE, Int.MAX_VALUE))
        assertFalse(PdfNativeOcr.validDimensions(0, 20))
    }
    @Test fun selectedProfileActuallyRunsAndItsOwnedBitmapIsRecycled() {
        var bitmap: Bitmap? = null
        val seen = mutableListOf<String>()
        PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_QUALITY, { image, profile -> bitmap = image; seen += profile; listOf(word()) }).use { owner ->
            val token = token(owner)
            val response = request(owner, token, "page/$first", png())
            assertEquals(200, response.status)
            assertEquals(listOf(OcrProfiles.QUALITY), seen)
            assertTrue(requireNotNull(bitmap).isRecycled)
            val record = JSONObject(String(response.bytes))
            assertEquals("RIPPLE", record.getString("text"))
            assertEquals(40, record.getInt("width")); assertEquals(20, record.getInt("height"))
            assertEquals(409, request(owner, token, "page/$first", png()).status)
        }
    }
    @Test fun escapedHocrKeepsWordGeometryAndReadingTextWithoutExecutingMarkup() {
        val record = PdfNativeOcr.result(100, 30, listOf(word("<script>&\"'", RectF(2f, 3f, 40f, 20f)), word("next", RectF(45f, 3f, 80f, 20f))))
        assertEquals("<script>&\"' next", record.getString("text"))
        val hocr = record.getString("hocr")
        assertTrue(hocr.contains("bbox 2 3 40 20")); assertTrue(hocr.contains("bbox 45 3 80 20"))
        assertTrue(hocr.contains("&lt;script&gt;&amp;&quot;&#39;")); assertFalse(hocr.contains("<script>"))
    }
    @Test fun invalidOrUnboundedEngineOutputIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { PdfNativeOcr.result(40, 20, List(4097) { word() }) }
        assertThrows(IllegalArgumentException::class.java) { PdfNativeOcr.result(40, 20, listOf(word("bad", RectF(Float.NaN, 0f, 2f, 2f)))) }
        assertThrows(IllegalArgumentException::class.java) { PdfNativeOcr.result(40, 20, listOf(word("bad", RectF(0f, 0f, 41f, 20f)))) }
        assertThrows(IllegalArgumentException::class.java) { PdfNativeOcr.result(40, 20, List(30) { word("x".repeat(4096)) }) }
    }
    @Test fun cancelBeforePageArrivalCannotStartLateWork() {
        PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> error("Cancelled page ran") }).use { owner ->
            val token = token(owner)
            assertEquals(200, request(owner, token, "cancel/$first").status)
            assertEquals(408, request(owner, token, "page/$first", png()).status)
        }
    }
    @Test fun cancelInterruptsOnlyMatchingActiveWorkAndRecyclesBitmap() {
        val entered = CountDownLatch(1); val firstCall = AtomicBoolean(true)
        var bitmap: Bitmap? = null
        val executor = Executors.newSingleThreadExecutor()
        try {
            PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { image, _ ->
                bitmap = image
                if (firstCall.getAndSet(false)) { entered.countDown(); CountDownLatch(1).await() }
                listOf(word())
            }).use { owner ->
                val token = token(owner); val bytes = png()
                val response = executor.submit<PdfNativeOcr.Response> { request(owner, token, "page/$first", bytes) }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertEquals(409, request(owner, token, "page/$second", bytes).status)
                assertEquals(200, request(owner, token, "cancel/$first").status)
                assertEquals(408, response.get(3, TimeUnit.SECONDS).status)
                assertTrue(requireNotNull(bitmap).isRecycled)
                assertEquals(200, request(owner, token, "page/$second", bytes).status)
            }
        } finally { executor.shutdownNow() }
    }
    @Test fun staleCancelDoesNotInterruptAStartedSuccessor() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val secondCall = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        try {
            PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ ->
                if (secondCall.get()) { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
                listOf(word())
            }).use { owner ->
                val token = token(owner); val bytes = png()
                assertEquals(200, request(owner, token, "page/$first", bytes).status)
                secondCall.set(true)
                val response = executor.submit<PdfNativeOcr.Response> { request(owner, token, "page/$second", bytes) }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertEquals(200, request(owner, token, "cancel/$first").status)
                release.countDown()
                assertEquals(200, response.get(3, TimeUnit.SECONDS).status)
            }
        } finally { release.countDown(); executor.shutdownNow() }
    }
    @Test fun cancelledUncooperativeReaderKeepsBitmapAndGlobalReservationUntilItActuallyReturns() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        var bitmap: Bitmap? = null
        val executor = Executors.newSingleThreadExecutor()
        val firstOwner = PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { image, _ ->
            bitmap = image; entered.countDown()
            while (release.count > 0) try { release.await() } catch (_: InterruptedException) { /* Native callback has not stopped yet. */ }
            listOf(word())
        })
        try {
            PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_BALANCED, { _, _ -> listOf(word()) }).use { successor ->
                val token = token(firstOwner); val otherToken = token(successor); val bytes = png()
                val response = executor.submit<PdfNativeOcr.Response> { request(firstOwner, token, "page/$first", bytes) }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertEquals(200, request(firstOwner, token, "cancel/$first").status)
                assertFalse(requireNotNull(bitmap).isRecycled)
                assertFalse(response.isDone)
                assertEquals(409, request(successor, otherToken, "page/$first", bytes).status)
                release.countDown()
                assertEquals(408, response.get(3, TimeUnit.SECONDS).status)
                assertTrue(requireNotNull(bitmap).isRecycled)
                assertEquals(200, request(successor, otherToken, "page/$second", bytes).status)
            }
        } finally { release.countDown(); firstOwner.close(); executor.shutdownNow() }
    }
    @Test fun closeRejectsLateResultsAndDoesNotRestartTheSession() {
        val entered = CountDownLatch(1); var bitmap: Bitmap? = null
        val executor = Executors.newSingleThreadExecutor()
        val owner = PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_BALANCED, { image, _ ->
            bitmap = image; entered.countDown(); CountDownLatch(1).await(); listOf(word())
        })
        try {
            val token = token(owner); val bytes = png()
            val response = executor.submit<PdfNativeOcr.Response> { request(owner, token, "page/$first", bytes) }
            assertTrue(entered.await(3, TimeUnit.SECONDS)); owner.close(); owner.close()
            assertEquals(410, response.get(3, TimeUnit.SECONDS).status)
            assertTrue(requireNotNull(bitmap).isRecycled)
            assertEquals(410, request(owner, token, "config").status)
        } finally { owner.close(); executor.shutdownNow() }
    }
    @Test fun pageDeadlineInterruptsRecognitionAndRejectsItsLateOutput() {
        PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> CountDownLatch(1).await(); listOf(word()) }, timeoutMillis = 100).use { owner ->
            assertEquals(408, request(owner, token(owner), "page/$first", png()).status)
        }
    }
    @Test fun bootstrapPreservesDoctypeAndNeverIncludesDocumentOrFilePaths() {
        PdfNativeOcr(PdfOcrSettings.Engine.SCREEN_FAST, { _, _ -> emptyList() }).use { owner ->
            val bytes = owner.injectHtml(ByteArrayInputStream("<!doctype html><html><head><title>Ripple</title></head></html>".toByteArray()))
            val html = String(bytes)
            assertTrue(html.startsWith("<!doctype html><html><head><meta"))
            assertEquals(1, Regex("ripple-pdf-ocr-token").findAll(html).count())
            assertTrue(Regex("content=\"[a-f0-9]{64}\"").containsMatchIn(html))
            assertFalse(html.contains("filesDir")); assertFalse(html.contains("/_ripple/job/"))
            assertThrows(IllegalArgumentException::class.java) { owner.injectHtml(ByteArrayInputStream(bytes)) }
        }
    }
}
