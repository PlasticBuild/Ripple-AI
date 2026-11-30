package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class Gemma4TextModelCatalogTest {
    @Test fun exactGemmaPacksStayManualTextOnlyAndUseStableDownloadIdentities() {
        val packs = OptionalTextModelCatalog.profiles.filter { it.id.startsWith("text_gemma4_") }
        assertEquals(setOf("text_gemma4_e2b_q4", "text_gemma4_e4b_q5"), packs.map { it.id }.toSet())
        assertEquals(listOf(3462680032L, 5820883424L), packs.map { it.files.single().size })
        assertTrue(packs[0].title.contains("Q4_K_M"))
        assertTrue(packs[1].title.contains("Q5_K_M"))
        packs.forEach { pack ->
            assertTrue(pack.optionalLarge)
            assertFalse(pack.supportsImages)
            assertFalse(pack.automaticEligible)
            assertFalse(pack.preserveHiddenSelection)
            assertTrue(pack.files.single().url.contains("/resolve/${pack.revision}/"))
            val profile = RustInferenceWorkerProfile.entries.single { it.id == pack.id }
            assertFalse(profile.supportsImages)
            val request = RustInferenceWorkerRequest(profile, "/models/model.gguf", "", "/models", "system",
                listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "literal <|turn>")), maxOutputTokens = 32)
            assertEquals(request, RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(request)))
        }
    }
    @Test fun gemmaTextCannotBecomeAnAutomaticOrFusionPhotoModel() {
        val ids = setOf("text_gemma4_e2b_q4", "text_gemma4_e4b_q5")
        val resources = LocalDeviceResources(Long.MAX_VALUE, false, true, 100, false, 0, true)
        assertNull(LocalFusionPolicy.choose(ids, LocalModelTask.CHAT, resources))
        OptionalTextModelCatalog.profiles.filter { it.id in ids }.forEach { pack ->
            assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.VISION, resources))
            val limit = requireNotNull(pack.minimumMemoryMiB) * 1024L * 1024L
            assertFalse(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources.copy(availableBytes = limit - 1)))
            assertTrue(LocalTextModelAdmission.accepts(pack, LocalModelTask.CHAT, resources.copy(availableBytes = limit)))
        }
    }
}
