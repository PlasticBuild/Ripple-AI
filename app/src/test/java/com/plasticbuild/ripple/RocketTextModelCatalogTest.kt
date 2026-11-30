package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class RocketTextModelCatalogTest {
    @Test fun exactRocketConversionUsesDisclosedDerivedMetadataAndManualCpuTextAdmission() {
        val pack = OptionalTextModelCatalog.profiles.single { it.id == "text_rocket_3b_q8" }
        val file = pack.files.single()
        assertEquals("rocket-3b.Q8_0.gguf", file.name)
        assertEquals(2_972_925_376L, file.size)
        assertEquals("80318b92d4a3ee81b3f5ee147a3cf5b9e6f32c2306ff130c7ec323df776d9240", file.sha256)
        assertEquals("https://huggingface.co/TheBloke/rocket-3B-GGUF/resolve/23c0500471cb5e466aab7e9ade9b4da32dea43d2/rocket-3b.Q8_0.gguf", file.url)
        assertTrue(pack.source.contains("cc-by-sa-4.0"))
        assertTrue(pack.summary.contains("derived tokenizer metadata"))
        assertTrue(pack.optionalLarge)
        assertFalse(pack.supportsImages)
        assertFalse(pack.automaticEligible)
        assertFalse(pack.preserveHiddenSelection)
        // Full F32 K+V: 2 * 32 layers * 4096 tokens * 32 KV heads * 80 * 4 bytes.
        val weightsMiB = (file.size + 1_048_575L) / 1_048_576L
        val cacheMiB = 2L * 32L * 4096L * 32L * 80L * 4L / 1_048_576L
        assertEquals(6_420L, weightsMiB + cacheMiB + 1_024L)
        assertEquals(weightsMiB + cacheMiB + 1_024L, pack.minimumMemoryMiB)
        val profile = RustInferenceWorkerProfile.entries.single { it.id == pack.id }
        assertEquals(RustInferenceWorkerProfile.ROCKET, profile)
        assertFalse(profile.supportsImages)
    }
}
