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
    private suspend fun scan(
        photos: List<Snapshot>, after: String?, save: (String) -> Unit,
        withVision: suspend (suspend () -> Unit) -> Unit = { it() },
        analyze: suspend (Snapshot) -> Boolean = { true },
        needsWork: suspend (Snapshot) -> Boolean,
    ) = SnapshotAnalysisEngine.scanBatch(photos, after, save, withVision, analyze, needsWork)

    @Test fun completeAndModelBlockedPhotosSkipVisionAndPackQueries() = runBlocking {
        val entries = ('a'..'l').map { snapshot.copy(id = it.toString()) }
        val checked = mutableListOf<String?>()
        var modelChecks = 0
        val models = SnapshotAnalysisEngine.BatchModels(
            isCurrent = { checked.add(it); true },
            hasModel = { modelChecks++; false },
            available = { error("No need to probe language packs") },
        )
        val cursors = mutableListOf<String>()
        scan(entries, null, { cursors.add(it) },
            withVision = { error("No work must not acquire or release a model") }) { photo ->
            val saved = partial().copy(snapshotId = photo.id)
            val cached = if (photo.id >= "j") saved else saved.copy(descriptionStatus = "complete",
                modelRevision = if (photo.id < "e") "first" else "second")
            models.needsWork(photo, cached)
        }
        assertEquals(listOf("first", "second"), checked)
        assertEquals(1, modelChecks)
        assertEquals(listOf("l"), cursors)
    }

    @Test fun staleOrMissingAnalysisNeedsWorkEvenIfItsOldModelWasCurrent() = runBlocking {
        val old = partial().copy(descriptionStatus = "complete", modelRevision = "installed")
        var checks = 0
        val models = SnapshotAnalysisEngine.BatchModels(
            isCurrent = { error("A mismatched result cannot suppress analysis") },
            hasModel = { error("A different photo still needs OCR") },
            available = { checks++; null },
        )
        assertTrue(models.needsWork(snapshot, null))
        assertTrue(models.needsWork(snapshot.copy(capturedAt = 9999L), old))
        assertTrue(models.needsWork(snapshot.copy(width = 321), old))
        assertTrue(models.needsWork(snapshot.copy(height = 123), partial()))
        assertEquals(1, checks) // One unavailable fingerprint must not trigger twelve timed probes.
    }

    @Test fun oneVisionRequestStartsAfterFirstPendingPhotoAndStopsAtTwo() = runBlocking {
        val entries = ('a'..'f').map { snapshot.copy(id = it.toString()) }
        val events = mutableListOf<String>()
        scan(entries, null, { events.add("cursor " + it) },
            withVision = { run -> events.add("open"); run(); events.add("close") },
            analyze = { events.add("process " + it.id); true }) {
            events.add("inspect " + it.id)
            it.id == "b" || it.id >= "d"
        }
        assertEquals(listOf("inspect a", "inspect b", "open", "process b", "inspect c",
            "inspect d", "process d", "close", "cursor d"), events)
    }

    @Test fun cancelledAdmissionAndAbortedPhotoLeaveTheCandidateForRetry() = runBlocking {
        val entries = ('a'..'e').map { snapshot.copy(id = it.toString()) }
        val cursors = mutableListOf<String>()
        try {
            scan(entries, null, { cursors.add(it) },
                withVision = { throw kotlinx.coroutines.CancellationException("Local AI stopped") }) { it.id == "b" }
            fail("Admission cancellation was swallowed")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(listOf("a"), cursors)
        }
        val attempts = mutableListOf<String>()
        scan(entries, cursors.last(), { cursors.add(it) },
            analyze = { attempts.add(it.id); it.id != "d" }) { it.id != "c" }
        assertEquals(listOf("b", "d"), attempts)
        assertEquals(listOf("a", "c"), cursors)
    }

    @Test fun emptyAndAlreadyScannedLibrariesAvoidCursorWrites() = runBlocking {
        val writes = mutableListOf<String>()
        scan(emptyList(), null, { writes.add(it) }) { error("No photo") }
        scan(listOf(snapshot), snapshot.id, { writes.add(it) }) { false }
        assertTrue(writes.isEmpty())
    }

    @Test fun scanWrapsAndCheckpointsOnlyOnceAtTheWorkLimit() = runBlocking {
        val entries = listOf("b", "c", "a", "d").map { snapshot.copy(id = it) }
        val visited = mutableListOf<String>()
        val writes = mutableListOf<String>()
        scan(entries, "c", { writes.add(it) }) {
            visited.add(it.id)
            it.id != "a"
        }
        assertEquals(listOf("d", "a", "b"), visited)
        assertEquals(listOf("b"), writes)
    }

    @Test fun scanStopsAtTwelveAndDoesNotSkipAnInterruptedPhoto() = runBlocking {
        val entries = ('a'..'z').map { snapshot.copy(id = it.toString()) }
        val writes = mutableListOf<String>()
        scan(entries, "missing", { writes.add(it) }) { false }
        assertEquals(listOf("l"), writes)
        try {
            scan(entries, writes.last(), { writes.add(it) }) {
                if (it.id == "n") throw kotlinx.coroutines.CancellationException("Foreground request")
                false
            }
            fail("Cancellation was swallowed")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(listOf("l", "m"), writes)
        }
    }

    @Test fun automaticPhotoAnalysisNeedsChargingAndIdleButNoNetwork() {
        val scheduler = app.getSystemService(JobScheduler::class.java)
        scheduler.cancelAll()
        SnapshotAnalysisEngine.libraryChanged(app, true)
        SnapshotAnalysisEngine.setEnabled(app, true)
        val job = requireNotNull(scheduler.getPendingJob(SnapshotAnalysisEngine.JOB_ID))
        assertTrue(job.isRequireCharging)
        assertTrue(job.isRequireDeviceIdle)
        assertTrue(job.isRequireBatteryNotLow)
        assertTrue(job.isPersisted)
        assertNull(job.requiredNetwork)
        assertEquals(15 * 60_000L, job.intervalMillis)
        SnapshotAnalysisEngine.libraryChanged(app, false)
        assertNull(scheduler.getPendingJob(SnapshotAnalysisEngine.JOB_ID))
        SnapshotAnalysisEngine.ensure(app)
        assertNull(scheduler.getPendingJob(SnapshotAnalysisEngine.JOB_ID))
        SnapshotAnalysisEngine.libraryChanged(app, true)
        assertNotNull(scheduler.getPendingJob(SnapshotAnalysisEngine.JOB_ID))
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
    @Test fun translationWaitingForFailedOcrCannotBypassTheAutomaticRetryDelay() {
        val cached = partial().copy(availableModelsKey = "same", completedAt = 10000,
            ocrStatus = "failed", translationStatus = "pending", descriptionStatus = "complete")
        val soon = cached.completedAt + 15 * 60_000L
        val cooldown = cached.completedAt + 6 * 60 * 60_000L
        assertFalse(SnapshotAnalysisEngine.shouldRetry(cached, "same", soon))
        assertFalse(SnapshotAnalysisEngine.shouldRetry(cached, null, cooldown - 1))
        assertTrue(SnapshotAnalysisEngine.shouldRetry(cached, "same", cooldown))
        assertTrue(SnapshotAnalysisEngine.shouldRetry(cached, "new-pack", soon))
        assertTrue(SnapshotAnalysisEngine.shouldRetry(cached.copy(ocrStatus = "pending"), "same", soon))
        assertTrue(SnapshotAnalysisEngine.shouldRetry(cached.copy(ocrStatus = "complete"), "same", soon))
        assertTrue(SnapshotAnalysisEngine.shouldRetry(cached.copy(descriptionStatus = "pending"), "same", soon))
    }

    @Test fun visiblyTruncatedDescriptionsAreNotMarkedFinished() {
        assertTrue(SnapshotAnalysisEngine.descriptionFinished("An Android settings page is visible."))
        assertFalse(SnapshotAnalysisEngine.descriptionFinished("An Android settings page with a"))
        assertFalse(SnapshotAnalysisEngine.descriptionFinished(""))
    }
}
