package com.plasticbuild.ripple

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class LocalModelStorageRecoveryTest {
    @Test fun realWriteStyleErrorBecomesActionableAndDoesNotExposePrivatePath() {
        val message = LocalModelStorageRecovery.failureMessage(
            IOException("/data/user/0/example/no_backup/model.part: write failed: ENOSPC (No space left on device)"), "fallback")
        assertTrue(message.contains("Storage filled up"))
        assertTrue(message.contains("discard an incomplete download"))
        assertFalse(message.contains("/data/"))
    }

    @Test fun wrappedSpaceErrorHasImportSpecificAdvice() {
        val cause = IOException("No space left on device")
        val message = LocalModelStorageRecovery.failureMessage(IOException("Could not write file", cause), "fallback", importing = true)
        assertTrue(message.contains("importing"))
        assertTrue(message.contains("Existing models are unchanged"))
        assertFalse(message.contains("discard"))
    }

    @Test fun unrelatedErrorsAndMissingMessagesKeepTheirOriginalMeaning() {
        assertEquals("HTTP 503", LocalModelStorageRecovery.failureMessage(IOException("HTTP 503"), "fallback"))
        assertEquals("Permission denied", LocalModelStorageRecovery.failureMessage(IOException("Permission denied"), "fallback"))
        assertEquals("fallback", LocalModelStorageRecovery.failureMessage(IOException(), "fallback"))
        assertEquals("ENOSPC_EXTRA", LocalModelStorageRecovery.failureMessage(IOException("ENOSPC_EXTRA"), "fallback"))
    }

    @Test fun malformedCauseCycleCannotHangErrorPresentation() {
        val first = IOException("first")
        val second = IOException("second", first)
        first.initCause(second)
        assertEquals("first", LocalModelStorageRecovery.failureMessage(first, "fallback"))
    }

    @Test fun partialDiscardIsAvailableOnlyForInactiveUninstalledData() {
        assertTrue(LocalModelStorageRecovery.canDiscardPartial(false, false, 123))
        assertFalse(LocalModelStorageRecovery.canDiscardPartial(true, false, 123))
        assertFalse(LocalModelStorageRecovery.canDiscardPartial(false, true, 123))
        assertFalse(LocalModelStorageRecovery.canDiscardPartial(false, false, 0))
    }

    @Test fun staleDiscardCannotRemoveAPackThatBecameInstalled() {
        LocalModelStorageRecovery.requirePartialDiscard(installed = false, working = false)
        val error = assertThrows(IOException::class.java) {
            LocalModelStorageRecovery.requirePartialDiscard(installed = true, working = false)
        }
        assertTrue(error.message.orEmpty().contains("finished installing"))
    }

    @Test fun newWorkingOperationRejectsDiscardBeforeAnActionIsRun() {
        var deleted = false
        val error = assertThrows(IOException::class.java) {
            LocalModelStorageRecovery.requirePartialDiscard(installed = false, working = true)
            deleted = true
        }
        assertFalse(deleted)
        assertTrue(error.message.orEmpty().contains("busy"))
    }
}
