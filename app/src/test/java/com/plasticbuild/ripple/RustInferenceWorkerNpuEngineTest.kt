package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class RustInferenceWorkerNpuEngineTest {
    private fun model() = RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT,
        "/owned/local-vision/${RustInferenceNpuPolicy.DIRECTORY}/${RustInferenceNpuPolicy.FILE}", "",
        "/owned/local-vision/${RustInferenceNpuPolicy.DIRECTORY}", RustInferenceWorkerBackend.QUALCOMM_NPU)
    private fun request() = model().let { RustInferenceWorkerRequest(it.profile, it.model, "", it.originalAssets,
        "literal system", listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "public")),
        maxOutputTokens = 32, sampler = RustInferenceWorkerSampler(presencePenalty = 0f), backend = it.backend) }
    private class Bridge : RustInferenceNpuBridge {
        val events = ArrayList<String>()
        val cancelled = ArrayList<Pair<Long, Long>>()
        var insideInitialize: (() -> Unit)? = null
        var insideLoad: (() -> Unit)? = null
        var insideGenerate: (() -> Unit)? = null
        var text = "public answer"
        var seed = 0
        var output: Array<String>? = null
        override fun initialize(directory: String): Array<String> {
            events += "initialize"; insideInitialize?.invoke(); return arrayOf("0.8.0", "plugin", "HTP0", "HTP device")
        }
        override fun load(id: Long, model: String): Long { events += "load:$id"; insideLoad?.invoke(); return 7 }
        override fun generate(session: Long, id: Long, request: RustInferenceWorkerRequest, seed: Int,
            delta: (String) -> Boolean): Array<String> {
            events += "generate:$id"; this.seed = seed; insideGenerate?.invoke()
            check(delta(text))
            return output ?: arrayOf(text, "4", "2", "10", "0", "10", "20", "eos")
        }
        override fun cancel(session: Long, id: Long): Boolean { cancelled += session to id; return true }
    }
    private class Fixture {
        val bridge = Bridge()
        val lease = Any()
        val events = ArrayList<String>()
        val engine = RustInferenceWorkerNpuEngine(acquire = {
            events += "acquire"; RustInferenceNpuPack("/verified/runtime", GenieXRuntimePack.MANIFEST_SHA, lease)
        }, verify = { _, current -> events += "verify"; current() }, bridge = bridge, randomSeed = { 123 })
        fun prepare(id: Long = 1) = engine.prepare(id, model()) {}
        private fun model() = RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT,
            "/owned/local-vision/${RustInferenceNpuPolicy.DIRECTORY}/${RustInferenceNpuPolicy.FILE}", "",
            "/owned/local-vision/${RustInferenceNpuPolicy.DIRECTORY}", RustInferenceWorkerBackend.QUALCOMM_NPU)
    }

    @Test fun prepareLoadsWithoutGeneratingAndWarmRequestReusesOneSessionAndLease() {
        val f = Fixture(); f.prepare(); f.prepare(2)
        assertEquals(listOf("verify", "acquire"), f.events)
        assertEquals(listOf("initialize", "load:1"), f.bridge.events)
        val pieces = ArrayList<ByteArray>()
        val result = f.engine.generate(3, request(), {}) { pieces += it.copyOf(); true }
        assertEquals("public answer", result.text)
        assertEquals(result.text, pieces.joinToString("") { RustInferenceWorkerProtocol.text(it) })
        assertEquals("", result.thinking); assertFalse(result.needsReload)
        assertEquals(123, f.bridge.seed)
        assertTrue(f.engine.touched); assertFalse(f.engine.poisoned)
        assertEquals(listOf("initialize", "load:1", "generate:3"), f.bridge.events)
    }

    @Test fun cancellationDuringInitializeDoesNotStartLoadAndCannotBecomeReady() {
        val f = Fixture()
        f.bridge.insideInitialize = { assertFalse(f.engine.cancel(2)); assertTrue(f.engine.cancel(1)) }
        assertThrows(IllegalStateException::class.java) { f.prepare() }
        assertEquals(listOf("initialize"), f.bridge.events)
        assertTrue(f.engine.touched); assertTrue(f.engine.poisoned)
        assertThrows(IllegalStateException::class.java) { f.prepare(3) }
        val pack = f.engine.javaClass.getDeclaredField("pack").apply { isAccessible = true }.get(f.engine) as RustInferenceNpuPack
        assertSame(f.lease, pack.lease)
    }

    @Test fun matchedLoadAndGenerationCancellationUseTheirExactSessionAndPoison() {
        val loading = Fixture()
        loading.bridge.insideLoad = { assertTrue(loading.engine.cancel(1)) }
        assertThrows(IllegalStateException::class.java) { loading.prepare() }
        assertEquals(listOf(0L to 1L), loading.bridge.cancelled)
        val generating = Fixture(); generating.prepare()
        generating.bridge.insideGenerate = { assertFalse(generating.engine.cancel(99)); assertTrue(generating.engine.cancel(2)) }
        assertThrows(IllegalStateException::class.java) { generating.engine.generate(2, request(), {}) { true } }
        assertEquals(listOf(7L to 2L), generating.bridge.cancelled)
        assertTrue(generating.engine.poisoned)
    }

    @Test fun revokedCurrentOwnerAndCallbackRefusalCannotProduceLateSuccess() {
        val stale = Fixture(); stale.prepare()
        assertThrows(IllegalStateException::class.java) { stale.engine.generate(2, request(), { error("revoked") }) { true } }
        assertEquals(listOf("initialize", "load:1"), stale.bridge.events)
        val refused = Fixture(); refused.prepare()
        assertThrows(IllegalStateException::class.java) { refused.engine.generate(2, request(), {}) { false } }
        assertTrue(refused.engine.poisoned)
    }

    @Test fun longUnicodeChunksStayCompleteBoundedAndByteExact() {
        val f = Fixture(); f.prepare(); f.bridge.text = "é😀".repeat(4000)
        val pieces = ArrayList<ByteArray>()
        val answer = f.engine.generate(2, request().copy(sampler = request().sampler.copy(seed = 42)), {}) { pieces += it.copyOf(); true }
        assertTrue(pieces.size > 1)
        assertTrue(pieces.all { it.size in 1..RustInferenceWorkerProtocol.MAX_PIECE_BYTES })
        assertEquals(answer.text, pieces.joinToString("") { RustInferenceWorkerProtocol.text(it) })
        assertEquals(42, f.bridge.seed)
    }

    @Test fun closedNativeResultRefusesMalformedCountsMediaAndStopReason() {
        for (bad in listOf(arrayOf("text"), arrayOf("public answer", "04", "2", "10", "0", "10", "20", "eos"),
            arrayOf("public answer", "4", "33", "10", "0", "10", "20", "eos"),
            arrayOf("public answer", "4", "2", "10", "1", "10", "20", "eos"),
            arrayOf("public answer", "4", "2", "10", "0", "10", "20", "private path"))) {
            val f = Fixture(); f.prepare(); f.bridge.output = bad
            assertThrows(IllegalArgumentException::class.java) { f.engine.generate(2, request(), {}) { true } }
            assertTrue(f.engine.poisoned)
        }
    }
}
