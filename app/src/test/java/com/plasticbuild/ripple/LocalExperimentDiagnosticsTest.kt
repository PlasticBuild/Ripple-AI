package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LocalExperimentDiagnosticsTest {
    @Test fun staleCloseCannotDetachANewerOwnedObserver() {
        val first = LocalExperimentDiagnostics.attach { }
        try {
            assertThrows(IllegalStateException::class.java) { LocalExperimentDiagnostics.attach { } }
        } finally { first.close() }
        val received = mutableListOf<LocalExperimentDebugEvent>()
        val second = LocalExperimentDiagnostics.attach { received += it }
        try {
            first.close()
            assertTrue(LocalExperimentDiagnostics.attached)
            LocalExperimentDiagnostics.emit(59, LocalExperimentDebugPhase.RETIRED)
            assertEquals(listOf(LocalExperimentDebugPhase.RETIRED), received.map { it.phase })
        } finally { second.close() }
        assertFalse(LocalExperimentDiagnostics.attached)
    }

    @Test fun observerFailureCannotEscapeOrDisableLaterRetirementEvidence() {
        var calls = 0
        val observer = LocalExperimentDiagnostics.attach { calls++; throw AssertionError("test observer") }
        try {
            LocalExperimentDiagnostics.emit(59, LocalExperimentDebugPhase.TASKER_DEAD,
                death = LocalExperimentDeathReceipt(59, true, true))
            LocalExperimentDiagnostics.emit(59, LocalExperimentDebugPhase.RETIRED)
            assertEquals(2, calls)
            assertTrue(LocalExperimentDiagnostics.attached)
        } finally { observer.close() }
        assertFalse(LocalExperimentDiagnostics.attached)
    }
}
