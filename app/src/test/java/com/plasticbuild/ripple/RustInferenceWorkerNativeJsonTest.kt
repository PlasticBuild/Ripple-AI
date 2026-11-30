package com.plasticbuild.ripple

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RustInferenceWorkerNativeJsonTest {
    @Test fun taskRouteJsonIsExplicitWhileOrdinaryAnswersHaveNoConstraintField() {
        val ordinary = RustInferenceWorkerRequest(RustInferenceWorkerProfile.BALANCED, "/owned/model", "/owned/projector", "/owned/assets",
            LocalTaskRouter.SYSTEM, listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "Explain fractions.")), 32)
        fun json(request: RustInferenceWorkerRequest): JSONObject = JSONObject(RustInferenceWorkerProtocol.text(RustInferenceWorkerNativeJson.generate(request)))
        val plain = json(ordinary)
        assertEquals(false, plain.has("outputMode"))
        val task = json(ordinary.copy(outputMode = RustInferenceWorkerOutputMode.TASK_ROUTE))
        assertEquals(plain.keys().asSequence().toSet() + "outputMode", task.keys().asSequence().toSet())
        assertEquals("task_route", task.getString("outputMode"))
        task.remove("outputMode"); assertEquals(plain.toString(), task.toString())
    }

    @Test fun loadJsonKeepsDenseCacheForEveryBackendAfterWireRoundTrip() {
        val request = RustInferenceWorkerRequest(RustInferenceWorkerProfile.FAST,
            "/private/model.gguf", "/private/projector.gguf", "/private/assets", "",
            listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "Read")))
        val backends = mapOf(RustInferenceWorkerBackend.CPU to "cpu",
            RustInferenceWorkerBackend.AUTOMATIC to "automatic", RustInferenceWorkerBackend.VULKAN to "vulkan")
        val caches = mapOf(RustInferenceWorkerCache.DENSE to "dense")
        for ((backend, backendName) in backends) for ((cache, cacheName) in caches) {
            val wire = RustInferenceWorkerProtocol.encode(request.copy(backend = backend, cache = cache))
            val decoded = RustInferenceWorkerProtocol.decode(wire)
            val encoded = RustInferenceWorkerNativeJson.load(decoded)
            val json = JSONObject(RustInferenceWorkerProtocol.text(encoded))
            assertEquals(setOf("profile", "model", "projector", "originalAssets", "backend", "cache"),
                json.keys().asSequence().toSet())
            assertEquals(backendName, json.getString("backend"))
            assertEquals(cacheName, json.getString("cache"))
            assertEquals("balanced", json.getString("profile"))
            assertEquals(request.model, json.getString("model"))
            assertEquals(request.projector, json.getString("projector"))
            assertEquals(request.originalAssets, json.getString("originalAssets"))
            encoded.fill(0)
            wire.fill(0)
        }
    }

    @Test fun loadOnlyJsonHasNoPromptImagesSamplerOrGenerationLimit() {
        val model = RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT,
            "/private/model.gguf", "", "/private/metadata")
        val bytes = RustInferenceWorkerNativeJson.load(model)
        try {
            val json = JSONObject(RustInferenceWorkerProtocol.text(bytes))
            assertEquals(setOf("profile", "model", "projector", "originalAssets", "backend", "cache"), json.keys().asSequence().toSet())
            assertEquals("qwen35_text", json.getString("profile"))
            assertEquals("", json.getString("projector"))
        } finally { bytes.fill(0) }
    }

}
