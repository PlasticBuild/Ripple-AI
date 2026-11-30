package com.plasticbuild.ripple

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/** One opted-in public fixture through the real app runtime, image decoder and private worker. */
@RunWith(AndroidJUnit4::class)
class LocalVisionOrchestrationInstrumentedTest {
    @Test fun publicFastTextImageTextStreamsThroughRuntimeAndJoins() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit root-owned synthetic orchestration fixture required",
            arguments.getString("localVisionOrchestrationFixture") == "synthetic")
        val app = instrumentation.targetContext
        val fixtureId = requireNotNull(arguments.getString("localVisionOrchestrationFixtureId"))
        require(fixtureId.matches(Regex("b57-[a-z0-9]{8,32}")))
        assertTrue("Ordinary debug QA only; no release admission change", BuildConfig.DEBUG)
        val emulator = Build.HARDWARE in setOf("ranchu", "goldfish") &&
            "x86_64" in Build.SUPPORTED_ABIS && app.packageName == "com.plasticbuild.ripple" &&
            instrumentation.context.packageName == "com.plasticbuild.ripple.test"
        val phoneQa = Build.HARDWARE !in setOf("ranchu", "goldfish") &&
            "arm64-v8a" in Build.SUPPORTED_ABIS && app.packageName == "com.plasticbuild.ripple.qa57" &&
            instrumentation.context.packageName == "com.plasticbuild.ripple.qa57.test" &&
            arguments.getString("rustWorkerPhoneFixture") == "qa57-explicit"
        assertTrue("Only the leased synthetic AVD or explicitly opted-in isolated QA57 phone", emulator || phoneQa)
        assertNull("Host must establish offline state; this test never changes radios",
            app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse("Do not interrupt model transfers", ModelDownloadWork.hasWork())
        assertEquals(RustInferenceWorkerBackend.CPU, LocalInferencePreferences.backend(app))
        assertEquals(RustInferenceWorkerCache.DENSE, LocalInferencePreferences.cache(app))
        val preferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
        assertFalse("Do not clear a saved Stop preference", preferences["local_ai_stopped"] == true)
        val mainPid = Process.myPid()
        val profile = LocalModelCatalog.balanced // Catalog Fast, wire profile id balanced.
        // Android may expose /data/user/0 as an alias of /data/data. Canonicalize
        // only the legitimate app root, then retain strict checks on every descendant.
        val noBackupRoot = app.noBackupFilesDir.canonicalFile
        val relativeModelDirectory = LocalModelManager.storageDirectory(app, profile).relativeTo(app.noBackupFilesDir)
        val directory = File(noBackupRoot, relativeModelDirectory.path)
        assertEquals("Canonical owned fixture directory", directory.absolutePath, directory.canonicalPath)
        val owner = File(directory, OWNER_FILE)
        assertEquals(owner.absolutePath, owner.canonicalPath)
        assertTrue("Only a bounded regular owner ticket is read", owner.isFile && owner.length() == fixtureId.length + 1L)
        assertEquals("Fresh host-owned fixture ticket", fixtureId + "\n", owner.readText(Charsets.UTF_8))
        assertEquals("No installed marker or unrelated files in this fresh fixture",
            (profile.files.map { it.name } + OWNER_FILE).toSet(), directory.listFiles()!!.map { it.name }.toSet())
        val model = File(directory, profile.files[0].name)
        val projector = File(directory, profile.files[1].name)
        for ((file, expected) in listOf(model, projector).zip(profile.files)) {
            assertEquals(file.absolutePath, file.canonicalPath)
            assertEquals(directory.canonicalFile, file.canonicalFile.parentFile)
            assertEquals("Pinned public fixture length", expected.size, file.length())
            assertEquals("Pinned public fixture bytes", expected.sha256, sha256(file))
        }
        val metadata = File(noBackupRoot, "rust-inference/$MANIFEST_SHA/fast")
        assertEquals(metadata.absolutePath, metadata.canonicalPath)
        assertFalse("Metadata must be absent before this owned fixture; never replace existing data", metadata.exists())
        LocalVisionRuntime.initialize(app)
        assertFalse("Initialization must not revive a stopped engine", LocalVisionRuntime.paused.value)
        val encoded = syntheticRedBluePng()
        val retainedImage = encoded.copyOf()
        val started = SystemClock.elapsedRealtime()
        var bodyPassed = false
        var joined = false
        var primary: Throwable? = null
        val streamPieces = ArrayList<Int>()
        var childPid = 0
        try {
            suspend fun generate(prompt: String, images: List<ByteArray> = emptyList()): String {
                val streamed = StringBuilder()
                var pieces = 0
                var invalid = false
                val answer = withTimeout(90_000) {
                    LocalVisionRuntime.generate(model.canonicalPath, projector.canonicalPath,
                        "Follow the user request and answer briefly.",
                        listOf(LocalVisionMessage("user", prompt, images)), maxOutputTokens = 16) { delta ->
                        if (delta.isEmpty() || '\uFFFD' in delta || hasUnpairedSurrogate(delta)) invalid = true
                        streamed.append(delta)
                        pieces++
                    }
                }
                assertTrue("Actual streamed output required", pieces > 0)
                assertFalse("Every delta must contain complete valid UTF-8 text", invalid)
                assertEquals("Stream must equal the final runtime answer", answer, streamed.toString())
                assertTrue(answer.isNotBlank())
                assertFalse("No role delimiters in the final answer", "<|" in answer)
                assertFalse(hasUnpairedSurrogate(answer))
                streamPieces += pieces
                val process = app.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().singleOrNull {
                    it.uid == Process.myUid() && it.processName == app.packageName + ":inference"
                }
                assertNotNull("Actual app-owned inference process required", process)
                childPid = requireNotNull(process).pid
                assertTrue(childPid > 0 && childPid != mainPid)
                return answer
            }
            val before = generate("Reply with exactly the word READY.")
            assertTrue("Text before image must obey the independent semantic oracle", READY.matches(before))
            val vision = generate("Name the two main colors in this image. Answer only with their English names.", listOf(encoded))
            assertTrue("Synthetic photo must be used: both red and blue required",
                RED.containsMatchIn(vision) && BLUE.containsMatchIn(vision))
            val after = generate("Reply with exactly the word READY.")
            assertTrue("Text after image must obey the independent semantic oracle", READY.matches(after))
            assertArrayEquals("Runtime must not modify the caller's encoded image", retainedImage, encoded)
            bodyPassed = true
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            withContext(NonCancellable) {
                var cleanupFailure: Throwable? = null
                try {
                    withTimeout(10_000) {
                        LocalVisionRuntime.withModelReleased(model.canonicalPath, projector.canonicalPath) { joined = true }
                    }
                } catch (failure: Throwable) { cleanupFailure = failure }
                try {
                    assertEquals("Main process survives joined retirement", mainPid, Process.myPid())
                    assertEquals("No preference changes", preferences, app.getSharedPreferences("circle_custom", 0).all.toMap())
                    assertNull("Offline state remains required", app.getSystemService(ConnectivityManager::class.java).activeNetwork)
                } catch (failure: Throwable) {
                    val previous = cleanupFailure
                    if (previous == null) cleanupFailure = failure else previous.addSuppressed(failure)
                }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("ripple57Orchestration", JSONObject().put("case", "public_fast_text_image_text")
                        .put("syntheticOnly", true).put("mainPid", mainPid).put("workerPid", childPid)
                        .put("bodyPassed", bodyPassed).put("joinedRetirement", joined)
                        .put("streamPieces", org.json.JSONArray(streamPieces))
                        .put("backend", "cpu").put("cache", "dense")
                        .put("elapsedMs", SystemClock.elapsedRealtime() - started)
                        .put("requiresJUnitAndOwnedCleanupPass", true).toString())
                })
                encoded.fill(0); retainedImage.fill(0)
                cleanupFailure?.let { failure ->
                    val original = primary
                    if (original != null) original.addSuppressed(failure)
                    else throw AssertionError("Joined runtime retirement/fixture state not confirmed", failure)
                }
            }
        }
    }

    private fun syntheticRedBluePng(): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.RED)
            canvas.clipRect(32, 0, 64, 64)
            canvas.drawColor(Color.BLUE)
            return ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
    }

    private fun hasUnpairedSurrogate(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val ch = text[index++]
            if (Character.isHighSurrogate(ch)) {
                if (index == text.length || !Character.isLowSurrogate(text[index++])) return true
            } else if (Character.isLowSurrogate(ch)) return true
        }
        return false
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private companion object {
        const val OWNER_FILE = "qa57-orchestration-owner.txt"
        const val MANIFEST_SHA = "887eb0edb6df5c4e347f7af6307529ca2eb7ce260e7bd43019f6496cd4e599bb"
        val READY = Regex("^\\s*READY[.!]?\\s*$", RegexOption.IGNORE_CASE)
        val RED = Regex("\\bred\\b", RegexOption.IGNORE_CASE)
        val BLUE = Regex("\\bblue\\b", RegexOption.IGNORE_CASE)
    }
}
