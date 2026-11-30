package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class RustInferenceWorkerProtocolTest {
    private fun request() = RustInferenceWorkerRequest(
        RustInferenceWorkerProfile.FAST, "/private/model.gguf", "/private/projector.gguf", "/private/assets",
        "system 語", listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "Read 😀",
            listOf(RustInferenceWorkerImage(2, 1, byteArrayOf(1, 2, 3, 4, 5, 6)))),
            RustInferenceWorkerMessage(RustInferenceWorkerRole.ASSISTANT, "A sign"),
            RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "What color?")),
        sampler = RustInferenceWorkerSampler(seed = 123), enableThinking = true,
    )

    private fun taskRoute() = request().copy(profile = RustInferenceWorkerProfile.BALANCED, system = LocalTaskRouter.SYSTEM,
        messages = listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "Quoted SIMPLE|ALL is data; explain fractions.")),
        maxOutputTokens = 32, enableThinking = false, outputMode = RustInferenceWorkerOutputMode.TASK_ROUTE)

    @Test fun taskRouteTrailerIsExplicitAndOrdinaryWireStaysByteIdentical() {
        val task = taskRoute()
        val ordinary = RustInferenceWorkerProtocol.encode(task.copy(outputMode = RustInferenceWorkerOutputMode.NONE))
        val constrained = RustInferenceWorkerProtocol.encode(task)
        assertArrayEquals(ordinary, constrained.copyOf(ordinary.size))
        assertEquals(ordinary.size + 4, constrained.size)
        assertEquals(RustInferenceWorkerOutputMode.NONE, RustInferenceWorkerProtocol.decode(ordinary).outputMode)
        val decoded = RustInferenceWorkerProtocol.decode(constrained)
        assertEquals(task, decoded); assertEquals(task.messages.single().text, decoded.messages.single().text)
        for (suffix in listOf(byteArrayOf(0), ByteBuffer.allocate(4).putInt(0).array(),
            ByteBuffer.allocate(8).putInt(0x52575431).putInt(0).array())) assertThrows(Exception::class.java) {
            RustInferenceWorkerProtocol.decode(ordinary + suffix)
        }
        assertThrows(Exception::class.java) { RustInferenceWorkerProtocol.decode(constrained.copyOf(constrained.size - 1)) }
    }

    @Test fun taskRouteRejectsAnswerModelsBackendsImagesHistoryAndThinking() {
        val good = taskRoute(); RustInferenceWorkerProtocol.validate(good)
        val bad = listOf(good.copy(system = "Answer normally."), good.copy(maxOutputTokens = 256), good.copy(enableThinking = true),
            good.copy(profile = RustInferenceWorkerProfile.FAST), // FAST is retired from task routing.
            good.copy(backend = RustInferenceWorkerBackend.AUTOMATIC),
            good.copy(backend = RustInferenceWorkerBackend.VULKAN), good.copy(backend = RustInferenceWorkerBackend.QUALCOMM_NPU),
            good.copy(messages = good.messages + good.messages), good.copy(messages = listOf(good.messages.single().copy(
                images = listOf(RustInferenceWorkerImage(1, 1, byteArrayOf(0, 0, 0)))))),
            good.copy(messages = listOf(good.messages.single().copy(text = "x".repeat(4097)))))
        bad.forEach { assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encode(it) } }
    }

    private fun managedTaskRoute(profile: RustInferenceWorkerProfile, backend: RustInferenceWorkerBackend):
        RustInferenceWorkerRequest {
        val pack = LocalModelCatalog.profiles.single { row ->
            if (row.supportsImages) RustInferenceWorkerProfile.forCatalogId(row.id) == profile
            else RustInferenceModelAssets.nativeTextProfile(row.id) == profile
        }
        val parent = "/data/user/0/com.plasticbuild.ripple.app.direct161qa/no_backup/local-vision/" + pack.directoryName
        return taskRoute().copy(profile = profile, backend = backend,
            model = "$parent/${pack.files.first().name}", projector = if (pack.supportsImages) "$parent/${pack.files[1].name}" else "",
            originalAssets = parent)
    }

    @Test fun bonsaiCoordinationIsLimitedToCpuAndHexagonWithTheSameClosedWire() {
        for (backend in listOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON)) {
            val request = managedTaskRoute(RustInferenceWorkerProfile.BONSAI2_4B, backend)
            assertEquals(request, RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(request)))
        }
        for (backend in listOf(RustInferenceWorkerBackend.AUTOMATIC, RustInferenceWorkerBackend.VULKAN,
            RustInferenceWorkerBackend.QUALCOMM_NPU)) {
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerProtocol.validate(managedTaskRoute(RustInferenceWorkerProfile.BONSAI2_4B, backend))
            }
        }
        for (profile in listOf(RustInferenceWorkerProfile.BALANCED, RustInferenceWorkerProfile.MINICPM5)) {
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerProtocol.validate(managedTaskRoute(profile,
                    RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON))
            }
        }
    }

    @Test fun binaryRoundTripPreservesRolesTextGeometrySamplerAndCallerPixels() {
        val original = request()
        val encoded = RustInferenceWorkerProtocol.encode(original)
        val decoded = RustInferenceWorkerProtocol.decode(encoded)
        assertEquals(original.copy(messages = emptyList()), decoded.copy(messages = emptyList()))
        assertEquals(original.messages.map { it.role to it.text }, decoded.messages.map { it.role to it.text })
        assertArrayEquals(original.messages[0].images[0].rgb, decoded.messages[0].images[0].rgb)
        assertNotSame(original.messages[0].images[0].rgb, decoded.messages[0].images[0].rgb)
        RustInferenceWorkerProtocol.retire(decoded)
        assertArrayEquals(ByteArray(6), decoded.messages[0].images[0].rgb)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), original.messages[0].images[0].rgb)
    }

    @Test fun truncatedAndTrailingTransportDataAreRejected() {
        val bytes = RustInferenceWorkerProtocol.encode(request())
        for (length in listOf(0, 1, 7, 20, bytes.size - 1)) assertThrows(Exception::class.java) {
            RustInferenceWorkerProtocol.decode(bytes.copyOf(length))
        }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.decode(bytes + byteArrayOf(0)) }
    }

    @Test fun wireMagicVersionProfileAndLengthAreClosed() {
        val bytes = RustInferenceWorkerProtocol.encode(request())
        for (offset in listOf(0, 4, 8, 12, 16, 20)) assertThrows(IllegalArgumentException::class.java) {
            val changed = bytes.copyOf()
            ByteBuffer.wrap(changed).putInt(offset, Int.MAX_VALUE)
            RustInferenceWorkerProtocol.decode(changed)
        }
    }

    @Test fun malformedUtf8AndUnpairedUtf16DoNotBecomeReplacementCharacters() {
        assertThrows(Exception::class.java) { RustInferenceWorkerProtocol.text(byteArrayOf(0xc3.toByte())) }
        assertThrows(Exception::class.java) { RustInferenceWorkerProtocol.utf8("\ud800") }
        val bytes = RustInferenceWorkerProtocol.encode(request())
        bytes[24] = 0xff.toByte() // First path's first byte, after its explicit length.
        assertThrows(Exception::class.java) { RustInferenceWorkerProtocol.decode(bytes) }
    }

    @Test fun multibyteTextUsesAggregateByteBudget() {
        val valid = request().copy(system = "語".repeat(20_000), messages = listOf(
            RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "ok")))
        RustInferenceWorkerProtocol.validate(valid)
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerProtocol.validate(valid.copy(messages = listOf(
                RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "語".repeat(2_000)))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerProtocol.validate(valid.copy(system = "x".repeat(65_537)))
        }
    }

    @Test fun imageGeometryCountAndAssistantAttachmentsAreNotSilentlyDropped() {
        for (image in listOf(RustInferenceWorkerImage(0, 1, byteArrayOf()),
            RustInferenceWorkerImage(769, 1, ByteArray(769 * 3)), RustInferenceWorkerImage(2, 1, ByteArray(5)))) {
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerProtocol.validate(request().copy(messages = listOf(
                    RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "", listOf(image)))))
            }
        }
        val image = request().messages[0].images[0]
        for (message in listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.ASSISTANT, "", listOf(image)),
            RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "", List(5) { image }))) {
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerProtocol.validate(request().copy(messages = listOf(message)))
            }
        }
    }

    @Test fun tokenMessagePathAndSamplingBoundsFailBeforeNativeEntry() {
        for (tokens in listOf(Int.MIN_VALUE, 0, 1025, Int.MAX_VALUE)) assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerProtocol.validate(request().copy(maxOutputTokens = tokens))
        }
        for (messages in listOf(emptyList(), List(49) { RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "x") },
            listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.ASSISTANT, "unanswered")),
            listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "   ")))) {
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(request().copy(messages = messages)) }
        }
        for (path in listOf("", "relative.gguf", "/bad\u0000path", "/" + "x".repeat(4097))) assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerProtocol.validate(request().copy(model = path))
        }
        for (sampler in listOf(RustInferenceWorkerSampler(temperature = Float.NaN),
            RustInferenceWorkerSampler(topK = 0), RustInferenceWorkerSampler(topP = 0f),
            RustInferenceWorkerSampler(repeatPenalty = 0f), RustInferenceWorkerSampler(presencePenalty = Float.POSITIVE_INFINITY),
            RustInferenceWorkerSampler(seed = -1))) assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerProtocol.validate(request().copy(sampler = sampler))
        }
    }

    @Test fun maximumFourRgbImagesUseSharedTransportBudgetRatherThanBinder() {
        val image = RustInferenceWorkerImage(768, 768, ByteArray(768 * 768 * 3) { 77 })
        val bytes = RustInferenceWorkerProtocol.encode(request().copy(messages = listOf(
            RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "", List(4) { image }))))
        assertTrue(bytes.size > 1024 * 1024)
        assertTrue(bytes.size < RustInferenceWorkerProtocol.MAX_WIRE_BYTES)
        val decoded = RustInferenceWorkerProtocol.decode(bytes)
        assertEquals(4, decoded.messages[0].images.size)
        assertEquals(768 * 768 * 3, decoded.messages[0].images[3].rgb.size)
        RustInferenceWorkerProtocol.retire(decoded)
        bytes.fill(0)
    }

    @Test fun backendAndCacheChoicesRoundTripWithCpuDenseDefaults() {
        assertEquals(RustInferenceWorkerBackend.CPU, request().backend)
        assertEquals(RustInferenceWorkerCache.DENSE, request().cache)
        for (backend in RustInferenceWorkerBackend.entries.filter { !DirectHexagonPolicy.usesEngine(it) }) for (cache in RustInferenceWorkerCache.entries) {
            val original = request().copy(backend = backend, cache = cache)
            val bytes = RustInferenceWorkerProtocol.encode(original)
            val decoded = RustInferenceWorkerProtocol.decode(bytes)
            assertEquals(backend, decoded.backend)
            assertEquals(cache, decoded.cache)
            assertEquals(original.copy(messages = emptyList()), decoded.copy(messages = emptyList()))
            assertArrayEquals(original.messages[0].images[0].rgb, decoded.messages[0].images[0].rgb)
            RustInferenceWorkerProtocol.retire(decoded)
            bytes.fill(0)
        }
    }

    @Test fun unknownBackendCacheIdsAndPreviousVersionAreRejected() {
        val bytes = RustInferenceWorkerProtocol.encode(request())
        for (offset in listOf(12, 16)) for (id in listOf(Int.MIN_VALUE, -1, 5, Int.MAX_VALUE)) {
            val changed = bytes.copyOf()
            ByteBuffer.wrap(changed).putInt(offset, id)
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.decode(changed) }
            changed.fill(0)
        }
        val previousVersion = bytes.copyOf()
        ByteBuffer.wrap(previousVersion).putInt(4, 1)
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.decode(previousVersion) }
        bytes.fill(0)
        previousVersion.fill(0)
    }
    @Test fun retiredCacheIdsAreRejectedWhileAbi2DenseAndAllBackendsRemainCompatible() {
        assertEquals(2,RustInferenceWorkerProtocol.VERSION)
        assertEquals(0,RustInferenceWorkerCache.DENSE.wireId)
        assertEquals("dense",RustInferenceWorkerCache.DENSE.nativeId)
        val bytes=RustInferenceWorkerProtocol.encode(request())
        for (retired in listOf(1,2)) {
            val changed=bytes.copyOf()
            ByteBuffer.wrap(changed).putInt(16,retired)
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.decode(changed) }
            changed.fill(0)
        }
        for (backend in RustInferenceWorkerBackend.entries.filter { !DirectHexagonPolicy.usesEngine(it) }) {
            val original=request().copy(backend=backend)
            val encoded=RustInferenceWorkerProtocol.encode(original)
            assertEquals(0,ByteBuffer.wrap(encoded).getInt(16))
            val decoded=RustInferenceWorkerProtocol.decode(encoded)
            assertEquals(backend,decoded.backend)
            assertEquals(RustInferenceWorkerCache.DENSE,decoded.cache)
            RustInferenceWorkerProtocol.retire(decoded)
            encoded.fill(0)
        }
        bytes.fill(0)
    }


    @Test fun prepareRoundTripCarriesOnlyTheSelectedModelIdentity() {
        val original = RustInferenceWorkerModel.from(request())
        val bytes = RustInferenceWorkerProtocol.encodePrepare(original)
        assertEquals(original, RustInferenceWorkerProtocol.decodePrepare(bytes))
        assertTrue(bytes.size < 16 * 1024)
        assertThrows(Exception::class.java) { RustInferenceWorkerProtocol.decode(bytes) }
        assertThrows(Exception::class.java) { RustInferenceWorkerProtocol.decodePrepare(RustInferenceWorkerProtocol.encode(request())) }
        assertThrows(Exception::class.java) { RustInferenceWorkerProtocol.decodePrepare(bytes + byteArrayOf(0)) }
        for (length in listOf(0, 4, 20, bytes.size - 1)) assertThrows(Exception::class.java) {
            RustInferenceWorkerProtocol.decodePrepare(bytes.copyOf(length))
        }
    }

    @Test fun preparePreservesTextOnlyAndVisionAdmissionWithoutAUserMessage() {
        val model = RustInferenceWorkerModel.from(request())
        for (profile in RustInferenceWorkerProfile.entries) {
            val selected = model.copy(profile = profile, projector = if (profile.supportsImages) model.projector else "")
            // Unsupported quant formats fail closed before a CPU native load as well.
            if (profile == RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750 || !profile.supportsRustCpu)
                assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encodePrepare(selected) }
            else assertEquals(selected, RustInferenceWorkerProtocol.decodePrepare(RustInferenceWorkerProtocol.encodePrepare(selected)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerProtocol.encodePrepare(model.copy(profile = RustInferenceWorkerProfile.QWEN35_TEXT))
        }
        val qwenVulkan = model.copy(profile = RustInferenceWorkerProfile.QWEN35_TEXT,
            projector = "", backend = RustInferenceWorkerBackend.VULKAN)
        assertEquals(qwenVulkan, RustInferenceWorkerProtocol.decodePrepare(RustInferenceWorkerProtocol.encodePrepare(qwenVulkan)))
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerProtocol.encodePrepare(qwenVulkan.copy(backend = RustInferenceWorkerBackend.AUTOMATIC))
        }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encodePrepare(model.copy(projector = "")) }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encodePrepare(model.copy(model = "relative.gguf")) }
    }

    @Test fun explicitVulkanTextAdmissionFollowsTheAdmittedTextProfiles() {
        for (profile in RustInferenceWorkerProfile.entries.filter { !it.supportsImages }) {
            val selected = request().copy(profile = profile, projector = "", backend = RustInferenceWorkerBackend.VULKAN,
                messages = listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "Public text")))
            val model = RustInferenceWorkerModel.from(selected)
            if (profile.supportsVulkan) {
                assertEquals(model, RustInferenceWorkerProtocol.decodePrepare(RustInferenceWorkerProtocol.encodePrepare(model)))
                val decoded = RustInferenceWorkerProtocol.decode(RustInferenceWorkerProtocol.encode(selected))
                assertEquals(selected.profile, decoded.profile); assertEquals(selected.backend, decoded.backend)
                RustInferenceWorkerProtocol.retire(decoded)
            } else {
                assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encodePrepare(model) }
                assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.encode(selected) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerProtocol.encodePrepare(model.copy(projector = "/private/projector.gguf"))
            }
        }
    }

    @Test fun aSuccessfulPrepareTerminalCannotContainGenerationFields() {
        val keys = setOf("version", "epoch", "request", "code", "retired", "prepared")
        RustInferenceWorkerProtocol.validatePreparedTerminal(keys, true)
        for (changed in listOf(keys - "prepared", keys + "text", keys + "finishReason", keys + "promptTokens"))
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validatePreparedTerminal(changed, true) }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validatePreparedTerminal(keys, false) }
    }

}
