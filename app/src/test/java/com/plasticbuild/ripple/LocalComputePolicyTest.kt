package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LocalComputePolicyTest {
    private fun model(profile: RustInferenceWorkerProfile, backend: RustInferenceWorkerBackend) =
        RustInferenceWorkerModel(profile,"/public/model.gguf",if (profile.supportsImages) "/public/projector.gguf" else "",
            "/public/assets",backend,RustInferenceWorkerCache.DENSE)

    @Test fun automaticResolvesEveryAdmittedProfileToConcreteCpuWithoutChangingModelIdentity() {
        for (profile in RustInferenceWorkerProfile.entries) {
            val requested=model(profile,RustInferenceWorkerBackend.AUTOMATIC)
            val concrete=LocalComputePolicy.resolve(requested,automaticModel=false,fusion=false,directHexagon=false)
            assertEquals(requested.copy(backend=RustInferenceWorkerBackend.CPU),concrete)
            assertEquals(RustInferenceWorkerBackend.AUTOMATIC,requested.backend)
            // Unsupported formats and LiteRT-LM must fail closed instead of acquiring an invalid CPU path.
            if (profile==RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750 || !profile.supportsRustCpu)
                assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encodePrepare(concrete) }
            else assertEquals(concrete,RustInferenceWorkerProtocol.decodePrepare(RustInferenceWorkerProtocol.encodePrepare(concrete)))
        }
    }
    @Test fun quantIncompatiblePacksUseOnlyExactQualifiedHexagonForAutomatic() {
        val catalog = LocalModelCatalog.ultraQuality
        val exact = RustInferenceWorkerModel(RustInferenceWorkerProfile.MAX_QUALITY,
            "/data/user/0/test/no_backup/local-vision/${catalog.directoryName}/${catalog.files[0].name}",
            "/data/user/0/test/no_backup/local-vision/${catalog.directoryName}/${catalog.files[1].name}",
            "/data/user/0/test/no_backup/rust-inference/assets", RustInferenceWorkerBackend.AUTOMATIC)
        val direct = LocalComputePolicy.resolve(exact, true, true, directHexagon = true)
        assertEquals(RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON, direct.backend)
        RustInferenceWorkerProtocol.validate(direct)
        val noDirect = LocalComputePolicy.resolve(exact, true, true, directHexagon = false)
        assertEquals(RustInferenceWorkerBackend.CPU, noDirect.backend)
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(noDirect) }
        val manual = exact.copy(backend = RustInferenceWorkerBackend.VULKAN)
        assertEquals(manual, LocalComputePolicy.resolve(manual, false, false, directHexagon = true))
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(manual) }
        val bonsai = model(RustInferenceWorkerProfile.BONSAI2_4B, RustInferenceWorkerBackend.VULKAN)
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(bonsai) }
    }
    @Test fun rawAutomaticTextStillFailsProtocolWhileResolvedPrepareAndGenerateAgree() {
        val raw=model(RustInferenceWorkerProfile.QWEN35_TEXT,RustInferenceWorkerBackend.AUTOMATIC)
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encodePrepare(raw) }
        val concrete=LocalComputePolicy.resolve(raw,false,false)
        val request=RustInferenceWorkerRequest(concrete.profile,concrete.model,concrete.projector,concrete.originalAssets,
            "Public test",listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER,"How do you eat an apple?")),backend=concrete.backend,cache=concrete.cache)
        assertEquals(concrete,RustInferenceWorkerModel.from(RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(request))))
        assertEquals(concrete,LocalComputePolicy.resolve(concrete,false,false))
    }
    @Test fun explicitCpuAndSupportedVulkanRemainExactAndUnsupportedVulkanDoesNotFallBack() {
        for (profile in RustInferenceWorkerProfile.entries) {
            val cpu=model(profile,RustInferenceWorkerBackend.CPU)
            assertEquals(cpu,LocalComputePolicy.resolve(cpu,false,false))
            if (profile.supportsRustCpu && profile != RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750) RustInferenceWorkerProtocol.validate(cpu)
            else assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(cpu) }
            val vulkan=model(profile,RustInferenceWorkerBackend.VULKAN)
            val concrete=LocalComputePolicy.resolve(vulkan,false,false)
            assertEquals(vulkan,concrete)
            if (profile.supportsVulkan) RustInferenceWorkerProtocol.validate(concrete)
            else assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(concrete) }
        }
    }
    @Test fun explicitNpuRetainsItsManualOnlyPolicyAndExactManagedModelGate() {
        // An explicit -PrippleGenieX=true debug build keeps the GenieX manual-only policy unchanged.
        val directory="/public/"+RustInferenceNpuPolicy.DIRECTORY
        val npu=RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT,directory+"/"+RustInferenceNpuPolicy.FILE,"",directory,
            RustInferenceWorkerBackend.QUALCOMM_NPU)
        for (automatic in listOf(false,true)) for (fusion in listOf(false,true)) {
            val concrete=LocalComputePolicy.resolve(npu,automatic,fusion,genieX=true)
            assertEquals(if (automatic || fusion) npu.copy(backend=RustInferenceWorkerBackend.CPU) else npu,concrete)
            RustInferenceWorkerProtocol.validate(concrete)
        }
        val wrong=npu.copy(model=directory+"/other.gguf")
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(LocalComputePolicy.resolve(wrong,false,false,genieX=true)) }
        val automatic=LocalComputePolicy.resolve(npu.copy(backend=RustInferenceWorkerBackend.AUTOMATIC),false,false)
        assertEquals(RustInferenceWorkerBackend.CPU,automatic.backend)
    }
    @Test fun capturedPrepareDescriptorKeepsRawChoiceDistinctFromWarmAndDispatchIdentity() {
        val requested=model(RustInferenceWorkerProfile.QWEN35_TEXT,RustInferenceWorkerBackend.AUTOMATIC)
        val prepare=LocalComputePolicy.resolve(requested,false,false)
        val dispatch=RustInferenceWorkerModel.from(RustInferenceWorkerRequest(prepare.profile,prepare.model,prepare.projector,prepare.originalAssets,
            "Public test",listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER,"How do you eat an apple?")),backend=prepare.backend,cache=prepare.cache))
        assertEquals(prepare,dispatch)
        assertNotEquals(requested,prepare)
        assertEquals(requested.backend,RustInferenceWorkerBackend.AUTOMATIC)
        assertNotEquals(prepare,dispatch.copy(backend=RustInferenceWorkerBackend.VULKAN))
        assertNotEquals(prepare,dispatch.copy(model="/public/replacement.gguf"))
    }
    @Test fun evidencedAutomaticVulkanDoesNotExpandProfilesChangeManualChoicesOrDriftCapturedDescriptors() {
        for (profile in RustInferenceWorkerProfile.entries) {
            val raw = model(profile, RustInferenceWorkerBackend.AUTOMATIC)
            val concrete = LocalComputePolicy.resolve(raw, true, true,
                automaticBackend = RustInferenceWorkerBackend.VULKAN, directHexagon = false)
            assertEquals(if (profile.supportsVulkan)
                RustInferenceWorkerBackend.VULKAN else RustInferenceWorkerBackend.CPU, concrete.backend)
            assertEquals(raw.copy(backend = concrete.backend), concrete)
            assertEquals(RustInferenceWorkerBackend.AUTOMATIC, raw.backend)
            assertEquals(concrete, LocalComputePolicy.resolve(concrete, true, true,
                automaticBackend = RustInferenceWorkerBackend.CPU))
            for (choice in listOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.VULKAN)) {
                val manual = raw.copy(backend = choice)
                assertEquals(manual, LocalComputePolicy.resolve(manual, false, false,
                    automaticBackend = RustInferenceWorkerBackend.VULKAN))
            }
            assertEquals(RustInferenceWorkerBackend.CPU, LocalComputePolicy.resolve(raw, false, false,
                automaticBackend = RustInferenceWorkerBackend.QUALCOMM_NPU, directHexagon = false).backend)
        }
    }

    @Test fun automaticBonsaiDefaultsToExactQualifiedHexagonOnlyOnSupportedDevice() {
        val catalog = LocalModelCatalog.bonsai2
        val directory = "/data/user/0/test/no_backup/local-vision/${catalog.directoryName}"
        val exact = RustInferenceWorkerModel(RustInferenceWorkerProfile.BONSAI2_4B,
            "$directory/${catalog.files[0].name}", "$directory/${catalog.files[1].name}",
            "/data/user/0/test/no_backup/rust-inference/assets", RustInferenceWorkerBackend.AUTOMATIC)
        assertEquals(RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON,
            LocalComputePolicy.automaticDefault(exact, directAvailable = true))
        assertEquals(RustInferenceWorkerBackend.CPU,
            LocalComputePolicy.automaticDefault(exact, directAvailable = false))
        assertEquals(RustInferenceWorkerBackend.CPU,
            LocalComputePolicy.automaticDefault(exact.copy(model = "$directory/renamed.gguf"), directAvailable = true))
        assertEquals(RustInferenceWorkerBackend.CPU,
            LocalComputePolicy.automaticDefault(exact.copy(backend = RustInferenceWorkerBackend.CPU), directAvailable = true))
    }
}
