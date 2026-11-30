package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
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

/** Public, host-verified managed pack only. No original app, saved chat or preference writes. */
@RunWith(AndroidJUnit4::class)
class QwenTextRuntimeBuild59InstrumentedTest {
    @Test fun optionalManualQwenLoadsInWorkerAndStreamsThroughAppRuntime() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit isolated QA59 public Qwen opt-in required",
            args.getString("b59QwenTextFixture") == "qa59-explicit")
        val fixtureId = requireNotNull(args.getString("b59QwenTextFixtureId"))
        require(fixtureId.matches(Regex("b59-[a-z0-9]{8,32}")))
        val app = instrumentation.targetContext
        assertTrue(BuildConfig.DEBUG)
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertTrue(Build.HARDWARE !in setOf("ranchu", "goldfish") && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertEquals(2, RustInferenceWorkerProtocol.VERSION)
        assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse(ModelDownloadWork.hasWork())
        assertEquals(RustInferenceWorkerBackend.CPU, LocalInferencePreferences.backend(app))
        assertEquals(RustInferenceWorkerCache.DENSE, LocalInferencePreferences.cache(app))
        val preferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
        assertFalse("Never clear a saved Stop", preferences["local_ai_stopped"] == true)
        val manager = app.getSystemService(ActivityManager::class.java)
        assertFalse("A separate existing QA inference owner must not be interrupted", manager.runningAppProcesses.orEmpty().any {
            it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
        })
        val root = app.noBackupFilesDir.canonicalFile
        val ticket = File(root, "qwen-text-$fixtureId.owner")
        assertEquals(ticket.absolutePath, ticket.canonicalPath)
        assertTrue(ticket.isFile && ticket.length() == fixtureId.length + 1L)
        assertEquals(fixtureId + "\n", ticket.readText(Charsets.US_ASCII))
        val profile = LocalModelCatalog.qwen35Text
        assertTrue(profile.optionalLarge && !profile.automaticEligible && !profile.supportsImages)
        assertEquals(1, profile.files.size)
        val directory = File(root, "local-vision/${profile.directoryName}")
        assertEquals(directory.absolutePath, directory.canonicalPath)
        assertEquals(setOf(profile.files.single().name, "installed.txt"), directory.listFiles()!!.map { it.name }.toSet())
        val model = File(directory, profile.files.single().name)
        assertEquals(model.absolutePath, model.canonicalPath)
        assertEquals(directory, model.canonicalFile.parentFile)
        val pin = profile.files.single()
        assertEquals(pin.size, model.length())
        assertEquals("Exact public pinned GGUF, never a private import", pin.sha256, sha256(model))
        val marker = File(directory, "installed.txt")
        assertEquals(marker.absolutePath, marker.canonicalPath)
        assertTrue(marker.length() in 1..4096)
        val expectedMarker = profile.revision + "\n" + "${pin.name}:${pin.size}:${pin.sha256}"
        assertEquals(expectedMarker, marker.readText(Charsets.UTF_8))
        // Resolve the actual manual admission path with a read-only view of three
        // selection keys. This does not silently change the user's chosen model.
        val selected = ManualQwenContext(app, profile.id)
        assertFalse(LocalModelManager.automatic(selected))
        assertFalse(LocalFusion.enabled(selected))
        assertEquals(profile.id, LocalModelManager.selectedProfile(selected).id)
        val resolved = requireNotNull(LocalModelManager.resolveForTask(selected, LocalModelTask.CHAT))
        assertEquals(profile.id, resolved.profile.id)
        assertFalse(resolved.fusion)
        assertEquals(model.canonicalPath, File(resolved.files.modelPath).canonicalPath)
        assertEquals("", resolved.files.projectorPath)
        val metadata = RustInferenceModelAssets.resolve(app, model.canonicalPath, "")
        assertEquals(RustInferenceWorkerProfile.QWEN35_TEXT, metadata.profile)
        assertEquals(directory.canonicalPath, metadata.originalAssets)
        val mainPid = Process.myPid()
        var workerJoined = false
        var runtimeJoined = false
        var bodyPassed = false
        var workerPid = 0
        var runtimePid = 0
        val rows = JSONArray()
        val client = RustInferenceWorkerClient(app)
        var primary: Throwable? = null
        try {
            val stream = StringBuilder()
            val observations = ArrayList<RustInferenceWorkerObservation>()
            var firstMs: Long? = null
            var invalid = false
            val started = SystemClock.elapsedRealtime()
            val request = RustInferenceWorkerRequest(metadata.profile, model.canonicalPath, "", metadata.originalAssets,
                SYSTEM, listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, QUESTION)), 32,
                RustInferenceWorkerSampler(seed = 5901), enableThinking = false,
                backend = RustInferenceWorkerBackend.CPU, cache = RustInferenceWorkerCache.DENSE)
            val result = withTimeout(93_000) {
                client.generate(request, 90_000, 59010001L, onObservation = { observations += it }) { channel, delta ->
                    if (channel != 0 || invalidUnicode(delta) || delta.isEmpty()) invalid = true
                    if (channel == 0) {
                        if (firstMs == null) firstMs = SystemClock.elapsedRealtime() - started
                        stream.append(delta)
                    }
                }
            }
            assertFalse(invalid)
            assertEquals(result.text, stream.toString())
            assertTrue(result.thinking.isEmpty() && !result.needsReload && client.canStart())
            assertTrue(result.promptTokens in 1..4096 && result.outputTokens in 1..32)
            assertEquals(listOf(RustInferenceWorkerStage.LOAD_START, RustInferenceWorkerStage.LOAD_END,
                RustInferenceWorkerStage.GENERATE_START), observations.map { it.stage })
            assertEquals(RustInferenceLoadedBackend.CPU, observations[1].loadedBackend)
            assertAnswer(result.text)
            workerPid = childPid(app, manager, mainPid)
            rows.put(JSONObject().put("path", "worker").put("promptTokens", result.promptTokens)
                .put("outputTokens", result.outputTokens).put("firstAnswerDeltaMs", requireNotNull(firstMs))
                .put("wholeMs", SystemClock.elapsedRealtime() - started).put("nativeLoadCallMs", observations[1].durationMs)
                .put("temperature", 0.55).put("seed", 5901).put("maxOutputTokens", 32)
                .put("answerSha256", sha256(result.text.toByteArray(Charsets.UTF_8))))
            withTimeout(10_000) { client.closeAndJoin() }; workerJoined = true
            LocalVisionRuntime.initialize(app)
            assertFalse(LocalVisionRuntime.paused.value)
            val runtimeStream = StringBuilder()
            var runtimeFirst: Long? = null
            var runtimeInvalid = false
            val runtimeStart = SystemClock.elapsedRealtime()
            val answer = withTimeout(90_000) {
                LocalVisionRuntime.generate(model.canonicalPath, "", SYSTEM,
                    listOf(LocalVisionMessage("user", QUESTION)), maxOutputTokens = 32) { delta ->
                    if (delta.isEmpty() || invalidUnicode(delta)) runtimeInvalid = true
                    if (runtimeFirst == null) runtimeFirst = SystemClock.elapsedRealtime() - runtimeStart
                    runtimeStream.append(delta)
                }
            }
            assertFalse(runtimeInvalid)
            assertEquals(answer, runtimeStream.toString())
            assertAnswer(answer)
            runtimePid = childPid(app, manager, mainPid)
            rows.put(JSONObject().put("path", "app_runtime").put("firstAnswerDeltaMs", requireNotNull(runtimeFirst))
                .put("wholeMs", SystemClock.elapsedRealtime() - runtimeStart).put("maxOutputTokens", 32)
                .put("sampler", "runtime_default_no_seed").put("answerSha256", sha256(answer.toByteArray(Charsets.UTF_8))))
            bodyPassed = true
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            withContext(NonCancellable) {
                var cleanup: Throwable? = null
                try { if (!workerJoined) { withTimeout(10_000) { client.closeAndJoin() }; workerJoined = true } }
                catch (failure: Throwable) { cleanup = failure }
                try { withTimeout(10_000) { LocalVisionRuntime.withModelReleased(model.canonicalPath, "") { runtimeJoined = true } } }
                catch (failure: Throwable) { val previous = cleanup; if (previous == null) cleanup = failure else previous.addSuppressed(failure) }
                try {
                    assertEquals(mainPid, Process.myPid())
                    assertEquals(preferences, app.getSharedPreferences("circle_custom", 0).all.toMap())
                    assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
                    assertEquals(expectedMarker, marker.readText(Charsets.UTF_8))
                    assertEquals(pin.size, model.length())
                    assertEquals(fixtureId + "\n", ticket.readText(Charsets.US_ASCII))
                } catch (failure: Throwable) { val previous = cleanup; if (previous == null) cleanup = failure else previous.addSuppressed(failure) }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("ripple59QwenText", JSONObject().put("case", "optional_manual_qwen_text")
                        .put("publicModelSha256", pin.sha256).put("questionSha256", sha256(QUESTION.toByteArray(Charsets.UTF_8)))
                        .put("systemSha256", sha256(SYSTEM.toByteArray(Charsets.UTF_8))).put("wireVersion", 2)
                        .put("backend", "cpu").put("cache", "dense").put("mainPid", mainPid)
                        .put("workerPid", workerPid).put("runtimePid", runtimePid).put("rows", rows)
                        .put("bodyPassed", bodyPassed).put("workerJoined", workerJoined).put("runtimeJoined", runtimeJoined)
                        .put("managedModelRetained", true).put("requiresJUnitAndHostCleanupPass", true).toString())
                })
                cleanup?.let { failure -> val original = primary; if (original != null) original.addSuppressed(failure) else throw failure }
            }
        }
    }

    private class ManualQwenContext(base: Context, id: String) : ContextWrapper(base) {
        private val selected = object : SharedPreferences by base.getSharedPreferences("circle_custom", 0) {
            override fun getString(key: String?, defValue: String?) = if (key == "local_ai_model_profile") id else base.getSharedPreferences("circle_custom", 0).getString(key, defValue)
            override fun getBoolean(key: String?, defValue: Boolean) = when (key) {
                "local_ai_automatic_model", "local_ai_fusion" -> false
                "show_optional_local_models" -> true
                else -> base.getSharedPreferences("circle_custom", 0).getBoolean(key, defValue)
            }
            override fun edit(): SharedPreferences.Editor = error("Manual admission projection is read only")
        }
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = if (name == "circle_custom") selected else super.getSharedPreferences(name, mode)
    }
    private fun childPid(app: Context, manager: ActivityManager, mainPid: Int): Int {
        val process = manager.runningAppProcesses.orEmpty().single { it.uid == Process.myUid() && it.processName == app.packageName + ":inference" }
        assertTrue(process.pid > 0 && process.pid != mainPid)
        return process.pid
    }
    private fun assertAnswer(text: String) {
        assertTrue("A complete eating instruction, never a one-word model label", text.length >= 20 && EATING.containsMatchIn(text))
        assertFalse("No model protocol or hidden reasoning in the answer", "<|" in text || "<think>" in text || "</think>" in text)
        assertFalse(invalidUnicode(text))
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
    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private companion object {
        const val QUESTION = "How do you eat an apple?"
        const val SYSTEM = "You are a helpful assistant. Answer the user in one short, complete sentence."
        val EATING = Regex("\\b(wash|washed|washing|bite|bites|biting|slice|slices|slicing|eat|eaten|eating|chew|chewing)\\b", RegexOption.IGNORE_CASE)
    }
}
