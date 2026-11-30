package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LibraryWorkProgressTest {
    private fun cache() = SnapshotAnalysis("photo", 1, 100, 100, 2,
        ocrStatus = "complete", translationStatus = "complete", descriptionStatus = "complete",
        modelRevision = "quality", availableModelsKey = "installed-packs")

    @Test fun newAndInterruptedPhotosRemainPending() {
        assertTrue(SnapshotQueuePolicy.pending(null, false, false, null))
        assertTrue(SnapshotQueuePolicy.pending(cache().copy(translationStatus = "pending"), true, true, "installed-packs"))
    }
    @Test fun completedCurrentPhotosDoNotRerunJustBecauseAnUnrelatedPackChanged() {
        assertFalse(SnapshotQueuePolicy.pending(cache(), true, true, "additional-pack"))
    }
    @Test fun absentOptionalModelDoesNotLeaveProgressStuckForever() {
        val noDescription = cache().copy(descriptionStatus = "unavailable", modelRevision = null)
        assertFalse(SnapshotQueuePolicy.pending(noDescription, false, false, "changed-language-packs"))
        assertTrue(SnapshotQueuePolicy.pending(noDescription, false, true, "new-model"))
    }
    @Test fun unavailableTranslationBecomesEligibleOnlyWhenPacksChange() {
        val noTranslation = cache().copy(translationStatus = "unavailable")
        assertFalse(SnapshotQueuePolicy.pending(noTranslation, true, true, "installed-packs"))
        assertFalse(SnapshotQueuePolicy.pending(noTranslation, true, true, null))
        assertTrue(SnapshotQueuePolicy.pending(noTranslation, true, true, "turkish-now-installed"))
    }
    @Test fun failedStagesAreNotMisreportedAsFinishedDuringRetryDelay() {
        assertTrue(SnapshotQueuePolicy.pending(cache().copy(ocrStatus = "failed"), true, true, "installed-packs"))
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
