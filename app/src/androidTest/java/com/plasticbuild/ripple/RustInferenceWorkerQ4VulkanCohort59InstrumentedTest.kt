package com.plasticbuild.ripple

import android.app.ActivityManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Explicit public Q4_0 Vulkan cohort; root owns offline controls and final QA retirement. */
@RunWith(AndroidJUnit4::class)
class RustInferenceWorkerQ4VulkanCohort59InstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val mainPid = Process.myPid()
    private val clients = ArrayList<RustInferenceWorkerClient>()
    private var originalPreferences: Map<String, *>? = null

    @Before fun requireExclusivePublicCohort() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("q4VulkanCohort") == "qa59-q4-vulkan-explicit")
        val id = requireNotNull(args.getString("q4VulkanFixtureId"))
        require(id.matches(Regex("b59-vulkan-[a-z0-9]{8,32}")))
        assertTrue(BuildConfig.DEBUG); assertEquals(135, BuildConfig.VERSION_CODE)
        assertEquals("Build 59", BuildConfig.VERSION_NAME)
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertEquals(app.applicationInfo.uid, Process.myUid())
        assertTrue(Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertEquals(2, RustInferenceWorkerProtocol.VERSION)
        assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse(ModelDownloadWork.hasWork()); assertNull("Never adopt another owner's worker", privatePid())
        val root = File(app.noBackupFilesDir.canonicalFile, "rust-inference-q4-vulkan59-instrumented/$id")
        assertEquals(root.absolutePath, root.canonicalPath); assertTrue(root.isDirectory)
        assertEquals(setOf("fixture.json"), requireNotNull(root.list()).toSet())
        val marker = File(root, "fixture.json")
        assertEquals(marker.absolutePath, marker.canonicalPath); assertTrue(marker.isFile && marker.length() in 1..512)
        val raw = marker.readBytes(); assertTrue(raw.all { it.toInt() in 0..127 })
        val json = JSONObject(raw.toString(Charsets.US_ASCII))
        assertEquals(setOf("schema", "fixtureId", "modelSha256"), json.keys().asSequence().toSet())
        assertEquals(1, json.getInt("schema")); assertEquals(id, json.getString("fixtureId"))
        assertEquals(RustInferenceNpuPolicy.SHA, json.getString("modelSha256"))
        originalPreferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
    }

    @After fun joinOwnedClients(): Unit = runBlocking {
        var failure: Throwable? = null
        for (client in clients.asReversed()) {
            try { client.cancelActive(); client.closeAndJoin() }
            catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        try {
            assertEquals(mainPid, Process.myPid())
            originalPreferences?.let { assertEquals(it, app.getSharedPreferences("circle_custom", 0).all.toMap()) }
        } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw AssertionError("Cohort retirement/preservation unconfirmed", it) }
    }

    @Test fun actualRustVulkanSameQ4ShortAppleCohort(): Unit = runBlocking { cohort() }

    private suspend fun cohort() {
        val backend = RustInferenceWorkerBackend.VULKAN
        val profile = LocalModelCatalog.qwen35Q4Text
        assertEquals(RustInferenceNpuPolicy.PROFILE_ID, profile.id)
        val installed = requireNotNull(LocalModelManager.installedModel(app, profile.id))
        assertEquals("", installed.projectorPath)
        val file = File(installed.modelPath).canonicalFile
        val expected = File(app.noBackupFilesDir.canonicalFile,
            "local-vision/${RustInferenceNpuPolicy.DIRECTORY}/${RustInferenceNpuPolicy.FILE}")
        assertEquals(expected, file); assertTrue(file.isFile); assertEquals(RustInferenceNpuPolicy.BYTES, file.length())
        val model = RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT, file.path, "",
            requireNotNull(file.parentFile).path, backend, RustInferenceWorkerCache.DENSE)
        val sampler = RustInferenceWorkerSampler(temperature = 0.55f, topK = 20, topP = 0.9f,
            repeatPenalty = 1.08f, presencePenalty = 0f, seed = 5901)
        val request = RustInferenceWorkerRequest(model.profile, model.model, "", model.originalAssets,
            SYSTEM, listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, QUESTION)), 128,
            sampler, false, backend, RustInferenceWorkerCache.DENSE)
        val client = RustInferenceWorkerClient(app).also(clients::add)
        val prepareAt = SystemClock.elapsedRealtime()
        withTimeout(93_000L) { client.prepare(model, 90_000L, owners.addAndGet(2)) }
        val prepareMs = SystemClock.elapsedRealtime() - prepareAt
        assertTrue(client.canStart()); val workerPid = awaitPrivatePid()
        var loaded = RustInferenceLoadedBackend.UNKNOWN
        var gpuLayers: Int? = null; var cpuLayers: Int? = null
        var loadMs = -1L; var generateAt = -1L; var firstAt = -1L; var pieces = 0
        val streamed = StringBuilder(); val began = SystemClock.elapsedRealtime()
        val result = withTimeout(93_000L) {
            client.generate(request, 90_000L, owners.addAndGet(2), onObservation = { event ->
                when (event.stage) {
                    RustInferenceWorkerStage.LOAD_START -> Unit
                    RustInferenceWorkerStage.LOAD_END -> { loaded = event.loadedBackend; loadMs = requireNotNull(event.durationMs)
                        gpuLayers = event.vulkanLayers; cpuLayers = event.cpuLayers }
                    RustInferenceWorkerStage.GENERATE_START -> generateAt = SystemClock.elapsedRealtime() - began
                }
            }) { channel, text ->
                assertEquals(0, channel); assertTrue(text.isNotEmpty()); assertFalse('\uFFFD' in text)
                if (firstAt < 0) firstAt = SystemClock.elapsedRealtime() - began
                streamed.append(text); pieces++
            }
        }
        val endMs = SystemClock.elapsedRealtime() - began
        val text = result.text.trim()
        val observation = JSONObject().put("schema", 1).put("question", QUESTION).put("systemPrompt", SYSTEM)
            .put("requestedBackend", backend.nativeId).put("loadedBackend", loaded.name)
            .put("profile", model.profile.id).put("modelSha256", RustInferenceNpuPolicy.SHA)
            .put("modelBytes", file.length()).put("contextTokens", 4096)
            .put("temperature", sampler.temperature.toDouble()).put("topK", sampler.topK).put("topP", sampler.topP.toDouble())
            .put("repeatPenalty", sampler.repeatPenalty.toDouble()).put("presencePenalty", sampler.presencePenalty.toDouble())
            .put("seed", sampler.seed).put("minP", 0.0)
            .put("sameRequestSampler", true).put("samplerMatched", true).put("contextMatched", true)
            .put("comparisonReference", "RustInferenceWorkerQ4BackendCohort59InstrumentedTest.actualRustCpuSameQ4ShortAppleCohort")
            .put("layerCountsAvailable", gpuLayers != null).put("vulkanLayers", gpuLayers ?: JSONObject.NULL)
            .put("cpuLayers", cpuLayers ?: JSONObject.NULL).put("layerCountsArePreparedLinearMethods", true)
            .put("q4UploadRepresentation", "lossless_signed_q8").put("q4GpuBytesPerBlock", 36).put("q4SourceBytesPerBlock", 18)
            .put("originalCpuWeightsRetained", true).put("allOperatorsOnGpu", false)
            .put("gpuCompletedWorkObserved", false)
            .put("thinkingRequested", false).put("outputCap", 128).put("localReplyPolicyApplied", false)
            .put("prepareMs", prepareMs).put("generateLoadMs", loadMs).put("generateStartMs", generateAt)
            .put("firstDeltaMs", firstAt).put("terminalMs", endMs).put("promptTokens", result.promptTokens)
            .put("outputTokens", result.outputTokens).put("finishReason", result.finishReason)
            .put("rawPrefix", prefix(result.text, 300)).put("rawTail", tail(result.text, 300))
            .put("rawUnicodeCharacters", result.text.codePointCount(0, result.text.length))
            .put("streamExact", result.text == streamed.toString()).put("workerPid", workerPid)
            .put("operatorExecutionProven", false).put("acceptedAsPass", false)
        instrumentation.sendStatus(2, Bundle().apply { putString("ripple59Q4VulkanPublicAnswer", observation.toString()) })
        assertEquals("Explicit Vulkan must load Vulkan; CPU fallback cannot pass", RustInferenceLoadedBackend.VULKAN, loaded)
        assertTrue("At least one quantized linear must be prepared on GPU", requireNotNull(gpuLayers) > 0)
        assertNotNull("CPU-layer accounting required for an admitted Vulkan session", cpuLayers)
        assertTrue(pieces > 0); assertEquals(result.text, streamed.toString()); assertEquals("", result.thinking)
        assertTrue(result.promptTokens in 1..4096)
        assertTrue(result.outputTokens in 1..128); assertFalse(result.needsReload); assertTrue(client.canStart())
        assertTrue(loadMs >= 0 && generateAt >= 0 && firstAt in generateAt..endMs)
        assertTrue("Natural completion required: ${result.finishReason}", result.finishReason in setOf("eos", "stop", "stop_sequence"))
        assertTrue("Complete practical apple answer; raw tail=" + JSONObject.quote(tail(text, 300)), text.length >= 20 &&
            Regex("\\bapple\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) &&
            PREPARATION.containsMatchIn(text) && EATING.containsMatchIn(text) && text.last() in ".!?")
        assertTrue("One or two complete sentences required", Regex("[.!?](?=\\s|$)").findAll(text).count() in 1..2)
        assertFalse("Plain text required", '\n' in text || MARKDOWN.containsMatchIn(text))
        assertFalse("Known unsafe or nonsensical seed advice", SEED_TONGUE.containsMatchIn(text) ||
            text.split(Regex("[.!?;\\n]")).any { UNSAFE_PARTS.containsMatchIn(it) && !NEGATED_ADVICE.containsMatchIn(it) })
        assertFalse("No hidden protocol", "<|" in text || "<think>" in text || "</think>" in text ||
            text.startsWith('{') || text.startsWith('['))
        client.closeAndJoin(); assertFalse(client.reusable()); assertEquals(mainPid, Process.myPid())
        observation.put("acceptedAsPass", true).put("qualityPassed", true).put("nativeReleaseJoined", true)
            .put("workerProcessDeathProven", false).put("requiresHostQaRetirement", true).put("requiresJUnitAndCleanupPass", true)
        instrumentation.sendStatus(2, Bundle().apply { putString("ripple59Q4VulkanCohort", observation.toString()) })
    }

    private fun privatePid(): Int? = app.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
        .filter { it.uid == Process.myUid() && it.processName == app.packageName + ":inference" }
        .also { assertTrue(it.size <= 1) }.singleOrNull()?.pid

    private suspend fun awaitPrivatePid(): Int = withTimeout(3_000L) {
        var pid = privatePid(); while (pid == null) { delay(10); pid = privatePid() }
        requireNotNull(pid).also { assertTrue(it > 0 && it != mainPid) }
    }

    private fun prefix(text: String, maximum: Int) = text.substring(0, text.offsetByCodePoints(0, minOf(maximum, text.codePointCount(0, text.length))))
    private fun tail(text: String, maximum: Int) = text.substring(text.offsetByCodePoints(text.length, -minOf(maximum, text.codePointCount(0, text.length))))

    private companion object {
        const val QUESTION = "How do you eat an apple?"
        const val SYSTEM = "Answer the user's question in one or two complete plain-text sentences. Give practical, safe instructions. Do not use headings, lists, or Markdown."
        val PREPARATION = Regex("\\b(wash|washed|washing|rinse|rinsed|rinsing)\\b", RegexOption.IGNORE_CASE)
        val EATING = Regex("\\b(bite|bites|biting|slice|slices|slicing|chew|chewing|cut|cuts|cutting|peel|peels|peeled|peeling)\\b", RegexOption.IGNORE_CASE)
        val MARKDOWN = Regex("(?:^|\\s)(?:[-*+] |[0-9]+[.)] |#{1,6} )|\\*\\*|```")
        val SEED_TONGUE = Regex("\\bseeds?\\b[^.!?\\n]{0,48}\\btongue\\b", RegexOption.IGNORE_CASE)
        val UNSAFE_PARTS = Regex("\\b(eat|swallow|chew|consume)\\s+(?:(?:the|apple|all|whole|its|those)\\s+){0,3}(?:core|seeds?)\\b", RegexOption.IGNORE_CASE)
        val NEGATED_ADVICE = Regex("\\b(do not|don't|never|avoid|discard|remove)\\b", RegexOption.IGNORE_CASE)
        val owners = AtomicLong(591559000)
    }
}
