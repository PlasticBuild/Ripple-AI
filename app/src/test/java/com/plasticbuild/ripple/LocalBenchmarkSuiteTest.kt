package com.plasticbuild.ripple

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class LocalBenchmarkSuiteTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val reportFile get() = java.io.File(app.filesDir, "validation/local-model-benchmark.json")

    @Before fun reset() {
        reportFile.delete()
        LocalModelManager.configureDownloadFixture(null, null)
    }

    @After fun cleanup() {
        reportFile.delete()
        LocalModelManager.configureDownloadFixture(null, null)
    }

    private fun installTinyQuality() {
        val bytes = listOf("benchmark chat model".toByteArray(), "benchmark projector".toByteArray())
        val files = bytes.mapIndexed { index, data ->
            LocalModelFile(LocalModelCatalog.quality.files[index].name, data.size.toLong(),
                MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) },
                "https://example.invalid/$index")
        }
        val storage = LocalModelStorage(kotlin.io.path.createTempDirectory("bench-fixture").toFile(), files, "test", 0L) { url ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getContentLengthLong() = bytes[url.path.last().digitToInt()].size.toLong()
                override fun getInputStream() = ByteArrayInputStream(bytes[url.path.last().digitToInt()])
            }
        }
        runBlocking { storage.install() }
        LocalModelManager.configureDownloadFixture("quality", storage)
    }

    private fun row(profileId: String = "quality", backend: String = "CPU", photo: Boolean = false,
        warm: Boolean = true, status: String = LocalBenchmarkSuite.Status.COMPLETE.wire,
        totalMillis: Long? = 2000L, outputTokens: Int? = 20, workerPeakPssKiB: Long? = null) = LocalBenchmarkSuite.Row(profileId,
        backend, photo, warm, status, totalMillis, 500L, 900L, outputTokens, null, null, "CPU", null, workerPeakPssKiB)

    @Test fun supportedBackendInventoryNeverPairsQualcommNpuWithOtherPacks() {
        LocalModelCatalog.profiles.forEach { profile ->
            val engines = LocalBenchmarkSuite.enginesFor(profile)
            assertTrue(profile.id, engines.isNotEmpty() || profile.id == "ultra_quality")
            assertEquals(profile.id, engines.size, engines.distinct().size)
            if (profile.id != RustInferenceNpuPolicy.PROFILE_ID)
                assertFalse(profile.id, RustInferenceWorkerBackend.QUALCOMM_NPU in engines)
        }
        if (GenieXAvailability.enabled)
            assertTrue(RustInferenceWorkerBackend.QUALCOMM_NPU in
                LocalBenchmarkSuite.enginesFor(LocalModelCatalog.qwen35Q4Text))
    }

    @Test fun quantSpecificBackendsExcludeUnsupportedRustAndVulkanPaths() {
        val bonsai = LocalModelCatalog.bonsai2
        assertEquals(true, RustInferenceWorkerProfile.forCatalogId(bonsai.id).supportsRustCpu)
        assertFalse(RustInferenceWorkerProfile.forCatalogId(bonsai.id).supportsVulkan)
        assertFalse(RustInferenceWorkerBackend.VULKAN in LocalBenchmarkSuite.enginesFor(bonsai))
        val ultra = LocalModelCatalog.ultraQuality
        val native = RustInferenceWorkerProfile.forCatalogId(ultra.id)
        assertFalse(native.supportsRustCpu)
        assertFalse(native.supportsVulkan)
        assertTrue(LocalBenchmarkSuite.enginesFor(ultra).none {
            it == RustInferenceWorkerBackend.CPU || it == RustInferenceWorkerBackend.VULKAN
        })
    }

    @Test fun enginesForOfferVulkanExactlyWhereTheRustProviderSupportsIt() {
        // Quant-specific exclusions are stricter than architecture-level provider support.
        val vulkanTextIds = setOf("qwen35_4b_q5_text", "qwen35_08b_q4_0_text",
            "text_lfm3_17b_q4", "text_minicpm5_2b_q4")
        LocalModelCatalog.profiles.filterNot { it.developerOnly }.forEach { profile ->
            val expectVulkan = (profile.supportsImages && profile.id !in setOf("ultra_quality", "bonsai2_4b_q2")) || profile.id in vulkanTextIds
            assertEquals(profile.id, expectVulkan,
                RustInferenceWorkerBackend.VULKAN in LocalBenchmarkSuite.enginesFor(profile))
        }
    }

    @Test fun enginesForStayOffHexagonOnUnsupportedDevices() {
        if (DirectHexagonAvailability.available()) return // a qualified SM8750 host may offer it
        LocalModelCatalog.profiles.forEach { profile ->
            assertFalse(profile.id,
                RustInferenceWorkerBackend.LLAMA_CPP_HEXAGON in LocalBenchmarkSuite.enginesFor(profile))
        }
    }

    @Test fun optionalTextPacksWithoutAWireEntryRemainBenchmarkableOnCpu() {
        val pack = LocalModelCatalog.profiles.single { it.id == "text_llama32_1b_q4" }
        assertEquals(listOf(RustInferenceWorkerBackend.CPU), LocalBenchmarkSuite.enginesFor(pack))
    }

    @Test fun casesForIsEmptyUntilAPackIsInstalled() {
        assertTrue(LocalBenchmarkSuite.casesFor(app,
            setOf(RustInferenceWorkerBackend.CPU, RustInferenceWorkerBackend.VULKAN), true).isEmpty())
    }

    @Test fun casesForExpandsPhotosOnlyForVisionPacksAndSelectedEngines() {
        installTinyQuality()
        val textOnly = LocalBenchmarkSuite.casesFor(app, setOf(RustInferenceWorkerBackend.CPU), false)
        assertEquals(listOf(LocalBenchmarkSuite.Case("quality", RustInferenceWorkerBackend.CPU, false)), textOnly)
        val withPhotos = LocalBenchmarkSuite.casesFor(app, setOf(RustInferenceWorkerBackend.CPU), true)
        assertEquals(listOf(LocalBenchmarkSuite.Case("quality", RustInferenceWorkerBackend.CPU, false),
            LocalBenchmarkSuite.Case("quality", RustInferenceWorkerBackend.CPU, true)), withPhotos)
        assertTrue(withPhotos.all { it.backend != RustInferenceWorkerBackend.QUALCOMM_NPU || !it.photo })
        assertEquals("Balanced · CPU · photo", withPhotos.last().label)
        // Deselected engines produce no cases.
        assertTrue(LocalBenchmarkSuite.casesFor(app, emptySet(), true).isEmpty())
    }

    @Test fun runRejectsEmptyAndOversizedPlansBeforeTouchingTheRuntime() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { LocalBenchmarkSuite.run(app, emptyList()) }
        }
        val oversized = List(49) { LocalBenchmarkSuite.Case("quality", RustInferenceWorkerBackend.CPU, false) }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { LocalBenchmarkSuite.run(app, oversized) }
        }
    }

    @Test fun rankingUsesOnlyTheFastestCompleteWarmRuns() {
        val rows = listOf(
            row(totalMillis = 4000L, outputTokens = 20),                    // slower warm run: ignored
            row(totalMillis = 2000L, outputTokens = 20),                    // 10 tokens/s: the pack pace
            row(warm = false, totalMillis = 500L, outputTokens = 20),       // cold rows never rank
            row(status = "timeout", totalMillis = 100L, outputTokens = 20), // incomplete rows never rank
            row(totalMillis = 2000L, outputTokens = 1),                     // degenerate rows never rank
            row(backend = "Vulkan", totalMillis = 1000L, outputTokens = 20))
        val ranking = LocalBenchmarkSuite.ranking(rows)
        assertEquals(2, ranking.size)
        // Within one pack the faster engine ranks first.
        assertEquals("quality", ranking[0].profileId)
        assertEquals("Vulkan", ranking[0].backend)
        assertEquals(20.0, ranking[0].tokensPerSecond, 0.001)
        assertEquals("CPU", ranking[1].backend)
        assertEquals(10.0, ranking[1].tokensPerSecond, 0.001)
    }

    @Test fun bestEnginePerPackPicksTheFastestEngineAndOrdersPacksBySpeed() {
        val rows = listOf(
            row(profileId = "quality", backend = "CPU", totalMillis = 2000L, outputTokens = 20),
            row(profileId = "quality", backend = "Vulkan", totalMillis = 1000L, outputTokens = 20),
            row(profileId = "bonsai2_4b_q2", backend = "CPU", totalMillis = 800L, outputTokens = 20))
        val best = LocalBenchmarkSuite.bestEnginePerPack(rows)
        assertEquals(listOf("bonsai2_4b_q2", "quality"), best.map { it.profileId })
        assertEquals("Vulkan", best.single { it.profileId == "quality" }.backend)
        assertEquals(20.0, best.single { it.profileId == "quality" }.tokensPerSecond, 0.001)
    }

    @Test fun performanceOrderUsesSpeedThenEfficiencyAndRejectsForeignDeviceEvidence() {
        val rows = listOf(
            row(profileId = "quality", backend = "CPU", totalMillis = 2000L, outputTokens = 20,
                workerPeakPssKiB = 1024 * 1024),
            row(profileId = "bonsai2_4b_q2", backend = "CPU", totalMillis = 800L, outputTokens = 20,
                workerPeakPssKiB = 2 * 1024 * 1024),
            row(profileId = "max_quality", backend = "CPU", totalMillis = 800L, outputTokens = 20,
                workerPeakPssKiB = 1024 * 1024))
        val expected = listOf("max_quality", "bonsai2_4b_q2", "quality")
        assertEquals(expected, LocalBenchmarkSuite.performanceOrder(rows))
        val persist = LocalBenchmarkSuite::class.java.getDeclaredMethod("persist",
            android.content.Context::class.java, List::class.java).apply { isAccessible = true }
        persist.invoke(LocalBenchmarkSuite, app, rows)
        assertEquals(expected, LocalBenchmarkSuite.performanceOrder(app))
        val metadata = org.json.JSONObject(reportFile.readText())
        metadata.put("deviceModel", "foreign-test-device")
        reportFile.writeText(metadata.toString())
        assertTrue(LocalBenchmarkSuite.performanceOrder(app).isEmpty())
    }

    @Config(sdk = [29])
    @Test fun preSDevicesDoNotReadSocModelOrUseIncompatibleBenchmarkRouting() {
        val persist = LocalBenchmarkSuite::class.java.getDeclaredMethod("persist",
            android.content.Context::class.java, List::class.java).apply { isAccessible = true }
        persist.invoke(LocalBenchmarkSuite, app, listOf(row()))
        val metadata = org.json.JSONObject(reportFile.readText())
        assertEquals("", metadata.getString("soc"))
        assertTrue(LocalBenchmarkSuite.performanceOrder(app).isEmpty())
    }

    @Test fun persistedReportSurvivesAReloadAndKeepsOnlyTheNewestRows() {
        val rows = (1..100).map { index ->
            LocalBenchmarkSuite.Row("quality", "CPU", index % 2 == 0, index % 3 == 0, "complete",
                1000L + index, 100L + index, 200L + index, 20 + index % 5,
                1000L + index, 2000L + index, "CPU", if (index % 7 == 0) "note $index" else null)
        }
        val persist = LocalBenchmarkSuite::class.java.getDeclaredMethod("persist",
            android.content.Context::class.java, List::class.java).apply { isAccessible = true }
        persist.invoke(LocalBenchmarkSuite, app, rows)
        val loaded = LocalBenchmarkSuite.loadPersisted(app)
        assertEquals(rows.takeLast(96), loaded)
        assertEquals(loaded, LocalBenchmarkSuite.report.value)
    }

    @Test fun workerMemoryEfficiencyIsSeparateFromSpeedAndRequiresSamples() {
        val rows = listOf(
            row(profileId = "quality", backend = "CPU", totalMillis = 2000L, outputTokens = 20,
                workerPeakPssKiB = 1024 * 1024),
            row(profileId = "quality", backend = "Vulkan", totalMillis = 1000L, outputTokens = 20,
                workerPeakPssKiB = 4 * 1024 * 1024),
            row(profileId = "bonsai2_4b_q2", backend = "CPU", totalMillis = 800L, outputTokens = 20,
                workerPeakPssKiB = 2 * 1024 * 1024),
            row(profileId = "max_quality", backend = "CPU", totalMillis = 500L, outputTokens = 20))
        val fastest = LocalBenchmarkSuite.bestEnginePerPack(rows)
        assertEquals(listOf("max_quality", "bonsai2_4b_q2", "quality"), fastest.map { it.profileId })
        assertEquals("Vulkan", fastest.single { it.profileId == "quality" }.backend)
        val efficient = LocalBenchmarkSuite.efficiencyPerPack(rows)
        assertEquals(listOf("bonsai2_4b_q2", "quality"), efficient.map { it.profileId })
        assertEquals("CPU", efficient.single { it.profileId == "quality" }.backend)
        assertEquals(12.5, efficient[0].tokensPerSecondPerGiB!!, 0.001)
        assertEquals(10.0, efficient[1].tokensPerSecondPerGiB!!, 0.001)
        assertEquals(2 * 1024 * 1024L, efficient[0].workerPeakPssKiB)
    }

    @Test fun sampledWorkerMemoryPersistsAndLegacyReportsLeaveItAbsent() {
        val sampled = row(workerPeakPssKiB = 456_789L)
        val persist = LocalBenchmarkSuite::class.java.getDeclaredMethod("persist",
            android.content.Context::class.java, List::class.java).apply { isAccessible = true }
        persist.invoke(LocalBenchmarkSuite, app, listOf(sampled))
        assertEquals(sampled, LocalBenchmarkSuite.loadPersisted(app)?.single())
        reportFile.writeText("""{"schema":1,"rows":[{"profileId":"quality","backend":"CPU","photo":false,"warm":true,"status":"complete","totalMillis":2000,"outputTokens":20}]}""")
        val legacy = LocalBenchmarkSuite.loadPersisted(app)?.single()
        assertEquals(2000L, legacy?.totalMillis)
        assertNull(legacy?.workerPeakPssKiB)
    }

    @Test fun persistedReportWithNullOptionalsRoundTrips() {
        val rows = listOf(LocalBenchmarkSuite.Row("quality", "CPU", false, false, "refused",
            null, null, null, null, null, null, null, null))
        val persist = LocalBenchmarkSuite::class.java.getDeclaredMethod("persist",
            android.content.Context::class.java, List::class.java).apply { isAccessible = true }
        persist.invoke(LocalBenchmarkSuite, app, rows)
        assertEquals(rows, LocalBenchmarkSuite.loadPersisted(app))
    }

    @Test fun resumePlanCarriesOnlyCompleteRequestedCasesAndRemeasuresTheRest() {
        val textCase = LocalBenchmarkSuite.Case("quality", RustInferenceWorkerBackend.CPU, false)
        val photoCase = LocalBenchmarkSuite.Case("quality", RustInferenceWorkerBackend.CPU, true)
        val vulkanCase = LocalBenchmarkSuite.Case("quality", RustInferenceWorkerBackend.VULKAN, false)
        val complete = listOf(row(warm = false), row(), row())
        val partial = listOf(row(photo = true), row(photo = true, totalMillis = 3000L))
        val stale = listOf(row(profileId = "max_quality"))
        val (carried, todo) = LocalBenchmarkSuite.resumePlan(listOf(textCase, photoCase, vulkanCase),
            complete + partial + stale)
        assertEquals(complete, carried)
        assertEquals(listOf(photoCase, vulkanCase), todo)
        // Nothing requested means nothing carried, even with a rich prior report.
        val (noneCarried, allTodo) = LocalBenchmarkSuite.resumePlan(listOf(vulkanCase), complete)
        assertTrue(noneCarried.isEmpty())
        assertEquals(listOf(vulkanCase), allTodo)
    }
}
