package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class RustInferenceNpuDiagnosticsTest {
    @Test fun existingEnumIdsStayStableAndNpuSelectionHasItsOwnClosedMetadata() {
        assertEquals(listOf("NONE", "CPU", "AUTOMATIC", "VULKAN"), DiagnosticBackend.entries.take(4).map { it.name })
        assertEquals(listOf("NONE", "CPU", "VULKAN"), DiagnosticLoadedBackend.entries.take(3).map { it.name })
        assertEquals(3, RustInferenceLoadedBackend.QUALCOMM_NPU.wireId)
        val journal = DiagnosticJournal(); journal.configure(true, true)
        assertTrue(journal.append(DiagnosticEvent.INFERENCE_LOAD_END, 5, model = DiagnosticModel.QWEN35_TEXT,
            backend = DiagnosticBackend.QUALCOMM_NPU, privacy = DiagnosticPrivacy.PUBLIC,
            durationMs = 4, loadedBackend = DiagnosticLoadedBackend.QUALCOMM_NPU))
        val restored = DiagnosticJournal(); assertTrue(restored.restore(journal.encode()))
        assertEquals(journal.snapshot(), restored.snapshot())
        assertEquals(DiagnosticLoadedBackend.QUALCOMM_NPU, restored.snapshot().single().loadedBackend)
        journal.setPrivateBlocked(true)
        assertFalse(journal.append(DiagnosticEvent.INFERENCE_LOAD_END, 6, backend = DiagnosticBackend.QUALCOMM_NPU,
            privacy = DiagnosticPrivacy.PUBLIC, loadedBackend = DiagnosticLoadedBackend.QUALCOMM_NPU))
        assertEquals(0, journal.size)
    }
}
