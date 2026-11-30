package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CapturePreparationOwnerTest {
    @Test fun removedImageHostsAreNotPackaged() { assertSharedImageHostingAbsent() }
    @Test fun homeCancelsPassivePreparationAndResumeDoesNotCreateItAgain() {
        val owner = CapturePreparationOwner(true)
        val preparation = Job()
        assertTrue(owner.claimBackground(preparation))
        owner.pause()
        assertTrue(preparation.isCancelled)
        owner.resume()
        assertFalse(owner.claimBackground(Job()))
    }

    @Test fun initialNotResumedIsNotAnAttemptAndHiddenSheetNeedsNoPromotion() {
        val owner = CapturePreparationOwner(false)
        assertFalse(owner.claimBackground(Job()))
        owner.resume()
        assertTrue(owner.claimBackground(Job()))
        var stopped = 0
        owner.ownBackground { stopped++ }
        assertEquals(0, stopped) // An initially hidden sheet is not a Home event.
        owner.close()
        assertEquals(1, stopped)
        owner.resume()
        assertFalse(owner.claimBackground(Job()))
    }

    @Test fun showingResultTransfersOwnershipAndLaterHomeDoesNotStopVisibleReply() {
        val owner = CapturePreparationOwner(true)
        assertTrue(owner.claimBackground(Job()))
        var stopped = 0
        owner.ownBackground { stopped++ }
        owner.promoteBackground()
        owner.pause(); owner.close()
        assertEquals(0, stopped)
    }

    @Test fun latePassiveConversationCannotEscapeTheCanceledPreparation() {
        val owner = CapturePreparationOwner(true)
        assertTrue(owner.claimBackground(Job()))
        owner.pause(); owner.resume()
        var stopped = 0
        owner.ownBackground { stopped++ }
        assertEquals(1, stopped)
        assertFalse(owner.claimBackground(Job()))
    }

    @Test fun interruptedAttemptRequiresExplicitRetryAndOldFinallyCannotDetachReplacement() {
        val owner = CapturePreparationOwner(true)
        val key = CapturePreparationOwner.UploadKey(1, "Google", 1)
        val old = Job()
        var notices = 0
        assertTrue(owner.claimUpload(key, old, owner.epoch) { notices++ })
        owner.pause(); owner.resume()
        assertEquals(1, notices)
        assertTrue(old.isCancelled)
        assertFalse(owner.claimUpload(key, Job(), owner.epoch) { notices++ })
        val replacement = Job()
        assertTrue(owner.claimUpload(key.copy(attempt = 2), replacement, owner.epoch) { notices++ })
        owner.finishUpload(old)
        owner.pause()
        assertTrue(replacement.isCancelled)
        assertEquals(3, notices)
    }

    @Test fun homeDuringSheetExpansionCannotUploadAfterReturningAndOtherConsentIsUntouched() {
        val owner = CapturePreparationOwner(true)
        val epochBeforeExpansion = owner.epoch
        val key = CapturePreparationOwner.UploadKey(1, "Google", 1)
        val consent = ScreenSearchConsent().apply { approve("Google", 1) }
        owner.pause(); owner.resume()
        assertFalse(owner.claimUpload(key, Job(), epochBeforeExpansion) {})
        assertTrue(consent.permits(true, "Google", 1))
        assertFalse(consent.permits(true, "Bing", 1))
        assertFalse(consent.permits(true, "Google", 2))
        assertTrue(owner.claimUpload(key.copy(attempt = 2), Job(), owner.epoch) {})
    }

    @Test fun finishingACompletedUploadDoesNotInvalidateItOnHome() {
        val owner = CapturePreparationOwner(true)
        val key = CapturePreparationOwner.UploadKey(1, "Google", 1)
        val job = Job()
        var notices = 0
        assertTrue(owner.claimUpload(key, job, owner.epoch) { notices++ })
        owner.finishUpload(job)
        owner.pause()
        assertFalse(job.isCancelled)
        assertEquals(0, notices)
    }


}
