package com.plasticbuild.ripple

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LocalThinkingContextBudgetTest {
    private val cpu = RustInferenceWorkerBackend.CPU
    private fun fit(profile: RustInferenceWorkerProfile, system: String = "", text: String = "hello",
        backend: RustInferenceWorkerBackend = cpu, requested: Int = 1024,
        messages: List<LocalVisionMessage> = listOf(LocalVisionMessage("user", text))) =
        LocalReplyTokenBudget.forConcreteRequest(requested, profile, backend, system, messages)

    @Test fun shortThinkingFitsStandardContextAndSmallContextsDoNotRejectEveryRequest() {
        assertEquals(1024, fit(RustInferenceWorkerProfile.HIGH_QUALITY))
        assertEquals(707, fit(RustInferenceWorkerProfile.MINICPM3)) // 1024 - 5 bytes - 256 - 2*24 - 8.
        assertEquals(1024, fit(RustInferenceWorkerProfile.TINYLLAMA))
        assertEquals(512, fit(RustInferenceWorkerProfile.QWEN35_TEXT, backend = RustInferenceWorkerBackend.QUALCOMM_NPU))
        assertEquals(256, fit(RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750, backend = RustInferenceWorkerBackend.QUALCOMM_NPU))
    }

    @Test fun actualSystemAndAllMessagesConsumeTheSameBudget() {
        val messages = listOf(LocalVisionMessage("user", "x".repeat(200)),
            LocalVisionMessage("assistant", "y".repeat(300)), LocalVisionMessage("user", "z".repeat(100)))
        val system = "s".repeat(900)
        assertEquals(1852L, LocalReplyTokenBudget.textPromptUpperBound(system, messages)) // 1,500 + 256 + 4*24.
        assertEquals(256, fit(RustInferenceWorkerProfile.TINYLLAMA, system, messages = messages))
        val standard = fit(RustInferenceWorkerProfile.HIGH_QUALITY, system, messages = messages)
        assertEquals(1024, standard)
        assertEquals(844, fit(RustInferenceWorkerProfile.TINYLLAMA, "s".repeat(600), text = "x".repeat(292)))
    }

    @Test fun unicodeUsesUtf8BytesRatherThanStringLengthAndNeverDropsBelowThePreviousThinkingBudget() {
        val ascii = "x".repeat(400)
        val unicode = "界".repeat(400)
        assertEquals(1024, fit(RustInferenceWorkerProfile.TINYLLAMA, text = ascii))
        assertEquals(536, fit(RustInferenceWorkerProfile.TINYLLAMA, text = unicode))
        for (profile in RustInferenceWorkerProfile.entries) {
            assertEquals(profile.name, 256, fit(profile, text = "界".repeat(20_000)))
        }
    }

    @Test fun onlyNew1024AllowanceChangesAndLegacyScreenUtility768StillFailsStrictNpuValidation() {
        for (requested in listOf(1, 32, 182, 256, 512, 768, 1023)) {
            for (backend in RustInferenceWorkerBackend.entries) {
                assertEquals("$requested/$backend", requested, fit(RustInferenceWorkerProfile.MINICPM3,
                    text = "界".repeat(20_000), backend = backend, requested = requested))
            }
        }
        val root = "/private/local-vision/${RustInferenceNpuPolicy.DIRECTORY}"
        val legacy = RustInferenceWorkerRequest(RustInferenceWorkerProfile.QWEN35_TEXT,
            "$root/${RustInferenceNpuPolicy.FILE}", "", root, "", listOf(
                RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "screen OCR")),
            maxOutputTokens = fit(RustInferenceWorkerProfile.QWEN35_TEXT,
                backend = RustInferenceWorkerBackend.QUALCOMM_NPU, requested = 768),
            sampler = RustInferenceWorkerSampler(presencePenalty = 0f), backend = RustInferenceWorkerBackend.QUALCOMM_NPU)
        assertEquals(768, legacy.maxOutputTokens)
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(legacy) }
    }

    @Test fun actualImagesKeepTheBaselineUntilExpandedImageTokensCanBeMeasured() {
        val image = byteArrayOf(1, 2, 3)
        val messages = listOf(LocalVisionMessage("user", "Explain this", listOf(image)))
        for (profile in listOf(RustInferenceWorkerProfile.FAST, RustInferenceWorkerProfile.HIGH_QUALITY)) {
            assertEquals(256, fit(profile, messages = messages))
            assertEquals(768, fit(profile, requested = 768, messages = messages))
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), image)
    }

    @Test fun conservativeFitNeverRequestsMoreThanEstimatedRemainingContextUnlessPreservingTheOld256() {
        for (profile in RustInferenceWorkerProfile.entries.filterNot { it == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750 }) {
            for (backend in RustInferenceWorkerBackend.entries) {
                for (size in listOf(0, 500, 1000, 1800, 2800, 3800, 65_000)) {
                    val messages = listOf(LocalVisionMessage("user", "x".repeat(size)))
                    val budget = fit(profile, backend = backend, messages = messages)
                    val available = LocalReplyTokenBudget.contextTokens(profile, backend).toLong() -
                        LocalReplyTokenBudget.textPromptUpperBound("", messages) - 8
                    assertTrue("$profile/$backend/$size=$budget", budget in 256..1024)
                    assertTrue(budget == 256 || budget.toLong() <= available)
                    if (backend == RustInferenceWorkerBackend.QUALCOMM_NPU) assertTrue(budget <= 512)
                }
            }
        }
    }


    @Test fun liteRtNewThinkingKeepsOld256ForEveryTextSizeWithoutAssumingACompiledContext() {
        val profile = RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750
        for (size in listOf(0, 100, 2000, 3800, 65_000)) {
            for (backend in RustInferenceWorkerBackend.entries) {
                assertEquals("$size/$backend", 256, fit(profile, text = "x".repeat(size), backend = backend))
            }
        }
        // Existing values keep their prior validation behavior, including the invalid 768 NPU utility request.
        for (requested in listOf(1, 32, 182, 256, 512, 768, 1023)) {
            assertEquals(requested, fit(profile, text = "x".repeat(3800),
                backend = RustInferenceWorkerBackend.QUALCOMM_NPU, requested = requested))
        }
        assertEquals(1024, fit(RustInferenceWorkerProfile.HIGH_QUALITY))
        assertEquals(512, fit(RustInferenceWorkerProfile.QWEN35_TEXT, backend = RustInferenceWorkerBackend.QUALCOMM_NPU))
    }

    @Test fun kotlinContextTableMatchesThePinnedNativeProfilesAndGenieOverride() {
        val relative = "rust/build57-engine/provider/src/protocol.rs"
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .take(8).firstOrNull { File(it, relative).isFile }
            ?: throw AssertionError("Pinned Rust protocol source is required for this contract test")
        val rust = File(root, relative).readText(Charsets.UTF_8)
        assertTrue(rust.contains("pub const CONTEXT_TOKENS: usize = 4096;"))
        // Pin the reviewed native function shape; any upstream change requires re-reviewing this table.
        assertTrue(rust.contains("pub fn context_tokens(self) -> usize { if self == Self::MiniCpm3 { 1024 } else if matches!(self, Self::TinyLlama | Self::MobileVlm | Self::OrcaMini3) { 2048 } else { CONTEXT_TOKENS } }"))
        val rustNames = Regex("Self::([A-Za-z0-9]+) => \"([^\"]+)\"").findAll(rust)
            .associate { it.groupValues[2] to it.groupValues[1] }
        for (profile in RustInferenceWorkerProfile.entries.filterNot { it == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750 }) {
            val nativeName = requireNotNull(rustNames[profile.id]) { profile.id }
            val expected = when (nativeName) { "MiniCpm3" -> 1024; "TinyLlama", "MobileVlm", "OrcaMini3" -> 2048; else -> 4096 }
            for (backend in listOf(cpu, RustInferenceWorkerBackend.AUTOMATIC, RustInferenceWorkerBackend.VULKAN)) {
                assertEquals("$profile/$backend", expected, LocalReplyTokenBudget.contextTokens(profile, backend))
            }
        }
        assertEquals(2048, RustInferenceNpuPolicy.CONTEXT)
        assertEquals(2048, LocalReplyTokenBudget.contextTokens(RustInferenceWorkerProfile.QWEN35_TEXT,
            RustInferenceWorkerBackend.QUALCOMM_NPU))
        assertThrows(IllegalArgumentException::class.java) { LocalReplyTokenBudget.contextTokens(
            RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750, RustInferenceWorkerBackend.QUALCOMM_NPU) }
    }
}
