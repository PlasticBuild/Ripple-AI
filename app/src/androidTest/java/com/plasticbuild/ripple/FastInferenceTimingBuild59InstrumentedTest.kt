package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic attribution only. No original application, saved chat, setting or model is read. */
@RunWith(AndroidJUnit4::class)
class FastInferenceTimingBuild59InstrumentedTest {
    @Test fun publicFastCpuMinimalAndDefaultPromptCohorts() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit isolated physical QA59 timing opt-in is required",
            arguments.getString("b59FastTimingFixture") == "qa59-explicit")
        val app = instrumentation.targetContext
        val fixtureId = requireNotNull(arguments.getString("b59FastTimingFixtureId"))
        require(fixtureId.matches(Regex("b59-[a-z0-9]{8,32}")))
        assertTrue("Ordinary debug QA only", BuildConfig.DEBUG)
        assertEquals("Never instrument the original application", "com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertTrue("Explicit physical ARM64 device required",
            Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertEquals(2, RustInferenceWorkerProtocol.VERSION)
        assertNull("Host establishes and preserves offline state; test never changes radios",
            app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse("Do not overlap transfers", ModelDownloadWork.hasWork())
        val manager = app.getSystemService(ActivityManager::class.java)
        assertFalse("Start without an existing QA inference owner", manager.runningAppProcesses.orEmpty().any {
            it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
        })
        val preferences = app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).all.toMap()
        val root = File(app.noBackupFilesDir.canonicalFile, "fast-timing-$fixtureId")
        assertEquals(root.absolutePath, root.canonicalPath)
        assertFalse("Fresh owned fixture only", root.exists())
        assertTrue(StatFs(app.noBackupFilesDir.absolutePath).availableBytes > LocalModelCatalog.balanced.totalBytes + 64L * 1024 * 1024)
        assertTrue(root.mkdir())
        val client = RustInferenceWorkerClient(app)
        val rows = JSONArray()
        var joined = false
        var cleaned = false
        var bodyPassed = false
        var primary: Throwable? = null
        val mainPid = Process.myPid()
        try {
            val ticket = shellBytes("$PUBLIC_ROOT/owner.txt", 64)
            assertEquals("Explicit public-fixture owner", fixtureId + "\n", ticket.toString(Charsets.US_ASCII))
            File(root, "owner.txt").writeBytes(ticket)
            val profile = LocalModelCatalog.balanced // Catalog Fast; historic saved profile id balanced.
            for (pin in profile.files) {
                require(pin.name.matches(Regex("[A-Za-z0-9_.-]+")))
                val destination = File(root, pin.name)
                importPublicFile("$PUBLIC_ROOT/${pin.name}", destination, pin.size, pin.sha256)
            }
            val metadata = File(root, "metadata")
            assertTrue(metadata.mkdir())
            val manifestBytes = app.assets.open("rust-inference/manifest.json").use { it.readBytes() }
            assertEquals(MANIFEST_SHA, sha256(manifestBytes))
            val manifest = JSONObject(manifestBytes.toString(Charsets.UTF_8)).getJSONArray("files")
            val names = HashSet<String>()
            for (index in 0 until manifest.length()) {
                val pin = manifest.getJSONObject(index)
                if (pin.getString("profile") != "fast") continue
                val name = pin.getString("name")
                assertTrue(name in METADATA && names.add(name))
                val bytes = app.assets.open("rust-inference/fast/$name").use { it.readBytes() }
                assertEquals(pin.getInt("bytes"), bytes.size)
                assertEquals(pin.getString("sha256"), sha256(bytes))
                File(metadata, name).writeBytes(bytes)
            }
            assertEquals(METADATA, names)
            assertInventory(root, profile.files.map { it.name }.toSet())
            // Read-only all-default preference projection: normal assembly without QA/user overrides,
            // workspace memories, histories, helper instructions or hidden saved content.
            val defaults = DefaultPromptContext(app)
            val normal = AssistantPromptSettings.conversation(defaults, ChatProvider.LOCAL,
                homeChat = true, assistantMode = false, latestQuestion = QUESTION) + "\n\n" + LocalReplyPolicy(300).instructions()
            val minimal = "Answer the user accurately and briefly."
            assertTrue("Production/default assembly must actually add context", normal.length > minimal.length)
            AssistantPromptSettings.requireLocalBudget(normal)
            val request = RustInferenceWorkerRequest(RustInferenceWorkerProfile.FAST,
                File(root, profile.files[0].name).canonicalPath, File(root, profile.files[1].name).canonicalPath,
                metadata.canonicalPath, minimal,
                listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, QUESTION)),
                maxOutputTokens = 32, sampler = RustInferenceWorkerSampler(temperature = 0f, seed = 580158),
                enableThinking = false, backend = RustInferenceWorkerBackend.CPU, cache = RustInferenceWorkerCache.DENSE)
            var workerPid: Int? = null
            suspend fun sample(label: String, system: String, outputLimit: Int, firstProcessRequest: Boolean) {
                val started = SystemClock.elapsedRealtime()
                var firstAnswerMs: Long? = null
                var lastAnswerMs: Long? = null
                val stream = StringBuilder()
                var pieces = 0
                var invalid = false
                val stages = ArrayList<Pair<RustInferenceWorkerObservation, Long>>()
                val result = withTimeout(REQUEST_MS + 3_000) {
                    client.generate(request.copy(system = system, maxOutputTokens = outputLimit), REQUEST_MS,
                        owners.incrementAndGet(), onObservation = { observation ->
                            stages += observation to (SystemClock.elapsedRealtime() - started)
                        }) { channel, text ->
                        if (channel != 0 || text.isEmpty() || invalidUnicode(text)) invalid = true
                        if (channel == 0) {
                            val now = SystemClock.elapsedRealtime() - started
                            if (firstAnswerMs == null) firstAnswerMs = now
                            lastAnswerMs = now; stream.append(text); pieces++
                        }
                    }
                }
                val elapsed = SystemClock.elapsedRealtime() - started
                assertFalse("Every actual answer delta is complete Unicode; native reasoning is disabled", invalid)
                assertTrue(pieces > 0 && result.text.isNotBlank())
                assertEquals(stream.toString(), result.text)
                assertTrue(result.thinking.isEmpty())
                assertTrue(result.promptTokens in 1..4096 && result.outputTokens in 1..outputLimit)
                assertFalse(result.needsReload)
                assertTrue(client.canStart())
                assertEquals("Exactly the opted-in ordered load/generate observations", listOf(
                    RustInferenceWorkerStage.LOAD_START, RustInferenceWorkerStage.LOAD_END,
                    RustInferenceWorkerStage.GENERATE_START), stages.map { it.first.stage })
                val loaded = stages[1].first
                assertEquals(RustInferenceLoadedBackend.CPU, loaded.loadedBackend)
                val generateStart = stages[2].second
                assertTrue(stages.map { it.second }.zipWithNext().all { (a, b) -> a <= b })
                assertTrue(requireNotNull(firstAnswerMs) in generateStart..elapsed)
                val process = manager.runningAppProcesses.orEmpty().single { it.uid == Process.myUid() &&
                    it.processName == app.packageName + ":inference" }
                assertTrue(process.pid > 0 && process.pid != mainPid)
                workerPid?.let { assertEquals("Same joined/reusable worker across cohorts", it, process.pid) }
                workerPid = process.pid
                rows.put(JSONObject().put("label", label).put("firstProcessRequest", firstProcessRequest)
                    .put("systemUtf8Bytes", system.toByteArray(Charsets.UTF_8).size)
                    .put("systemSha256", sha256(system.toByteArray(Charsets.UTF_8)))
                    .put("maxOutputTokens", outputLimit).put("promptTokens", result.promptTokens)
                    .put("outputTokens", result.outputTokens).put("loadStartMs", stages[0].second)
                    .put("loadEndMs", stages[1].second).put("nativeLoadCallMs", loaded.durationMs)
                    .put("generateStartMs", generateStart).put("firstAnswerDeltaMs", firstAnswerMs)
                    .put("afterGenerateToFirstAnswerMs", requireNotNull(firstAnswerMs) - generateStart)
                    .put("answerDeltaSpanMs", requireNotNull(lastAnswerMs) - requireNotNull(firstAnswerMs))
                    .put("wholeRequestMs", elapsed).put("streamPieces", pieces)
                    .put("loadedBackend", loaded.loadedBackend.name).put("workerPid", process.pid)
                    .put("joinedReusable", true))
            }
            sample("minimal32_first", minimal, 32, true)
            sample("normal32_warm_a", normal, 32, false)
            sample("minimal32_warm", minimal, 32, false)
            sample("normal32_warm_b", normal, 32, false)
            sample("normal256_warm", normal, 256, false)
            assertEquals(rows.getJSONObject(0).getInt("promptTokens"), rows.getJSONObject(2).getInt("promptTokens"))
            assertEquals(rows.getJSONObject(1).getInt("promptTokens"), rows.getJSONObject(3).getInt("promptTokens"))
            assertEquals(rows.getJSONObject(1).getInt("promptTokens"), rows.getJSONObject(4).getInt("promptTokens"))
            assertTrue("Actual tokenizer must see the additional normal system context",
                rows.getJSONObject(1).getInt("promptTokens") > rows.getJSONObject(0).getInt("promptTokens"))
            assertEquals("Retained B58 minimal tokenizer cohort", 34, rows.getJSONObject(0).getInt("promptTokens"))
            assertEquals("Retained B58 production/default tokenizer cohort", 305, rows.getJSONObject(1).getInt("promptTokens"))
            bodyPassed = true
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            withContext(NonCancellable) {
                var cleanupFailure: Throwable? = null
                try { withTimeout(10_000) { client.closeAndJoin() }; joined = true }
                catch (failure: Throwable) { cleanupFailure = failure }
                try {
                    assertEquals(mainPid, Process.myPid())
                    assertEquals("No QA preference edits", preferences, app.getSharedPreferences("circle_custom", 0).all.toMap())
                    assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
                    if (joined && bodyPassed) { removeOwnedFixture(root); cleaned = true }
                    // Failed/partial imports are deliberately preserved for exact host-owned diagnosis.
                } catch (failure: Throwable) {
                    val previous = cleanupFailure
                    if (previous == null) cleanupFailure = failure else previous.addSuppressed(failure)
                }
                instrumentation.sendStatus(2, Bundle().apply { putString("ripple59FastTiming", JSONObject()
                    .put("syntheticOnly", true).put("bodyPassed", bodyPassed).put("joinedRetirement", joined)
                    .put("ownedFixtureRemoved", cleaned).put("backend", "cpu").put("cache", "dense")
                    .put("profile", "fast").put("samplerTemperature", 0).put("seed", 580158)
                    .put("nativeThinking", false).put("cohorts", rows)
                    .put("requiresJUnitAndHostStatePass", true)
                    .put("timingScope", "load call and answer stream; not pure tokenizer, prefill or decode")
                    .toString()) })
                cleanupFailure?.let { failure ->
                    val original = primary
                    if (original != null) original.addSuppressed(failure)
                    else throw AssertionError("Joined retirement or exact fixture state unconfirmed", failure)
                }
            }
        }
    }

    private fun importPublicFile(source: String, destination: File, expectedBytes: Long, expectedSha: String) {
        assertEquals(destination.absolutePath, destination.canonicalPath)
        assertFalse(destination.exists())
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat $source")).use { input ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val size = input.read(buffer); if (size < 0) break
                    count += size; check(count <= expectedBytes)
                    digest.update(buffer, 0, size); output.write(buffer, 0, size)
                }
            }
        }
        assertEquals(expectedBytes, count); assertEquals(expectedBytes, destination.length())
        assertEquals(expectedSha, digest.digest().hex())
    }

    private fun shellBytes(source: String, maxBytes: Int): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cat $source")).use { input ->
            val bounded = ByteArray(maxBytes + 1)
            var used = 0
            while (used < bounded.size) {
                val count = input.read(bounded, used, bounded.size - used)
                if (count < 0) break
                used += count
            }
            require(used <= maxBytes)
            bounded.copyOf(used)
        }

    private fun assertInventory(root: File, models: Set<String>) {
        assertEquals(models + setOf("metadata", "owner.txt"), root.listFiles()!!.map { it.name }.toSet())
        assertEquals(METADATA, File(root, "metadata").listFiles()!!.map { it.name }.toSet())
        (root.listFiles()!!.toList() + File(root, "metadata").listFiles()!!.toList()).forEach {
            assertEquals("No child alias/symlink", it.absolutePath, it.canonicalPath)
        }
    }

    private fun removeOwnedFixture(root: File) {
        assertInventory(root, LocalModelCatalog.balanced.files.map { it.name }.toSet())
        File(root, "metadata").listFiles()!!.forEach { assertTrue(it.isFile && it.delete()) }
        assertTrue(File(root, "metadata").delete())
        root.listFiles()!!.forEach { assertTrue(it.isFile && it.delete()) }
        assertTrue(root.delete())
    }

    private class DefaultPromptContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = EmptyPreferences
    }

    private object EmptyPreferences : SharedPreferences {
        override fun getAll(): Map<String, *> = emptyMap<String, Any>()
        override fun contains(key: String?) = false
        override fun getString(key: String?, defValue: String?) = defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = defValue
        override fun getLong(key: String?, defValue: Long) = defValue
        override fun getFloat(key: String?, defValue: Float) = defValue
        override fun getBoolean(key: String?, defValue: Boolean) = defValue
        override fun edit(): SharedPreferences.Editor = error("Timing prompt projection is read only")
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private fun invalidUnicode(text: String): Boolean {
        if ('\uFFFD' in text) return true
        var i = 0
        while (i < text.length) {
            val ch = text[i++]
            if (Character.isHighSurrogate(ch)) {
                if (i == text.length || !Character.isLowSurrogate(text[i++])) return true
            } else if (Character.isLowSurrogate(ch)) return true
        }
        return false
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).hex()

    private companion object {
        const val PUBLIC_ROOT = "/data/local/tmp/ripple-build59-fast-fixture"
        const val MANIFEST_SHA = "887eb0edb6df5c4e347f7af6307529ca2eb7ce260e7bd43019f6496cd4e599bb"
        const val REQUEST_MS = 90_000L
        const val QUESTION = "What is an apple? Answer in one short, complete sentence."
        val METADATA = setOf("LICENSE", "config.json", "processor_config.json")
        val owners = AtomicLong(580158000L)
    }
}
