package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.ComponentName
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Opt-in public text acceptance through the real private Service; never downloads or changes settings. */
@RunWith(AndroidJUnit4::class)
class RustInferenceWorkerNpuPhysical59InstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val mainPid = Process.myPid()
    private val clients = ArrayList<RustInferenceWorkerClient>()
    private var originalPreferences: Map<String, *>? = null

    @Before fun requireExclusiveOfflinePublicNpuFixture() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit physical NPU acceptance opt-in is required",
            args.getString("npuWorkerFixture") == "qa59-npu-physical-explicit")
        val id = requireNotNull(args.getString("npuWorkerFixtureId"))
        require(id.matches(Regex("b59-npu-[a-z0-9]{8,32}")))
        assertTrue(BuildConfig.DEBUG)
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertEquals(135, BuildConfig.VERSION_CODE); assertEquals("Build 59", BuildConfig.VERSION_NAME)
        assertEquals(app.applicationInfo.uid, Process.myUid())
        assertTrue(Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertTrue("This closed runtime supports only SM8750", GenieXRuntimePack.supportedDevice())
        assertEquals(2, RustInferenceWorkerProtocol.VERSION)
        assertNull("Root owns offline controls; the fixture never changes radios",
            app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse(ModelDownloadWork.hasWork())
        assertNull("Do not adopt another owner's private worker", privatePid())
        @Suppress("DEPRECATION") val service = app.packageManager.getServiceInfo(ComponentName(app, RustInferenceWorkerService::class.java), 0)
        assertFalse(service.exported); assertEquals(app.packageName + ":inference", service.processName)
        val root = File(app.noBackupFilesDir.canonicalFile, "rust-inference-npu59-instrumented/$id")
        assertEquals(root.absolutePath, root.canonicalPath); assertTrue(root.isDirectory)
        assertEquals(setOf("fixture.json"), requireNotNull(root.list()).toSet())
        val marker = File(root, "fixture.json")
        assertEquals(marker.absolutePath, marker.canonicalPath); assertTrue(marker.isFile && marker.length() in 1..512)
        val raw = marker.readBytes(); assertTrue(raw.all { it.toInt() in 0..127 })
        val json = JSONObject(raw.toString(Charsets.US_ASCII))
        assertEquals(setOf("schema", "fixtureId", "modelSha256", "runtimeManifestSha256"), json.keys().asSequence().toSet())
        assertEquals(1, json.getInt("schema")); assertEquals(id, json.getString("fixtureId"))
        assertEquals(RustInferenceNpuPolicy.SHA, json.getString("modelSha256"))
        assertEquals(GenieXRuntimePack.MANIFEST_SHA, json.getString("runtimeManifestSha256"))
        assertTrue("Root must provision the verified runtime before this test", GenieXRuntimePack.installed(app))
        originalPreferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
    }

    @After fun joinOnlyOwnedClientsAndPreserveMainPreferences(): Unit = runBlocking {
        var failure: Throwable? = null
        for (client in clients.asReversed()) {
            try { client.cancelActive(); client.closeAndJoin() }
            catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        }
        try {
            assertEquals(mainPid, Process.myPid())
            originalPreferences?.let { assertEquals(it, app.getSharedPreferences("circle_custom", 0).all.toMap()) }
            assertNull("No owned NPU process may survive cleanup", privatePid())
        } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw AssertionError("NPU retirement/preservation was not confirmed; keep the failed evidence", it) }
    }

    @Test fun actualPrepareThenAppleStreamCloseDeathAndFreshRebind(): Unit = runBlocking {
        val request = request()
        val first = newClient(); val prepareStart = SystemClock.elapsedRealtime()
        first.prepare(RustInferenceWorkerModel.from(request), REQUEST_MS, nextOwner())
        val prepareMs = SystemClock.elapsedRealtime() - prepareStart
        assertTrue("Prompt-free PREPARE must be reusable", first.canStart())
        val firstPid = awaitPrivatePid()
        val before = apple(first, request)
        closeAndProveDeath(first, firstPid)
        val second = newClient(); val after = apple(second, request)
        val reboundPid = awaitPrivatePid()
        assertNotEquals("Rebind must create a fresh private process", firstPid, reboundPid)
        closeAndProveDeath(second, reboundPid)
        emit("prepare_apple_close_death_rebind", JSONObject().put("prepareMs", prepareMs)
            .put("firstWorkerPid", firstPid).put("reboundWorkerPid", reboundPid)
            .put("firstPromptTokens", before.promptTokens).put("firstOutputTokens", before.outputTokens)
            .put("reboundPromptTokens", after.promptTokens).put("reboundOutputTokens", after.outputTokens)
            .put("appleQualityPassed", true).put("streamExact", true).put("closeDeathRebind", true))
    }

    @Test fun actualLoadStartStopRetiresOnlyOwnedWorkerBeforeFreshAnswer(): Unit = runBlocking {
        val client = newClient(); val owner = nextOwner(); var loadStart = false; var generateStart = false
        var stopAt = -1L; var workerPid: Int? = null
        val result = runCatching {
            withTimeout(REQUEST_MS + 3_000) {
                client.generate(request(), REQUEST_MS, owner, onObservation = { event ->
                    if (event.stage == RustInferenceWorkerStage.GENERATE_START) generateStart = true
                    if (event.stage == RustInferenceWorkerStage.LOAD_START && !loadStart) {
                        loadStart = true; workerPid = privatePid(); stopAt = SystemClock.elapsedRealtime()
                        client.cancelRequest(owner)
                    }
                }) { _, _ -> }
            }
        }
        assertTrue("Stop must observe the actual admitted load phase", loadStart && stopAt >= 0)
        assertFailure(result.exceptionOrNull(), owner, RustInferenceFailureKind.CANCELLED)
        assertTrue("Load Stop must retire within the existing bounded lifecycle", SystemClock.elapsedRealtime() - stopAt <= 3_000)
        val stopElapsed = SystemClock.elapsedRealtime() - stopAt
        val pid = requireNotNull(workerPid); closeAndProveDeath(client, pid)
        val rebound = newClient(); apple(rebound, request()); closeAndProveDeath(rebound, awaitPrivatePid())
        emit("load_start_stop_rebind", JSONObject().put("workerPid", pid).put("loadStartObserved", true)
            .put("generateStartObserved", generateStart).put("stopElapsedMs", stopElapsed)
            .put("sdkPhaseAtCancellationKnown", false).put("joinedDeathRebind", true))
    }

    @Test fun wrongGenerationOwnerContinuesAndMatchedStopRetiresBeforeRebind(): Unit = runBlocking {
        val client = newClient(); client.prepare(model(), REQUEST_MS, nextOwner())
        val workerPid = awaitPrivatePid(); val owner = nextOwner()
        val first = CompletableDeferred<Unit>(); val continued = CompletableDeferred<Unit>()
        val pieces = AtomicInteger(); val wrongSent = AtomicBoolean(false)
        coroutineScope {
            val pending = async {
                runCatching { client.generate(request(LONG_PROMPT, 512), REQUEST_MS, owner) { channel, text ->
                    assertEquals(0, channel); assertTrue(text.isNotEmpty())
                    pieces.incrementAndGet(); first.complete(Unit); if (wrongSent.get()) continued.complete(Unit)
                } }
            }
            var primary: Throwable? = null
            try {
                withTimeout(REQUEST_MS) { first.await() }
                assertFalse(pending.isCompleted); client.cancelRequest(owner + 1); wrongSent.set(true)
                withTimeout(10_000) { continued.await() }
                assertFalse("Wrong-owner Stop must not retire this generation", pending.isCompleted)
                val began = SystemClock.elapsedRealtime(); client.cancelRequest(owner)
                val result = withTimeout(3_000) { pending.await() }
                assertFailure(result.exceptionOrNull(), owner, RustInferenceFailureKind.CANCELLED)
                val elapsed = SystemClock.elapsedRealtime() - began
                closeAndProveDeath(client, workerPid)
                emit("matched_generation_stop", JSONObject().put("workerPid", workerPid).put("pieces", pieces.get())
                    .put("wrongOwnerContinued", true).put("stopElapsedMs", elapsed).put("joinedDeath", true))
            } catch (failure: Throwable) { primary = failure; throw failure }
            finally {
                withContext(NonCancellable) {
                    try { client.cancelRequest(owner); client.closeAndJoin(); withTimeout(3_000) { pending.join() } }
                    catch (failure: Throwable) { primary?.addSuppressed(failure) ?: throw failure }
                }
            }
        }
        val rebound = newClient(); apple(rebound, request()); closeAndProveDeath(rebound, awaitPrivatePid())
    }

    @Test fun actualOneSecondPrepareDeadlineRetiresOnlyWorkerAndAllowsFreshAnswer(): Unit = runBlocking {
        val client = newClient(); val owner = nextOwner(); val began = SystemClock.elapsedRealtime()
        coroutineScope {
            val pending = async { runCatching { client.prepare(model(), 1_000L, owner) } }
            var primary: Throwable? = null
            try {
                val workerPid = awaitPrivatePid()
                val result = withTimeout(4_000) { pending.await() }
                val elapsed = SystemClock.elapsedRealtime() - began
                assertFailure(result.exceptionOrNull(), owner, RustInferenceFailureKind.DEADLINE)
                assertTrue("A normal completion or outer timeout cannot qualify the 1s deadline", elapsed in 900L..3_750L)
                closeAndProveDeath(client, workerPid)
                emit("one_second_prepare_deadline", JSONObject().put("workerPid", workerPid).put("deadlineMs", 1_000)
                    .put("elapsedMs", elapsed).put("promptFree", true).put("sdkPhaseAtCancellationKnown", false).put("joinedDeath", true))
            } catch (failure: Throwable) { primary = failure; throw failure }
            finally {
                withContext(NonCancellable) {
                    try { client.cancelRequest(owner); client.closeAndJoin(); withTimeout(3_000) { pending.join() } }
                    catch (failure: Throwable) { primary?.addSuppressed(failure) ?: throw failure }
                }
            }
        }
        val rebound = newClient(); apple(rebound, request()); closeAndProveDeath(rebound, awaitPrivatePid())
    }

    private fun newClient() = RustInferenceWorkerClient(app).also(clients::add)

    private fun model(): RustInferenceWorkerModel {
        val profile = LocalModelCatalog.qwen35Q4Text
        assertEquals(RustInferenceNpuPolicy.PROFILE_ID, profile.id)
        val installed = requireNotNull(LocalModelManager.installedModel(app, profile.id))
        assertEquals("", installed.projectorPath)
        val file = File(installed.modelPath).canonicalFile
        val expected = File(app.noBackupFilesDir.canonicalFile,
            "local-vision/${RustInferenceNpuPolicy.DIRECTORY}/${RustInferenceNpuPolicy.FILE}")
        assertEquals(expected, file); assertTrue(file.isFile); assertEquals(RustInferenceNpuPolicy.BYTES, file.length())
        // The real Service independently hashes all model bytes within its owned load deadline.
        return RustInferenceWorkerModel(RustInferenceWorkerProfile.QWEN35_TEXT, file.path, "",
            requireNotNull(file.parentFile).path, RustInferenceWorkerBackend.QUALCOMM_NPU, RustInferenceWorkerCache.DENSE)
    }

    private fun request(question: String = QUESTION, cap: Int = 128) = model().let {
        RustInferenceWorkerRequest(it.profile, it.model, it.projector, it.originalAssets, "You are a concise assistant.",
            listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, question)), cap,
            sampler = RustInferenceWorkerSampler(temperature = 0.55f, presencePenalty = 0f, seed = 5901),
            backend = it.backend, cache = it.cache)
    }

    private suspend fun apple(client: RustInferenceWorkerClient, request: RustInferenceWorkerRequest): RustInferenceWorkerResult {
        val answer = StringBuilder(); var pieces = 0; var loadedNpu = false
        var loadMs = -1L; var generateAt = -1L; var firstAt = -1L
        val began = SystemClock.elapsedRealtime()
        val result = withTimeout(REQUEST_MS + 3_000) {
            client.generate(request, REQUEST_MS, nextOwner(), onObservation = { event ->
                when (event.stage) {
                    RustInferenceWorkerStage.LOAD_START -> Unit
                    RustInferenceWorkerStage.LOAD_END -> { loadedNpu = event.loadedBackend == RustInferenceLoadedBackend.QUALCOMM_NPU; loadMs = requireNotNull(event.durationMs) }
                    RustInferenceWorkerStage.GENERATE_START -> generateAt = SystemClock.elapsedRealtime() - began
                }
            }) { channel, text ->
                assertEquals(0, channel); assertTrue(text.isNotEmpty()); assertFalse('\uFFFD' in text)
                if (firstAt < 0) firstAt = SystemClock.elapsedRealtime() - began
                answer.append(text); pieces++
            }
        }
        val endMs = SystemClock.elapsedRealtime() - began
        val sample = result.text.substring(0, result.text.offsetByCodePoints(0, minOf(300, result.text.codePointCount(0, result.text.length))))
        val tailPoints = minOf(300, result.text.codePointCount(0, result.text.length))
        val tail = result.text.substring(result.text.offsetByCodePoints(result.text.length, -tailPoints))
        instrumentation.sendStatus(2, Bundle().apply { putString("ripple59NpuPublicAnswer", JSONObject()
            .put("case", "apple").put("question", QUESTION).put("sample", sample).put("acceptedAsPass", false)
            .put("elapsedMs", endMs).put("loadMs", loadMs).put("generateStartMs", generateAt).put("firstDeltaMs", firstAt)
            .put("promptTokens", result.promptTokens).put("outputTokens", result.outputTokens)
            .put("rawTail", tail).put("rawUnicodeCharacters", result.text.codePointCount(0, result.text.length))
            .put("finishReason", result.finishReason).put("outputCap", request.maxOutputTokens)
            .put("thinkingRequested", request.enableThinking).put("systemPrompt", request.system)
            .put("temperature", request.sampler.temperature.toDouble()).put("topK", request.sampler.topK)
            .put("topP", request.sampler.topP.toDouble()).put("repeatPenalty", request.sampler.repeatPenalty.toDouble())
            .put("presencePenalty", request.sampler.presencePenalty.toDouble()).put("seed", request.sampler.seed)
            .put("minP", RustInferenceNpuPolicy.MIN_P.toDouble()).put("contextTokens", RustInferenceNpuPolicy.CONTEXT)
            .put("samplerMatched", false).put("localReplyPolicyApplied", false)
            .put("strictHtp0LoadObserved", loadedNpu).put("operatorExecutionProven", false).toString()) })
        assertTrue("Real strict-HTP0 SDK load gate must be observed", loadedNpu)
        assertTrue(pieces > 0); assertEquals(result.text, answer.toString()); assertEquals("", result.thinking)
        assertTrue(result.promptTokens in 1..RustInferenceNpuPolicy.CONTEXT)
        assertTrue(result.outputTokens in 1..request.maxOutputTokens)
        assertTrue(loadMs >= 0 && generateAt >= 0 && firstAt in generateAt..endMs)
        assertFalse(result.needsReload); assertTrue(client.canStart())
        assertTrue("Practical apple instruction; public answer=" + JSONObject.quote(sample), result.text.length >= 20 &&
            Regex("\\bapple\\b", RegexOption.IGNORE_CASE).containsMatchIn(result.text) && EATING_ACTION.containsMatchIn(result.text))
        assertTrue(result.text.trim().last() in ".!?")
        assertFalse("No hidden protocol", "<|" in result.text || "<think>" in result.text || "</think>" in result.text ||
            result.text.trimStart().startsWith('{') || result.text.trimStart().startsWith('['))
        return result
    }

    private fun assertFailure(failure: Throwable?, owner: Long, expected: RustInferenceFailureKind) {
        assertTrue("Typed correlated failure is required: $failure", failure is RustInferenceWorkerFailure)
        val typed = failure as RustInferenceWorkerFailure
        assertEquals(owner, typed.ownerToken); assertTrue(typed.wireRequestId > 0)
        assertEquals(expected, typed.kind)
        assertEquals("NPU cancellation must be proved by actual private Binder death", RustInferenceRetirementProof.BINDER_DEATH, typed.retirementProof)
    }

    private fun privatePid(): Int? = app.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
        .filter { it.uid == Process.myUid() && it.processName == app.packageName + ":inference" }
        .also { assertTrue("At most one private model process", it.size <= 1) }.singleOrNull()?.pid

    private suspend fun awaitPrivatePid(): Int = withTimeout(3_000) {
        var pid = privatePid()
        while (pid == null) { delay(10); pid = privatePid() }
        requireNotNull(pid).also { assertTrue(it > 0 && it != mainPid) }
    }

    private suspend fun closeAndProveDeath(client: RustInferenceWorkerClient, pid: Int) {
        assertTrue(pid > 0 && pid != mainPid); client.closeAndJoin()
        withTimeout(3_000) { while (privatePid() == pid) delay(10) }
        assertNull("Never adopt a replacement owned by another caller", privatePid())
        assertFalse(client.reusable()); assertEquals(mainPid, Process.myPid())
    }

    private fun emit(case: String, fields: JSONObject) {
        fields.put("case", case).put("mainPid", mainPid).put("syntheticOnly", true).put("backend", "qualcomm_npu")
            .put("requestedSdkDevice", "HTP0").put("operatorExecutionProven", false).put("caseBodyPassed", true)
            .put("requiresJUnitAndCleanupPass", true)
        instrumentation.sendStatus(2, Bundle().apply { putString("ripple59NpuWorker", fields.toString()) })
    }

    private companion object {
        const val REQUEST_MS = 90_000L
        const val QUESTION = "How do you eat an apple?"
        const val LONG_PROMPT = "Count consecutive integers from 1 towards 100000, separated by spaces. Write only numbers; do not summarize or stop."
        val EATING_ACTION = Regex("\\b(wash|washed|washing|rinse|rinsing|bite|bites|biting|slice|slices|slicing|chew|chewing|cut|cuts|cutting|peel|peels|peeled|peeling)\\b", RegexOption.IGNORE_CASE)
        val owners = AtomicLong(590159000)
        fun nextOwner(): Long = owners.addAndGet(2)
    }
}
