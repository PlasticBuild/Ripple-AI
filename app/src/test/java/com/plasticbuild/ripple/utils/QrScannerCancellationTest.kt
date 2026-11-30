package com.plasticbuild.ripple.utils

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CancellationException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QrScannerCancellationTest {
    private val payload = "https://example.invalid/synthetic-qr-control"

    @Test fun cancellationBeforePixelsPropagatesWithoutRecyclingCallerBitmap() {
        val bitmap = blank()
        val stopped = CancellationException("already canceled")
        try {
            val generation = bitmap.generationId
            expectSameCancellation(stopped) { QrScanner.scanBitmapAll(bitmap) { throw stopped } }
            assertFalse(bitmap.isRecycled)
            assertEquals(generation, bitmap.generationId)
        } finally { bitmap.recycle() }
    }

    @Test fun cancellationIsNotSwallowedByAllocationTileOrStrategyExceptionHandlers() {
        // First luminance source ready, first tile, first real decoder strategy.
        // Throw ONCE: a swallowed cancellation cannot be rescued by the next checkpoint.
        for (boundary in listOf(4, 5, 6)) {
            val bitmap = blank()
            val stopped = CancellationException("boundary $boundary")
            var calls = 0
            try {
                expectSameCancellation(stopped) {
                    QrScanner.scanBitmapAll(bitmap) { if (++calls == boundary) throw stopped }
                }
                assertEquals(boundary, calls)
            } finally { bitmap.recycle() }
        }
    }

    @Test fun aNotFoundStrategyStillChecksCancellationBeforeStartingTheNextOne() {
        val bitmap = blank()
        val stopped = CancellationException("after first no-match decode")
        var calls = 0
        try {
            expectSameCancellation(stopped) {
                QrScanner.scanBitmapAll(bitmap) { if (++calls == 7) throw stopped }
            }
            assertEquals(7, calls)
        } finally { bitmap.recycle() }
    }

    @Test fun cancellationAfterTheLastStrategyDoesNotBecomeEmptySuccess() {
        val bitmap = blank()
        val stopped = CancellationException("after fourth no-match decode")
        var calls = 0
        try {
            expectSameCancellation(stopped) {
                QrScanner.scanBitmapAll(bitmap) { if (++calls == 13) throw stopped }
            }
            assertEquals(13, calls)
        } finally { bitmap.recycle() }
    }

    @Test fun callersCanPassTheirActualJobCancellationWithoutScannerCoroutineOwnership() {
        val bitmap = blank()
        val owner = Job()
        var calls = 0
        try {
            try {
                QrScanner.scanBitmapAll(bitmap) {
                    if (++calls == 6) owner.cancel()
                    owner.ensureActive()
                }
                fail("Cancellation must escape, not return no-match")
            } catch (_: CancellationException) { assertEquals(6, calls) }
            assertTrue(owner.isCancelled)
        } finally { owner.cancel(); bitmap.recycle() }
    }

    @Test fun defaultAndCheckedScansKeepThePublishedSyntheticPayloadAndExactBounds() {
        val bitmap = knownQr()
        try {
            val generation = bitmap.generationId
            val legacy = QrScanner.scanBitmapAll(bitmap)
            var checkpoints = 0
            val checked = QrScanner.scanBitmapAll(bitmap) { checkpoints++ }
            assertEquals(legacy, checked)
            assertEquals(1, checked.size)
            assertEquals(payload, checked.single().rawText)
            assertEquals(QrResult.Url(payload, "example.invalid/synthetic-qr-control"), checked.single().result)
            assertEquals(RectF(410f, 830f, 670f, 1090f), checked.single().bounds)
            assertTrue(checkpoints > 0)
            assertFalse(bitmap.isRecycled)
            assertEquals(generation, bitmap.generationId)
        } finally { bitmap.recycle() }
    }

    @Test fun cancellationDuringKnownQrScanDoesNotReturnPartialResults() {
        val bitmap = knownQr()
        val stopped = CancellationException("after first known-QR strategy")
        var calls = 0
        try {
            expectSameCancellation(stopped) {
                QrScanner.scanBitmapAll(bitmap) { if (++calls == 7) throw stopped }
            }
            assertEquals(7, calls)
        } finally { bitmap.recycle() }
    }

    @Test fun oneArgumentJvmMethodAndSingleResultCompatibilityRemainAvailable() {
        assertNotNull(QrScanner::class.java.getDeclaredMethod("scanBitmapAll", Bitmap::class.java))
        val bitmap = blank()
        try {
            assertTrue(QrScanner.scanBitmapAll(bitmap).isEmpty())
            assertNull(QrScanner.scanBitmap(bitmap))
        } finally { bitmap.recycle() }
    }

    private fun expectSameCancellation(expected: CancellationException, block: () -> Unit) {
        try { block(); fail("Cancellation was swallowed or returned as no-match") }
        catch (actual: CancellationException) { assertSame(expected, actual) }
    }

    private fun blank() = Bitmap.createBitmap(48, 72, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }

    private fun knownQr(): Bitmap {
        val bitmap = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 384, 384)
            val pixels = IntArray(384 * 384) { i -> if (matrix[i % 384, i / 384]) Color.BLACK else Color.WHITE }
            bitmap.setPixels(pixels, 0, 384, 348, 768, 384, 384)
            return bitmap
        } catch (error: Throwable) { bitmap.recycle(); throw error }
    }
}
