package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LocalModelExecutionTest {
    @Test fun catalogExecutionIdentifiesWeightsAndRevisionRatherThanAutomaticLabel() {
        val profile = LocalModelCatalog.smallestProfile
        val execution = LocalModelExecution.builtin(ResolvedLocalModel(profile,
            LocalModelFiles("/private/model.gguf", "/private/projector.gguf"), "routing-revision",
            "Automatic", false, LocalModelTask.CHAT), LocalModelExecutionPhase.ROUTING)
        assertEquals("Qwen3.5-0.8B", execution.name)
        assertEquals("Qwen3.5-0.8B-Q4_K_M.gguf", execution.variant)
        assertEquals(profile.revision, execution.revision)
        assertEquals(LocalModelExecutionPhase.ROUTING, execution.phase)
        assertTrue(execution.valid())
        assertFalse(execution.toString().contains("/private"))
    }

    @Test fun importedExecutionUsesExactWeightHashWithoutInventingArchitecture() {
        val hash = "a".repeat(64)
        val execution = LocalModelExecution.imported(ImportedLocalModel("id", "My / model\n", 0,
            123, 45, hash, "b".repeat(64)))
        assertEquals("Imported model", execution.name)
        assertEquals(hash, execution.revision)
        assertFalse(execution.variant.contains('/') || execution.variant.contains('\n'))
        assertTrue(execution.valid())
    }

    @Test fun malformedOrPathBearingMetadataCannotEnterTheDisplay() {
        fun entry(name: String = "LFM", variant: String = "Q8", revision: String = "a".repeat(40)) =
            LocalModelExecution(LocalModelExecutionPhase.ANSWER, name, variant, revision)
        assertFalse(entry(name = "https://example.invalid/model").valid())
        assertFalse(entry(variant = "C:\\private\\model.gguf").valid())
        assertFalse(entry(variant = "Q8\nINTERNAL").valid())
        assertFalse(entry(revision = "Automatic").valid())
    }
}
