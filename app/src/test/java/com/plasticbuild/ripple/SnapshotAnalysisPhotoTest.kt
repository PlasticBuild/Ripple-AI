package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.plasticbuild.ripple.SnapshotAnalysisEngine.AnalysisPhoto
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SnapshotAnalysisPhotoTest {
    private fun cached() = SnapshotAnalysis("id", 10, 1800, 1200, 30,
        ocrStatus = "complete", translationStatus = "pending",
        descriptionStatus = "complete", modelRevision = "current")

    @Test fun translationOnlyRetryNeedsNeitherAnImageNorAVisualRoute() = runBlocking {
        val previous = cached()
        AnalysisPhoto { error("Translation must use saved OCR") }.use { photo ->
            assertNull(photo.forOcr(previous, false))
            assertFalse(SnapshotAnalysisEngine.needsDescription(previous, false) { it == "current" })
        }
    }

    @Test fun missingDescriptionWithNoRouteDoesNotRequireAReadAndStaleRevisionsStillRequestWork() = runBlocking {
        val unavailable = cached().copy(descriptionStatus = "unavailable")
        AnalysisPhoto { error("No model is available") }.use { photo ->
            assertNull(photo.forOcr(unavailable, false))
            assertTrue(SnapshotAnalysisEngine.needsDescription(unavailable, false) { error("Not complete") })
        }
        assertTrue(SnapshotAnalysisEngine.needsDescription(cached(), false) { false })
    }

    @Test fun forcedOcrAndDescriptionShareOneReadAndReleasePixelsBeforeGeneration() = runBlocking {
        var decodes = 0
        val source = Bitmap.createBitmap(1800, 1200, Bitmap.Config.ARGB_8888)
        val photo = AnalysisPhoto { decodes++; source }
        photo.use {
            assertSame(source, it.forOcr(cached(), true))
            assertTrue(SnapshotAnalysisEngine.needsDescription(cached(), true) { error("Forced") })
            assertSame(source, it.image())
            assertEquals(1, decodes)
            val jpeg = it.encodeAndRelease(null) { error("Manual work must not wait for idle") }
            assertTrue(source.isRecycled)
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, size)
            assertEquals("image/jpeg", size.outMimeType)
            assertEquals(1024, size.outWidth)
            assertEquals(682, size.outHeight)
        }
        assertThrows(IllegalStateException::class.java) { runBlocking { photo.image() } }
        assertEquals(1, decodes)
    }

    @Test fun mixedBatchSkipsTheTextOnlyWaitAndReleasesOnlyAfterRealVisionWork() = runBlocking {
        var waits = 0
        var releases = 0
        val model = ChatHistoryOptimizer.ModelUse({ waits++ }, { releases++ })
        try {
            AnalysisPhoto { error("No pixels required") }.use {
                assertNull(it.forOcr(cached(), false))
                assertFalse(SnapshotAnalysisEngine.needsDescription(cached(), false) { true })
            }
            assertEquals(0, waits)
            assertEquals(0, releases)
            val source = Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888)
            AnalysisPhoto { source }.use {
                assertSame(source, it.image())
                it.encodeAndRelease(model) { assertTrue(source.isRecycled) }
            }
            assertEquals(1, waits)
        } finally { model.finish() }
        assertEquals(1, releases)
    }

    @Test fun settlingRespectsTimeAlreadySpentOnPrefetchAndTextWork() {
        assertEquals(2000L, SnapshotAnalysisEngine.remainingSettleMs(100, 100))
        assertEquals(250L, SnapshotAnalysisEngine.remainingSettleMs(100, 1850))
        assertEquals(0L, SnapshotAnalysisEngine.remainingSettleMs(100, 2100))
        assertEquals(0L, SnapshotAnalysisEngine.remainingSettleMs(100, 60000))
    }

    @Test fun screenWakeDuringTheWaitDropsPixelsWithoutRetiringTheVisibleModel() = runBlocking {
        var eligible = true
        val model = ChatHistoryOptimizer.ModelUse({ eligible = false }, { error("No generation") })
        val source = Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888)
        try {
            AnalysisPhoto { source }.use {
                it.image()
                it.encodeAndRelease(model) { if (!eligible) throw CancellationException("awake") }
            }
            fail("Screen wake must abort")
        } catch (_: CancellationException) {
            assertFalse(eligible)
            assertTrue(source.isRecycled)
        } finally { model.finish() }
    }

    @Test fun missingPhotoFailsBeforeOcrOrVisionCanClaimSuccess() {
        assertThrows(IOException::class.java) {
            runBlocking {
                AnalysisPhoto { null }.use { it.forOcr(cached().copy(ocrStatus = "failed"), false) }
            }
        }
        assertThrows(IOException::class.java) {
            runBlocking { AnalysisPhoto { null }.use { it.image() } }
        }
    }

    @Test fun cancellationDuringDecodeReleasesTheNewPhotoWithoutStartingOcr() = runBlocking {
        val source = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        var reachedOcr = false
        val job = launch {
            AnalysisPhoto {
                currentCoroutineContext().cancel()
                source
            }.use { photo ->
                photo.forOcr(cached(), true)
                reachedOcr = true
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(reachedOcr)
        assertTrue(source.isRecycled)
    }

    @Test fun cancelledOwnerDoesNotDecodeOrHandOutARecycledBuffer() = runBlocking {
        var decodes = 0
        val job = launch {
            AnalysisPhoto { decodes++; null }.use { photo ->
                currentCoroutineContext().cancel()
                photo.image()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(0, decodes)
    }
}
