package com.plasticbuild.ripple

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiteRtNpuPolicyTest {
    @get:Rule val temporary = TemporaryFolder()
    private val liteRt = RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750
    private val directory = "/owned/local-vision/${LiteRtNpuPolicy.DIRECTORY}"
    private fun model(backend: RustInferenceWorkerBackend = RustInferenceWorkerBackend.QUALCOMM_NPU) =
        RustInferenceWorkerModel(liteRt, "$directory/${LiteRtNpuPolicy.FILE}", "", directory, backend)
    private fun request(model: RustInferenceWorkerModel = model()) = RustInferenceWorkerRequest(model.profile, model.model, "",
        model.originalAssets, "literal system", listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "public question")),
        maxOutputTokens = 64, sampler = RustInferenceWorkerSampler(presencePenalty = 0f), backend = model.backend)
    private val qwenDirectory = "/owned/local-vision/${RustInferenceNpuPolicy.DIRECTORY}"
    private fun genieX() = RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT,
        "$qwenDirectory/${RustInferenceNpuPolicy.FILE}", "", qwenDirectory, RustInferenceWorkerBackend.QUALCOMM_NPU)

    @Test fun profileIsAppendedTextOnlyAndExistingWireOrdinalsAreUnchanged() {
        assertEquals(RustInferenceWorkerProfile.MINICPM3.ordinal + 1, liteRt.ordinal)
        // Build 73 model entries are appended after the LiteRT profile; existing ordinals never move.
        assertEquals(liteRt.ordinal + 1, RustInferenceWorkerProfile.LFM3_VL_2B.ordinal)
        assertEquals(RustInferenceWorkerProfile.entries.last(), RustInferenceWorkerProfile.MISTRAL03Q4)
        assertEquals(LiteRtNpuPolicy.PROFILE_ID, liteRt.id)
        assertFalse(liteRt.supportsImages)
        assertEquals(listOf(0, 1, 2, 3), RustInferenceWorkerBackend.entries.take(4).map { it.wireId })
        assertEquals(2, RustInferenceWorkerProtocol.VERSION)
    }

    @Test fun onlyTheExactManagedModelOnQualcommNpuCrossesTheWire() {
        val good = request()
        assertEquals(good, RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(good)))
        assertEquals(model(), RustInferenceWorkerProtocol.decodePrepare(RustInferenceWorkerProtocol.encodePrepare(model())))
        // Pairing fails closed: CPU, Vulkan and unresolved Automatic never carry the LiteRT profile.
        for (backend in RustInferenceWorkerBackend.entries.filter { it != RustInferenceWorkerBackend.QUALCOMM_NPU }) {
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encodePrepare(model(backend)) }
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encode(request(model(backend))) }
        }
        for (automatic in listOf(false, true)) for (fusion in listOf(false, true)) {
            val resolved = LocalComputePolicy.resolve(model(), automatic, fusion)
            if (automatic || fusion) assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(resolved) }
            else RustInferenceWorkerProtocol.validate(resolved)
        }
        listOf(model().copy(model = "$directory/other.litertlm"), model().copy(model = "/owned/imported/${LiteRtNpuPolicy.FILE}",
            originalAssets = "/owned/imported"), model().copy(originalAssets = "/owned/metadata"),
            model().copy(projector = "/owned/projector.gguf")).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encodePrepare(bad) }
        }
        listOf(good.copy(enableThinking = true), good.copy(maxOutputTokens = LiteRtNpuPolicy.MAX_OUTPUT_TOKENS + 1),
            good.copy(messages = listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "photo",
                listOf(RustInferenceWorkerImage(1, 1, byteArrayOf(0, 0, 0))))))).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encode(bad) }
        }
        // GenieX keeps its own unchanged policy, and neither model can use the other provider's descriptor.
        RustInferenceWorkerProtocol.validate(genieX())
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(genieX().copy(profile = liteRt)) }
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerProtocol.validate(model().copy(profile = RustInferenceWorkerProfile.QWEN35_TEXT))
        }
    }

    @Test fun theLiteRtProfileNeverReachesTheRustLoader() {
        for (backend in RustInferenceWorkerBackend.entries) {
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerNativeJson.load(model(backend)) }
        }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerNativeJson.generate(request()) }
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerNativeJson.generate(request().copy(backend = RustInferenceWorkerBackend.CPU))
        }
    }

    @Test fun capturedProviderPairsWithProfileAndBackendBothWays() {
        val npu = RustInferenceWorkerBackend.QUALCOMM_NPU
        LocalNpuPairing.requirePaired(liteRt, npu, LocalNpuProvider.LITERT_LM)
        LocalNpuPairing.requirePaired(RustInferenceWorkerProfile.QWEN35_TEXT, npu, LocalNpuProvider.GENIEX)
        assertThrows(IllegalArgumentException::class.java) { LocalNpuPairing.requirePaired(liteRt, npu, LocalNpuProvider.GENIEX) }
        assertThrows(IllegalArgumentException::class.java) {
            LocalNpuPairing.requirePaired(RustInferenceWorkerProfile.QWEN35_TEXT, npu, LocalNpuProvider.LITERT_LM)
        }
        for (backend in RustInferenceWorkerBackend.entries.filter { it != npu && it != RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON }) for (provider in LocalNpuProvider.entries) {
            assertThrows(IllegalArgumentException::class.java) { LocalNpuPairing.requirePaired(liteRt, backend, provider) }
            // Existing CPU/Vulkan/Automatic behavior is independent of the Developer provider choice.
            for (profile in RustInferenceWorkerProfile.entries.filter { it != liteRt }) LocalNpuPairing.requirePaired(profile, backend, provider)
        }
        assertEquals(LocalNpuProvider.LITERT_LM, LocalNpuProvider.of(liteRt))
        assertTrue(RustInferenceWorkerProfile.entries.filter { it != liteRt }.all { LocalNpuProvider.of(it) == LocalNpuProvider.GENIEX })
    }

    @Test fun backendOrProviderChangesRequireAFreshWorker() {
        val cpu = LocalWorkerIdentity.of(model(RustInferenceWorkerBackend.CPU).copy(profile = RustInferenceWorkerProfile.FAST))
        val vulkan = cpu.copy(backend = RustInferenceWorkerBackend.VULKAN)
        val genie = LocalWorkerIdentity.of(genieX())
        val lite = LocalWorkerIdentity.of(model())
        assertEquals(LocalWorkerIdentity(RustInferenceWorkerBackend.CPU, null), cpu)
        assertEquals(LocalWorkerIdentity(RustInferenceWorkerBackend.QUALCOMM_NPU, LocalNpuProvider.GENIEX), genie)
        assertEquals(LocalWorkerIdentity(RustInferenceWorkerBackend.QUALCOMM_NPU, LocalNpuProvider.LITERT_LM), lite)
        assertFalse(LocalWorkerIdentity.requiresFreshWorker(null, lite))
        assertFalse(LocalWorkerIdentity.requiresFreshWorker(lite, lite))
        assertFalse(LocalWorkerIdentity.requiresFreshWorker(cpu, vulkan))
        assertTrue(LocalWorkerIdentity.requiresFreshWorker(genie, lite))
        assertTrue(LocalWorkerIdentity.requiresFreshWorker(lite, genie))
        assertTrue(LocalWorkerIdentity.requiresFreshWorker(cpu, lite))
        assertTrue(LocalWorkerIdentity.requiresFreshWorker(lite, cpu))
    }

    @Test fun unknownFinishReasonIsAdmittedOnlyForTheLiteRtNpuResult() {
        assertTrue(LiteRtNpuPolicy.finishReasonAdmitted("unknown", liteRt, RustInferenceWorkerBackend.QUALCOMM_NPU))
        assertFalse(LiteRtNpuPolicy.finishReasonAdmitted("unknown", RustInferenceWorkerProfile.QWEN35_TEXT, RustInferenceWorkerBackend.QUALCOMM_NPU))
        for (profile in RustInferenceWorkerProfile.entries) for (backend in RustInferenceWorkerBackend.entries) {
            if (profile != liteRt || backend != RustInferenceWorkerBackend.QUALCOMM_NPU)
                assertFalse(LiteRtNpuPolicy.finishReasonAdmitted("unknown", profile, backend))
            for (reason in listOf("stop", "length", "eos")) assertTrue(LiteRtNpuPolicy.finishReasonAdmitted(reason, profile, backend))
        }
    }

    @Test fun retiredCatalogTombstoneKeepsItsExactManualTextPins() {
        val pack = LocalModelCatalog.liteRtGemma4Sm8750
        assertFalse(pack in LocalModelCatalog.profiles)
        assertTrue(pack in LocalModelCatalog.storageProfiles)
        assertFalse(pack in LocalModelCatalog.standardProfiles)
        assertFalse(pack.id in LocalModelCatalog.requiredFusionIds)
        assertTrue(pack.developerOnly && pack.optionalLarge)
        assertFalse(pack.supportsImages || pack.automaticEligible || pack.preserveHiddenSelection)
        assertEquals(LiteRtNpuPolicy.DIRECTORY, pack.directoryName)
        assertEquals(LiteRtNpuPolicy.REVISION, pack.revision)
        val file = pack.files.single()
        assertEquals(LiteRtNpuPolicy.FILE, file.name); assertEquals(LiteRtNpuPolicy.BYTES, file.size); assertEquals(LiteRtNpuPolicy.SHA, file.sha256)
        assertEquals("https://huggingface.co/${LiteRtNpuPolicy.REPOSITORY}/resolve/${LiteRtNpuPolicy.REVISION}/${LiteRtNpuPolicy.FILE}", file.url)
        assertEquals(setOf("text_orcamini3_7b_q5", "text_orcamini3_7b_q4",
            "text_mistral03_7b_q8", "text_mistral03_7b_q4"),
            LocalModelCatalog.profiles.filter { it.developerOnly }.map { it.id }.toSet())
        assertEquals(setOf(pack.id, "text_orcamini3_7b_q5", "text_orcamini3_7b_q4",
            "text_mistral03_7b_q8", "text_mistral03_7b_q4"),
            LocalModelCatalog.storageProfiles.filter { it.developerOnly }.map { it.id }.toSet())
        assertNull(LocalFusionPolicy.choose(setOf(pack.id), LocalModelTask.CHAT,
            LocalDeviceResources(64L * 1024 * 1024 * 1024, false, true, 100, false, 0, true)))
        LiteRtNpuPolicy.validatePin(LiteRtNpuPolicy.BYTES, LiteRtNpuPolicy.SHA)
        assertThrows(IllegalArgumentException::class.java) { LiteRtNpuPolicy.validatePin(LiteRtNpuPolicy.BYTES - 1, LiteRtNpuPolicy.SHA) }
    }

    @Test fun packagedRuntimeIsTheProvenMinimalSetAndIsVerifiedExactly() {
        assertEquals(setOf("libLiteRtDispatch_Qualcomm.so", "libQnnHtp.so", "libQnnSystem.so", "libQnnHtpV79Stub.so", "libQnnHtpV79Skel.so"),
            LiteRtNpuPolicy.RUNTIME.map { it.name }.toSet())
        assertEquals(21_359_548L, LiteRtNpuPolicy.RUNTIME.sumOf { it.bytes })
        val native = temporary.newFolder("lib")
        assertFalse(LiteRtNpuPolicy.runtimePackaged(native))
        assertThrows(IllegalArgumentException::class.java) { LiteRtNpuPolicy.verifyRuntime(native) {} }
        LiteRtNpuPolicy.RUNTIME.forEach { pin -> File(native, pin.name).writeBytes(ByteArray(1)) }
        assertFalse(LiteRtNpuPolicy.runtimePackaged(native))
        assertThrows(IllegalArgumentException::class.java) { LiteRtNpuPolicy.verifyRuntime(native) {} }
        assertThrows(IllegalArgumentException::class.java) { LiteRtNpuPolicy.verifyRuntime(File(native, "missing")) {} }
    }

    @Test fun workerModelVerificationRefusesAnythingButTheCanonicalManagedFile() {
        val noBackup = temporary.newFolder("no_backup").canonicalFile
        val managed = File(noBackup, "local-vision/${LiteRtNpuPolicy.DIRECTORY}").apply { mkdirs() }
        val file = File(managed, LiteRtNpuPolicy.FILE).apply { writeBytes(ByteArray(16)) }
        val exact = RustInferenceWorkerModel(liteRt, file.path, "", managed.path, RustInferenceWorkerBackend.QUALCOMM_NPU)
        // Wrong size: refused before any hash is trusted.
        assertThrows(IllegalArgumentException::class.java) { LiteRtNpuPolicy.verifyModel(exact, noBackup) {} }
        val elsewhere = temporary.newFolder("elsewhere", LiteRtNpuPolicy.DIRECTORY).canonicalFile
        val copy = File(elsewhere, LiteRtNpuPolicy.FILE).apply { writeBytes(ByteArray(16)) }
        assertThrows(IllegalArgumentException::class.java) {
            LiteRtNpuPolicy.verifyModel(exact.copy(model = copy.path, originalAssets = elsewhere.path), noBackup) {}
        }
        assertThrows(IllegalArgumentException::class.java) {
            LiteRtNpuPolicy.verifyModel(exact.copy(backend = RustInferenceWorkerBackend.CPU), noBackup) {}
        }
    }

    @Test fun workerCacheIsPrivateToOnePidAndStaleWorkerCachesAreRemoved() {
        val cache = temporary.newFolder("cache")
        val stale = File(cache, "${LiteRtNpuPolicy.CACHE_DIRECTORY}/41").apply { mkdirs(); File(this, "old.bin").writeBytes(ByteArray(4)) }
        val owned = LiteRtNpuPolicy.workerCacheDirectory(cache, 42)
        assertEquals(File(cache.canonicalFile, "${LiteRtNpuPolicy.CACHE_DIRECTORY}/42"), owned)
        assertTrue(owned.isDirectory); assertFalse(stale.exists())
        File(owned, "current.bin").writeBytes(ByteArray(4))
        assertEquals(owned, LiteRtNpuPolicy.workerCacheDirectory(cache, 42))
        assertTrue(File(owned, "current.bin").isFile)
        assertThrows(IllegalArgumentException::class.java) { LiteRtNpuPolicy.workerCacheDirectory(cache, 0) }
    }
}
