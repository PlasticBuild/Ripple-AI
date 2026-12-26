package com.plasticbuild.ripple

import com.plasticbuild.ripple.data.Snapshot
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

class LibraryWorkProgressTest {
    private fun cache() = SnapshotAnalysis("photo", 1, 100, 100, 2,
        ocrStatus = "complete", translationStatus = "complete", descriptionStatus = "complete",
        modelRevision = "quality", availableModelsKey = "installed-packs")

    private fun pending(cache: SnapshotAnalysis?, currentModel: Boolean, hasModel: Boolean, modelsKey: String?) =
        runBlocking {
            val models = SnapshotAnalysisEngine.BatchModels({ currentModel }, { hasModel }, { modelsKey })
            SnapshotQueuePolicy.pending(Snapshot("photo", 1, 100, 100, 125), cache, models)
        }

    @Test fun newAndInterruptedPhotosRemainPending() {
        assertTrue(pending(null, false, false, null))
        assertTrue(pending(cache().copy(translationStatus = "pending"), true, true, "installed-packs"))
    }
    @Test fun completedCurrentPhotosDoNotRerunJustBecauseAnUnrelatedPackChanged() {
        assertFalse(pending(cache(), true, true, "additional-pack"))
    }
    @Test fun absentOptionalModelDoesNotLeaveProgressStuckForever() {
        val noDescription = cache().copy(descriptionStatus = "unavailable", modelRevision = null)
        assertFalse(pending(noDescription, false, false, "changed-language-packs"))
        assertTrue(pending(noDescription, false, true, "new-model"))
    }
    @Test fun unavailableTranslationBecomesEligibleOnlyWhenPacksChange() {
        val noTranslation = cache().copy(translationStatus = "unavailable")
        assertFalse(pending(noTranslation, true, true, "installed-packs"))
        assertFalse(pending(noTranslation, true, true, null))
        assertTrue(pending(noTranslation, true, true, "turkish-now-installed"))
    }
    @Test fun failedStagesAreNotMisreportedAsFinishedDuringRetryDelay() {
        assertTrue(pending(cache().copy(ocrStatus = "failed"), true, true, "installed-packs"))
    }
    private fun photos(count: Int) = List(count) { Snapshot("photo$it", 1, 100, 100, 125) }

    private fun rows(load: (String) -> SnapshotAnalysis?): suspend (List<Snapshot>) -> List<SnapshotAnalysis?> =
        { batch -> batch.map { load(it.id) } }

    @Test fun onlyDirtyRowsUseBoundedBatches() = runBlocking {
        val reader = SnapshotProgressReader()
        val calls = mutableListOf<List<String>>()
        suspend fun read(id: String? = null) = reader.count(photos(21), id, false,
            load = { batch ->
                calls.add(batch.map { it.id })
                batch.map { cache().copy(snapshotId = it.id) }
            }, isCurrent = { true }, installed = { true }, available = { null })
        assertEquals(21, read().processed)
        assertEquals(listOf(8, 8, 5), calls.map { it.size })
        calls.clear()
        assertEquals(21, read().processed)
        assertTrue(calls.isEmpty())
        assertEquals(21, read("photo13").processed)
        assertEquals(listOf(listOf("photo13")), calls)
    }

    @Test fun cancelledBatchIsNotPublishedAndDoesNotStartAnotherRead() = runBlocking {
        val reader = SnapshotProgressReader()
        var calls = 0
        launch {
            reader.count(photos(18), null, false, load = { batch ->
                calls++
                currentCoroutineContext().cancel()
                batch.map { null }
            }, isCurrent = { true }, installed = { true }, available = { null })
        }.join()
        assertEquals(1, calls)
        val progress = reader.count(photos(18), null, false,
            load = rows { cache().copy(snapshotId = it) },
            isCurrent = { true }, installed = { true }, available = { null })
        assertEquals(18, progress.processed)
    }

    @Test fun emptyPendingAndFailedLibrariesNeedNoModelOrPackInventory() = runBlocking {
        val reader = SnapshotProgressReader()
        suspend fun read(count: Int) = reader.count(photos(count), null, false,
            load = rows { id -> when (id) {
                "photo0" -> null
                "photo1" -> cache().copy(snapshotId = id, translationStatus = "pending")
                else -> cache().copy(snapshotId = id, ocrStatus = "failed")
            } },
            isCurrent = { error("No completed revision to verify") },
            installed = { error("No optional model to check") },
            available = { error("No pack check needed") })
        assertEquals(SnapshotQueueProgress(), read(0))
        assertEquals(SnapshotQueueProgress(0, 3, 3, 1), read(3))
    }

    @Test fun staleCompletedModelCountsAsPendingEvenWithoutAnUnavailablePhoto() = runBlocking {
        val reader = SnapshotProgressReader()
        var revisions = 0
        var lookups = 0
        val result = reader.count(photos(120), null, false,
            load = rows { cache().copy(snapshotId = it) },
            isCurrent = { revisions++; false }, installed = { true },
            available = { lookups++; "newer-model" })
        assertEquals(SnapshotQueueProgress(0, 120, 120), result)
        assertEquals(1, revisions)
        assertEquals(1, lookups)
    }

    @Test fun currentResultsAndAbsentOptionalModelDoNotQueryAllLanguagePacks() = runBlocking {
        val reader = SnapshotProgressReader()
        var installedChecks = 0
        var revisions = 0
        val result = reader.count(photos(40), null, false,
            load = rows { id -> cache().copy(snapshotId = id, descriptionStatus =
                if (id.endsWith("0")) "unavailable" else "complete") },
            isCurrent = { revisions++; true }, installed = { installedChecks++; false },
            available = { error("No change can make these entries eligible") })
        assertEquals(SnapshotQueueProgress(40, 40), result)
        assertEquals(1, revisions)
        assertEquals(1, installedChecks)
    }

    @Test fun recheckClearsCachedPackIdentityEvenIfTheNewPageIsEmpty() = runBlocking {
        val reader = SnapshotProgressReader()
        var fingerprint = "installed-packs"
        var probes = 0
        suspend fun read(count: Int, reset: Boolean) = reader.count(photos(count), null, reset,
            load = rows { cache().copy(snapshotId = it, translationStatus = "unavailable") },
            isCurrent = { true }, installed = { true }, available = { probes++; fingerprint })
        assertEquals(0, read(3, false).pending)
        assertEquals(0, read(3, false).pending)
        assertEquals(1, probes)
        fingerprint = "additional-pack"
        assertEquals(0, read(0, true).pending)
        assertEquals(3, read(3, false).pending)
        assertEquals(2, probes)
    }

    @Test fun finishedOrCancelledOrganizationHasNoProgressBar() {
        assertTrue(ChatOrganizationProgress(3, 8, true).visible)
        assertEquals(.375f, ChatOrganizationProgress(3, 8, true).fraction, 0f)
        assertFalse(ChatOrganizationProgress(8, 8, true).visible)
        assertFalse(ChatOrganizationProgress(3, 8, false).visible)
        assertFalse(ChatOrganizationProgress().visible)
        assertEquals(0f, ChatOrganizationProgress().fraction, 0f)
    }
}
