package com.plasticbuild.ripple

import android.app.job.JobScheduler
import android.graphics.Rect
import com.plasticbuild.ripple.data.Snapshot
import com.plasticbuild.ripple.ui.components.TextNode
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnapshotAnalysisEngineTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val snapshot = Snapshot("a-photo", 1234, 4096, 3072, 500000)
    private fun partial() = SnapshotAnalysis(snapshot.id, snapshot.capturedAt, snapshot.width, snapshot.height, 2345,
        blocks = listOf(SnapshotAnalysisBlock("sakalı test etmek", 20, 40, 800, 100, "testing the beard", "tr")),
        ocrStatus = "complete", translationStatus = "complete", descriptionStatus = "unavailable",
        notes = listOf("Install the optional on-device AI model to describe this image."))

    @Test fun partialCacheRetainsOriginalLanguageTranslationAndPixelGeometry() {
        val original = partial()
        assertEquals(original, SnapshotAnalysis.parse(original.json()))
        assertFalse(original.complete)
        assertTrue(original.matches(snapshot))
        assertFalse(original.matches(snapshot.copy(capturedAt = 1235)))
        assertFalse(original.matches(snapshot.copy(width = 2048)))
    }
    @Test fun malformedOutOfPhotoRectanglesAreRejected() {
        val json = JSONObject(partial().json())
        json.getJSONArray("blocks").getJSONObject(0).put("right", 999999)
        try { SnapshotAnalysis.parse(json.toString()); fail("A cache must not render text outside the original image") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun scaledOcrCoordinatesMapBackWithoutJoiningSeparateColumns() {
        val nodes = listOf(TextNode("left", "Left column", Rect(10, 20, 100, 60), emptyList()),
            TextNode("right", "Right column", Rect(600, 20, 800, 60), emptyList()))
        val blocks = SnapshotAnalysisEngine.blocks(nodes, snapshot, 2048, 1536)
        assertEquals(2, blocks.size)
        assertEquals(SnapshotAnalysisBlock("Left column", 20, 40, 200, 120), blocks[0])
        assertEquals(SnapshotAnalysisBlock("Right column", 1200, 40, 1600, 120), blocks[1])
        assertTrue(blocks[0].right < blocks[1].left)
    }
    @Test fun invalidOcrRegionsAndUnboundedTextAreNotPersisted() {
        val nodes = listOf(TextNode("outside", "outside", Rect(-10, -10, -1, -1), emptyList()),
            TextNode("huge", "x".repeat(16001), Rect(1, 1, 20, 20), emptyList()),
            TextNode("valid", "Original text", Rect(1, 1, 20, 20), emptyList()))
        assertEquals(listOf("Original text"), SnapshotAnalysisEngine.blocks(nodes, snapshot, 2048, 1536).map { it.text })
    }
    @Test fun automaticPhotoAnalysisNeedsChargingAndIdleButNoNetwork() {
        val scheduler = app.getSystemService(JobScheduler::class.java)
        scheduler.cancelAll()
        SnapshotAnalysisEngine.setEnabled(app, true)
        val job = requireNotNull(scheduler.getPendingJob(SnapshotAnalysisEngine.JOB_ID))
        assertTrue(job.isRequireCharging)
        assertTrue(job.isRequireDeviceIdle)
        assertTrue(job.isRequireBatteryNotLow)
        assertTrue(job.isPersisted)
        assertNull(job.requiredNetwork)
        assertEquals(15 * 60_000L, job.intervalMillis)
        SnapshotAnalysisEngine.setEnabled(app, false)
        assertNull(scheduler.getPendingJob(SnapshotAnalysisEngine.JOB_ID))
    }
    @Test fun historyAndPhotosShareOneBackgroundLeaseAndYieldToForegroundChat() = runBlocking {
        val history = Job(); val photo = Job()
        try {
            assertTrue(ChatHistoryOptimizer.claimBackground(history))
            assertFalse(ChatHistoryOptimizer.claimBackground(photo))
            ChatHistoryOptimizer.foregroundRequest { assertTrue(history.isCancelled) }
            assertFalse(ChatHistoryOptimizer.claimBackground(photo)) // Still unwinding until owner releases.
            ChatHistoryOptimizer.releaseBackground(history)
            assertTrue(ChatHistoryOptimizer.claimBackground(photo))
            ChatHistoryOptimizer.releaseBackground(history) // Old cleanup cannot release a newer owner.
            assertFalse(ChatHistoryOptimizer.claimBackground(Job().also { it.cancel() }))
        } finally { ChatHistoryOptimizer.releaseBackground(photo); history.cancel(); photo.cancel() }
    }
    @Test fun retryRetainsGoodTranslationsOnlyForTheSameOriginalTextAndBox() {
        val previous = partial().blocks
        val fresh = listOf(previous[0].copy(translatedText = null, sourceLanguage = null),
            previous[0].copy(text = "different words", translatedText = null),
            previous[0].copy(left = 21, translatedText = null))
        val merged = SnapshotAnalysisEngine.preserveTranslations(fresh, previous)
        assertEquals("testing the beard", merged[0].translatedText)
        assertEquals("tr", merged[0].sourceLanguage)
        assertNull(merged[1].translatedText)
        assertNull(merged[2].translatedText)
    }
    @Test fun unavailableModelsDoNotSpinButNewPacksAndInterruptedStagesRetry() {
        val cached = partial().copy(availableModelsKey = "same", completedAt = 10000)
        assertFalse(SnapshotAnalysisEngine.shouldRetry(cached, "same", 20000))
        assertTrue(SnapshotAnalysisEngine.shouldRetry(cached, "new-pack", 20000))
        assertTrue(SnapshotAnalysisEngine.shouldRetry(cached.copy(translationStatus = "pending"), "same", 20000))
        val failed = cached.copy(descriptionStatus = "failed")
        assertFalse(SnapshotAnalysisEngine.shouldRetry(failed, "same", 20000))
        assertTrue(SnapshotAnalysisEngine.shouldRetry(failed, "same", 6 * 60 * 60_000L + 10000))
    }
    @Test fun visiblyTruncatedDescriptionsAreNotMarkedFinished() {
        assertTrue(SnapshotAnalysisEngine.descriptionFinished("An Android settings page is visible."))
        assertFalse(SnapshotAnalysisEngine.descriptionFinished("An Android settings page with a"))
        assertFalse(SnapshotAnalysisEngine.descriptionFinished(""))
    }
}
