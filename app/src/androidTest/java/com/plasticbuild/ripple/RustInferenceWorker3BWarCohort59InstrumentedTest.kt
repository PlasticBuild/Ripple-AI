package com.plasticbuild.ripple

import android.app.ActivityManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/** Fixed public direct-worker quality diagnosis; neither a UI test nor a backend comparison. */
@RunWith(AndroidJUnit4::class)
class RustInferenceWorker3BWarCohort59InstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val mainPid = Process.myPid()
    private var client: RustInferenceWorkerClient? = null
    private var originalPreferences: Map<String, *>? = null
    private lateinit var assets: File

    @Before fun requirePublicManaged3BFixture() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("war3bCohort") == "qa59-3b-war-explicit")
        val id = requireNotNull(args.getString("war3bFixtureId"))
        require(id.matches(Regex("b59-war3b-[a-z0-9]{8,32}")))
        assertTrue(BuildConfig.DEBUG); assertEquals(135, BuildConfig.VERSION_CODE)
        assertEquals("Build 59", BuildConfig.VERSION_NAME)
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertEquals(app.applicationInfo.uid, Process.myUid())
        assertTrue(Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertEquals(2, RustInferenceWorkerProtocol.VERSION)
        assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse(ModelDownloadWork.hasWork()); assertNull("Never adopt another owner's worker", privatePid())
        val profile = LocalModelCatalog.highQuality
        assertEquals("high_quality", profile.id); assertEquals(2, profile.files.size)
        val root = File(app.noBackupFilesDir.canonicalFile, "rust-inference-3b-war59-instrumented/$id")
        assertEquals(root.absolutePath, root.canonicalPath); assertTrue(root.isDirectory)
        assertEquals(setOf("fixture.json", "original-assets"), requireNotNull(root.list()).toSet())
        val marker = File(root, "fixture.json")
        assertEquals(marker.absolutePath, marker.canonicalPath); assertTrue(marker.isFile && marker.length() in 1..512)
        val raw = marker.readBytes(); assertTrue(raw.all { it.toInt() in 0..127 })
        val json = JSONObject(raw.toString(Charsets.US_ASCII))
        assertEquals(setOf("schema", "fixtureId", "modelSha256", "projectorSha256"), json.keys().asSequence().toSet())
        assertEquals(1, json.getInt("schema")); assertEquals(id, json.getString("fixtureId"))
        assertEquals(profile.files[0].sha256, json.getString("modelSha256"))
        assertEquals(profile.files[1].sha256, json.getString("projectorSha256"))
        assets = File(root, "original-assets")
        assertEquals(assets.absolutePath, assets.canonicalPath); assertTrue(assets.isDirectory)
        val manifest = app.assets.open("rust-inference/manifest.json").use { it.readBytes() }
        assertEquals("887eb0edb6df5c4e347f7af6307529ca2eb7ce260e7bd43019f6496cd4e599bb", sha(manifest))
        val rows = JSONObject(manifest.toString(Charsets.UTF_8)).getJSONArray("files")
        val expected = LinkedHashSet<String>()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            if (row.getString("profile") != "quality") continue
            val name = row.getString("name")
            assertTrue(name in setOf("LICENSE", "config.json", "processor_config.json")); assertTrue(expected.add(name))
            val file = File(assets, name)
            assertEquals(file.absolutePath, file.canonicalPath); assertTrue(file.isFile)
            assertTrue(row.getInt("bytes") in 1..32768); assertEquals(row.getLong("bytes"), file.length())
            assertEquals(row.getString("sha256"), sha(file.readBytes()))
        }
        assertEquals(setOf("LICENSE", "config.json", "processor_config.json"), expected)
        assertEquals(expected, requireNotNull(assets.list()).toSet())
        originalPreferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
    }

    @After fun joinOwnedCpuAndPreservePreferences(): Unit = runBlocking {
        var failure: Throwable? = null
        try { client?.let { it.cancelActive(); it.closeAndJoin() } } catch (error: Throwable) { failure = error }
        try {
            assertEquals(mainPid, Process.myPid())
            originalPreferences?.let { assertEquals(it, app.getSharedPreferences("circle_custom", 0).all.toMap()) }
        } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw AssertionError("Owned CPU retirement/preservation unconfirmed", it) }
    }

    @Test fun actualInstalled3BRustCpuShortWarFactualCohort(): Unit = runBlocking {
        val profile = LocalModelCatalog.highQuality
        val installed = requireNotNull(LocalModelManager.installedModel(app, profile.id))
        val directory = LocalModelManager.storageDirectory(app, profile).canonicalFile
        val model = File(installed.modelPath).canonicalFile; val projector = File(installed.projectorPath).canonicalFile
        for ((file, pin) in listOf(model, projector).zip(profile.files)) {
            assertEquals(File(directory, pin.name), file); assertTrue(file.isFile); assertEquals(pin.size, file.length())
        }
        val sampler = RustInferenceWorkerSampler(temperature = 0.55f, topK = 20, topP = 0.9f,
            repeatPenalty = 1.08f, presencePenalty = 0f, seed = 5901)
        val request = RustInferenceWorkerRequest(RustInferenceWorkerProfile.QUALITY, model.path, projector.path,
            assets.path, SYSTEM, listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, QUESTION)), 128,
            sampler, false, RustInferenceWorkerBackend.CPU, RustInferenceWorkerCache.DENSE)
        val owned = RustInferenceWorkerClient(app).also { client = it }
        val prepareAt = SystemClock.elapsedRealtime()
        withTimeout(93_000L) { owned.prepare(RustInferenceWorkerModel.from(request), 90_000L, 591359101L) }
        val prepareMs = SystemClock.elapsedRealtime() - prepareAt
        assertTrue(owned.canStart()); val pid = withTimeout(3_000L) {
            var current = privatePid(); while (current == null) { delay(10); current = privatePid() }
            requireNotNull(current)
        }
        assertTrue(pid > 0 && pid != mainPid)
        val began = SystemClock.elapsedRealtime(); val stream = StringBuilder()
        var loaded = RustInferenceLoadedBackend.UNKNOWN; var loadMs = -1L; var generateAt = -1L; var firstAt = -1L; var pieces = 0
        val result = withTimeout(93_000L) {
            owned.generate(request, 90_000L, 591359103L, onObservation = { event ->
                when (event.stage) {
                    RustInferenceWorkerStage.LOAD_START -> Unit
                    RustInferenceWorkerStage.LOAD_END -> { loaded = event.loadedBackend; loadMs = requireNotNull(event.durationMs) }
                    RustInferenceWorkerStage.GENERATE_START -> generateAt = SystemClock.elapsedRealtime() - began
                }
            }) { channel, text ->
                assertEquals(0, channel); assertTrue(text.isNotEmpty()); assertFalse('\uFFFD' in text)
                if (firstAt < 0) firstAt = SystemClock.elapsedRealtime() - began
                stream.append(text); pieces++
            }
        }
        val endMs = SystemClock.elapsedRealtime() - began; val text = result.text.trim()
        val diagnostic = JSONObject().put("schema", 1).put("question", QUESTION).put("systemPrompt", SYSTEM)
            .put("modelId", profile.id).put("nativeProfile", request.profile.id).put("modelSha256", profile.files[0].sha256)
            .put("projectorSha256", profile.files[1].sha256).put("loadedBackend", loaded.name).put("contextTokens", 4096)
            .put("temperature", sampler.temperature.toDouble()).put("topK", sampler.topK).put("topP", sampler.topP.toDouble())
            .put("repeatPenalty", sampler.repeatPenalty.toDouble()).put("presencePenalty", sampler.presencePenalty.toDouble())
            .put("seed", sampler.seed).put("minP", 0.0).put("outputCap", 128).put("thinkingRequested", false)
            .put("prepareMs", prepareMs).put("generateLoadMs", loadMs).put("generateStartMs", generateAt)
            .put("firstDeltaMs", firstAt).put("terminalMs", endMs).put("promptTokens", result.promptTokens)
            .put("outputTokens", result.outputTokens).put("finishReason", result.finishReason)
            .put("rawPrefix", prefix(result.text)).put("rawTail", tail(result.text)).put("streamExact", result.text == stream.toString())
            .put("directWorkerOnly", true).put("localReplyPolicyApplied", false).put("sameBackendComparison", false)
            .put("acceptedAsPass", false)
        instrumentation.sendStatus(2, Bundle().apply { putString("ripple59War3BPublicAnswer", diagnostic.toString()) })
        assertEquals(RustInferenceLoadedBackend.CPU, loaded); assertTrue(pieces > 0)
        assertEquals(result.text, stream.toString()); assertEquals("", result.thinking)
        assertTrue(result.promptTokens in 1..4096 && result.outputTokens in 1..128)
        assertTrue(loadMs >= 0 && generateAt >= 0 && firstAt in generateAt..endMs)
        assertFalse(result.needsReload); assertTrue(owned.canStart())
        assertTrue("Natural completion required", result.finishReason in setOf("stop", "eos", "stop_sequence"))
        assertTrue("Correct known War essentials; public answer=" + JSONObject.quote(prefix(text)), text.length >= 20 &&
            Regex("\\b1812\\b").containsMatchIn(text) && Regex("\\b1815\\b").containsMatchIn(text) &&
            WAR_US.containsMatchIn(text) && WAR_BRITAIN.containsMatchIn(text))
        assertFalse(WAR_INVENTED_THEATERS.containsMatchIn(text)); assertFalse(WAR_INVENTED_DETAILS.containsMatchIn(text))
        assertTrue(text.last() in ".!?"); assertFalse(text.endsWith("...") || text.endsWith('\u2026'))
        assertTrue("One or two plain-text sentences", Regex("[.!?](?=\\s|$)").findAll(text).count() in 1..2 && '\n' !in text)
        assertFalse("No Markdown", "**" in text || "```" in text || text.startsWith('#'))
        assertFalse("No hidden protocol/refusal", "<|" in text || "<think>" in text || "</think>" in text ||
            text.startsWith('{') || text.startsWith('[') || WAR_REFUSAL.containsMatchIn(text))
        owned.closeAndJoin(); assertFalse(owned.reusable()); assertEquals(mainPid, Process.myPid())
        diagnostic.put("acceptedAsPass", true).put("knownFactualOraclePassed", true).put("nativeReleaseJoined", true)
            .put("cpuProcessDeathProven", false).put("requiresHostQaRetirement", true).put("requiresJUnitAndCleanupPass", true)
        instrumentation.sendStatus(2, Bundle().apply { putString("ripple59War3BCohort", diagnostic.toString()) })
    }

    private fun privatePid(): Int? = app.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
        .filter { it.uid == Process.myUid() && it.processName == app.packageName + ":inference" }
        .also { assertTrue(it.size <= 1) }.singleOrNull()?.pid
    private fun prefix(text: String) = text.substring(0, text.offsetByCodePoints(0, minOf(300, text.codePointCount(0, text.length))))
    private fun tail(text: String) = text.substring(text.offsetByCodePoints(text.length, -minOf(300, text.codePointCount(0, text.length))))
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private companion object {
        const val QUESTION = "Tell me about the war of 1812."
        const val SYSTEM = "Answer the user's question in one or two complete plain-text sentences. Be factual and concise. Do not use headings, lists, or Markdown."
        val WAR_US = Regex("""(?<![A-Za-z])(?:(?i:United States(?: of America)?)|U[.]?S[.]?(?:A[.]?)?)(?![A-Za-z])""")
        val WAR_BRITAIN = Regex("""\b(?:Britain|British)\b""", RegexOption.IGNORE_CASE)
        val WAR_INVENTED_THEATERS = Regex("""\b(?:battles|(?:military\s+)?campaigns)\s+(?:across|in)\s+North\s+America,\s*Europe,\s*and\s+(?:parts\s+of\s+)?Asia\b""", RegexOption.IGNORE_CASE)
        val WAR_INVENTED_DETAILS = Regex("""\b(?:October\s+10(?:,|\s)+\s*1812|USS\s+Pennsylvania|Battle\s+of\s+(?:the\s+)?Chesapeake\s+Bay)\b""", RegexOption.IGNORE_CASE)
        val WAR_REFUSAL = Regex("""\b(?:I\s+(?:cannot|can.t|am unable|do not know)|unable to (?:answer|provide)|let me (?:search|look)|I (?:need to|will) (?:search|look)|search results? (?:were|are) irrelevant)\b""", RegexOption.IGNORE_CASE)
    }
}
