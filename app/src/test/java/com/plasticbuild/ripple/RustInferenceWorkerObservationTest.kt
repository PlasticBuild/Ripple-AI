package com.plasticbuild.ripple

import android.os.Bundle
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RustInferenceWorkerObservationTest {
    @Test fun allClosedStagesAndLoadAssignmentsRoundTripWithoutAnyFreeTextField() {
        val events = listOf(RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_START),
            RustInferenceWorkerObservation(RustInferenceWorkerStage.GENERATE_START)) +
            RustInferenceLoadedBackend.entries.flatMap { backend -> listOf(0L, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS)
                .map { RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END, it, backend) } }
        events.forEach { event ->
            val bundle = event.bundle()
            assertEquals(setOf("stage", "durationMs", "loadedBackend"), bundle.keySet())
            assertEquals(event, RustInferenceWorkerObservation.decode(bundle))
            assertTrue(bundle.keySet().all { bundle.get(it) is Number })
        }
    }

    @Test fun malformedMissingOrUnboundedStageMetadataIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerObservation.decode(Bundle()) }
        val valid = RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END, 5, RustInferenceLoadedBackend.CPU)
        listOf("stage", "loadedBackend").forEach { key ->
            val bad = valid.bundle().apply { putInt(key, 127) }
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerObservation.decode(bad) }
        }
        listOf(-2L, RustInferenceWorkerProtocol.MAX_TIMEOUT_MS + 1).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerObservation.decode(valid.bundle().apply { putLong("durationMs", invalid) })
            }
        }
    }

    @Test fun optionalLayerCountsPreserveOldEventsAndRoundTripOnlyNumericMetadata() {
        val old = RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END, 5, RustInferenceLoadedBackend.VULKAN)
        assertNull(RustInferenceWorkerObservation.decode(old.bundle()).vulkanLayers)
        val events = listOf(
            RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END, 5, RustInferenceLoadedBackend.CPU, 0, null),
            RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END, 5, RustInferenceLoadedBackend.VULKAN, 12, 40))
        events.forEach { event -> assertEquals(event, RustInferenceWorkerObservation.decode(event.bundle())) }
        val npu = RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END, 5, RustInferenceLoadedBackend.QUALCOMM_NPU)
        assertFalse(npu.bundle().containsKey("vulkanLayers")); assertFalse(npu.bundle().containsKey("cpuLayers"))
        assertThrows(IllegalArgumentException::class.java) { npu.copy(vulkanLayers = 0) }
        assertThrows(IllegalArgumentException::class.java) { old.copy(vulkanLayers = 0) }
        assertThrows(IllegalArgumentException::class.java) { old.copy(cpuLayers = 1) }
        for (bad in listOf(-1, RustInferenceWorkerObservation.MAX_LAYERS + 1)) {
            assertThrows(IllegalArgumentException::class.java) { old.copy(vulkanLayers = bad) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerObservation.decode(old.bundle().apply { putString("vulkanLayers", "12") })
        }
    }

    @Test fun explicitNativeVulkanRefusesZeroLayersCpuOrMalformedCounts() {
        fun load(backend: String = "rust_vulkan", gpu: Any = 12, cpu: Any = 40) = JSONObject()
            .put("backend", backend).put("vulkanLayers", gpu).put("cpuLayers", cpu)
        val accepted = RustInferenceWorkerObservation.fromNativeLoad(5, load(), RustInferenceWorkerBackend.VULKAN)
        assertEquals(12, accepted.vulkanLayers); assertEquals(40, accepted.cpuLayers)
        val cpu = RustInferenceWorkerObservation.fromNativeLoad(5, load("rust_cpu", 0, JSONObject.NULL), RustInferenceWorkerBackend.CPU)
        assertEquals(0, cpu.vulkanLayers); assertNull(cpu.cpuLayers)
        for (bad in listOf(load("rust_cpu", 0), load(gpu = 0), load(gpu = -1), load(gpu = 1.5),
            load(gpu = "12"), load(cpu = -1), load("unknown"), load().apply { remove("vulkanLayers") })) {
            assertThrows(Exception::class.java) {
                RustInferenceWorkerObservation.fromNativeLoad(5, bad, RustInferenceWorkerBackend.VULKAN)
            }
        }
    }

    @Test fun onlyLoadEndCanCarryDurationOrSelectedBackend() {
        listOf(RustInferenceWorkerStage.LOAD_START, RustInferenceWorkerStage.GENERATE_START).forEach { stage ->
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerObservation(stage, 2) }
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerObservation(stage, null, RustInferenceLoadedBackend.VULKAN) }
        }
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END) }
    }

    @Test fun serviceWorkerPidIsOptionalNumericAndRoundTrips() {
        val event = RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_START, pid = 321)
        val bundle = event.bundle()
        assertEquals(321, bundle.getInt("pid"))
        assertEquals(event, RustInferenceWorkerObservation.decode(bundle))
        for (bad in listOf(-1, 0)) {
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerObservation.decode(event.bundle().apply { putInt("pid", bad) })
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            RustInferenceWorkerObservation.decode(event.bundle().apply { putString("pid", "321") })
        }
    }
}
