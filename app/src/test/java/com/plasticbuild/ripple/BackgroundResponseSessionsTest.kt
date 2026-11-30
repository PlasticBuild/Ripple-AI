package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

/** Deterministic service-destruction interleavings; no Android service or timing assumptions. */
class BackgroundResponseSessionsTest {
    @Test fun intentionalForegroundDetachKeepsWorkButRetiresAllOldServiceAuthority() {
        val sessions = BackgroundResponseSessions<String>()
        sessions.add("reply", "visible response")
        val old = sessions.activate().first
        sessions.detach()
        assertEquals("visible response", sessions.value("reply"))
        assertFalse(sessions.active("reply"))
        assertTrue(sessions.end(old).isEmpty())
        assertTrue(sessions.hasWork())
        val fresh = sessions.activate().first
        assertTrue(fresh > old)
        assertTrue(sessions.end(old).isEmpty())
        assertTrue(sessions.active("reply"))
        assertEquals(listOf("visible response"), sessions.end(fresh))
    }
    @Test fun clearedWorkAllowsTheOldServiceToRetireImmediately() {
        val sessions = BackgroundResponseSessions<String>()
        sessions.add("old", "old request")
        val owner = sessions.activate().first
        sessions.clear()
        assertTrue(sessions.retireIfIdle(owner))
        sessions.add("fresh", "fresh request")
        assertFalse(sessions.retireIfIdle(owner))
    }
    @Test fun freshLeaseBeforeQueuedIdleRetirementKeepsTheReadyServiceAlive() {
        val sessions = BackgroundResponseSessions<String>()
        assertFalse(sessions.add("first", "first response"))
        val (owner, adopted) = sessions.activate()
        assertEquals(listOf("first response"), adopted)
        assertTrue(sessions.active("first"))

        sessions.remove("first") // The completed response queues an idle check.
        assertTrue(sessions.add("second", "second response")) // New Send wins the interleaving.
        assertFalse("The old queued idle check must not stop a service now owning work", sessions.retireIfIdle(owner))
        assertTrue(sessions.active("second"))
        assertTrue(sessions.hasWork())
        assertEquals(owner, sessions.activate().first)
    }

    @Test fun freshPendingLeaseAfterRetirementSurvivesOldServiceDestruction() {
        val sessions = BackgroundResponseSessions<String>()
        sessions.add("first", "first response")
        val owner = sessions.activate().first
        sessions.remove("first")
        assertTrue(sessions.retireIfIdle(owner)) // stopSelf is now queued for the old instance.

        assertFalse("A pending response cannot inherit the retired ready flag", sessions.add("second", "second response"))
        assertFalse(sessions.active("second"))
        assertTrue("Old onDestroy must not cancel the unadopted response", sessions.end(owner).isEmpty())
        assertTrue(sessions.hasWork())

        val (nextOwner, adopted) = sessions.activate()
        assertTrue(nextOwner > owner)
        assertEquals(listOf("second response"), adopted)
        assertTrue(sessions.active("second"))
    }

    @Test fun staleServiceDestructionCannotRevokeANewerReadyGeneration() {
        val sessions = BackgroundResponseSessions<String>()
        sessions.add("old", "old response")
        val oldOwner = sessions.activate().first
        sessions.remove("old")
        assertTrue(sessions.retireIfIdle(oldOwner))
        sessions.add("new", "new response")
        val newOwner = sessions.activate().first // The new service starts before old onDestroy.

        assertTrue(sessions.end(oldOwner).isEmpty())
        assertFalse(sessions.retireIfIdle(oldOwner))
        assertTrue(sessions.active("new"))
        assertEquals(newOwner, sessions.activate().first)
        assertEquals(listOf("new response"), sessions.end(newOwner))
        assertFalse(sessions.hasWork())
        assertFalse(sessions.active("new"))
    }

    @Test fun settingOffClearsAllLeasesWithoutReusingTheirGeneration() {
        val sessions = BackgroundResponseSessions<String>()
        sessions.add("first", "first response")
        val previousOwner = sessions.activate().first
        sessions.add("second", "second response")
        assertEquals(listOf("first response", "second response"), sessions.clear())
        assertFalse(sessions.hasWork())
        assertFalse(sessions.active("first"))
        assertFalse(sessions.active("second"))

        assertFalse(sessions.add("later", "later explicit response"))
        val nextOwner = sessions.activate().first
        assertTrue(nextOwner > previousOwner)
        assertTrue(sessions.end(previousOwner).isEmpty())
        assertTrue(sessions.active("later"))
        assertTrue(sessions.clear().contains("later explicit response"))
        assertTrue(sessions.clear().isEmpty())
    }

    @Test fun unexpectedServiceDestructionCancelsOnlyItsAdoptedLeases() {
        val sessions = BackgroundResponseSessions<String>()
        sessions.add("first", "first response")
        val owner = sessions.activate().first
        sessions.add("second", "second response")
        assertEquals(listOf("first response", "second response"), sessions.end(owner))
        assertFalse(sessions.hasWork())
        assertFalse(sessions.active("missing"))
        assertFalse(sessions.add("later", "later response"))
        assertFalse(sessions.active("later"))
    }
}
