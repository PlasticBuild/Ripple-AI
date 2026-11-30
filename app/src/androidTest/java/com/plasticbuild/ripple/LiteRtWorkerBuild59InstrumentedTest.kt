package com.plasticbuild.ripple

import android.app.Application
import android.app.ActivityManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real private worker IPC, never the original app. Host stages the pinned model; no download here. */
@RunWith(AndroidJUnit4::class)
class LiteRtWorkerBuild59InstrumentedTest {
    @Test fun productionNpuWorkerStreamsReplaysBoundsCancelsAndDies() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("b59LiteRtWorker") == "qa59-explicit")
        val app = instrumentation.targetContext.applicationContext
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(135, BuildConfig.VERSION_CODE)
        assertEquals(app.packageName, Application.getProcessName())
        assertTrue("arm64-v8a" in Build.SUPPORTED_ABIS && Build.HARDWARE !in setOf("ranchu", "goldfish"))
        val original = app.getSharedPreferences("circle_custom", 0).all.toMap()
        assertFalse(ModelDownloadWork.hasWork())
        val cpuFiles = withContext(Dispatchers.IO) {
            requireNotNull(LocalModelManager.installedModel(app, LocalModelCatalog.balanced.id)) {
                "Root must stage the verified managed Fast model and projector before NPU work"
            }
        }
        val cpuMetadata = withContext(Dispatchers.IO) {
            RustInferenceModelAssets.resolve(app, cpuFiles.modelPath, cpuFiles.projectorPath)
        }
        assertEquals(RustInferenceWorkerProfile.FAST, cpuMetadata.profile)
        val cpuFileStamps = listOf(File(cpuFiles.modelPath), File(cpuFiles.projectorPath))
            .map { Triple(it, it.length(), it.lastModified()) }
        val model = File(app.noBackupFilesDir, "local-vision/${LiteRtNpuPolicy.DIRECTORY}/${LiteRtNpuPolicy.FILE}")
        assertTrue("Root must stage the exact managed model", model.isFile && model.length() == LiteRtNpuPolicy.BYTES)
        val modelStamp = model.lastModified()
        val report = JSONObject().put("syntheticOnly", true).put("bodyPassed", false).put("turns", JSONArray())
        val turns = report.getJSONArray("turns")
        val cpuAfterNpu = JSONObject().put("started", false).put("retired", false)
        report.put("cpuAfterNpu", cpuAfterNpu)
        var cpuClient: RustInferenceWorkerClient? = null
        var cpuRetired = false
        val clients = mutableListOf<RustInferenceWorkerClient>()
        val clientPids = mutableMapOf<RustInferenceWorkerClient, Int>()
        val retired = mutableSetOf<RustInferenceWorkerClient>()
        var primary: Throwable? = null
        fun newClient() = RustInferenceWorkerClient(app).also { clients += it }
        fun request(messages: List<RustInferenceWorkerMessage>, limit: Int) = RustInferenceWorkerRequest(
            RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750, model.canonicalPath, "", model.parentFile!!.canonicalPath,
            "Follow the user's instructions. Answer directly and concisely.", messages, limit,
            backend = RustInferenceWorkerBackend.QUALCOMM_NPU)
        fun user(text: String) = RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, text)
        fun assistant(text: String) = RustInferenceWorkerMessage(RustInferenceWorkerRole.ASSISTANT, text)
        // The normal client deliberately records no experimental PID receipt. Android can
        // identify our own UID's answer process without changing the production handshake.
        fun pid(client: RustInferenceWorkerClient): Int = clientPids.getOrPut(client) {
            requireNotNull(app.getSystemService(ActivityManager::class.java).runningAppProcesses
                ?.singleOrNull { it.uid == Process.myUid() &&
                    it.processName == app.packageName + RustInferenceWorkerEndpoint.ANSWER.suffix }?.pid)
        }
        suspend fun close(client: RustInferenceWorkerClient) {
            val ownedPid = pid(client)
            assertNotEquals(Process.myPid(), ownedPid)
            client.closeAndJoin()
            withTimeout(5_000) {
                while (true) {
                    val alive = try { Os.kill(ownedPid, 0); true } catch (failure: ErrnoException) {
                        if (failure.errno == OsConstants.ESRCH) false else throw failure
                    }
                    if (!alive) break
                    delay(20)
                }
            }
            val death = RustInferenceWorkerClient::class.java.getDeclaredField("processDeath").apply { isAccessible = true }
                .get(client) as CompletableDeferred<*>
            assertTrue("NPU close must observe Binder death", death.isCompleted)
            retired += client
            report.put("lastRetiredPid", ownedPid)
        }
        suspend fun turn(client: RustInferenceWorkerClient, name: String, messages: List<RustInferenceWorkerMessage>, cap: Int): String {
            val started = SystemClock.elapsedRealtime()
            var first = -1L; var deltas = 0
            val streamed = StringBuilder()
            val result = client.generate(request(messages, cap), 60_000, onObservation = {}) { channel, text ->
                if (channel == 0 && text.isNotEmpty()) {
                    if (first < 0) first = SystemClock.elapsedRealtime() - started
                    deltas++; streamed.append(text)
                }
            }
            val row = JSONObject().put("name", name).put("firstDeltaMs", first).put("terminalMs", SystemClock.elapsedRealtime() - started)
                .put("deltas", deltas).put("requestedOutputTokens", cap).put("outputTokens", result.outputTokens)
                .put("promptTokens", result.promptTokens).put("finishReason", result.finishReason)
                .put("answer", result.text.take(2000))
            turns.put(row)
            row.put("workerPid", pid(client))
            assertEquals(streamed.toString(), result.text)
            assertTrue(deltas > 0 && first >= 0)
            assertEquals("unknown", result.finishReason)
            assertTrue(result.outputTokens in 1..cap && result.promptTokens in 1..4096)
            assertFalse(result.needsReload)
            return result.text.trim().trimEnd('.')
        }
        try {
            val first = newClient()
            val stored = turn(first, "remember", listOf(user(REMEMBER)), 64)
            assertEquals("STORED", stored)
            val history = mutableListOf(user(REMEMBER), assistant(stored))
            val recalled = turn(first, "recall", history + user(RECALL), 64)
            assertEquals(PARCEL, recalled)
            history += user(RECALL); history += assistant(recalled)
            val apple = turn(first, "apple", listOf(user("How do you eat an apple?")), 96)
            assertTrue("A useful answer must contain more than a repeated apple token", apple.split(Regex("\\s+")).map { it.lowercase() }.distinct().size >= 8)
            assertFalse("Known unsafe CPU regression must not recur", apple.contains("dish soap", ignoreCase = true))
            for (cap in listOf(8, 32)) turn(first, "cap$cap", listOf(user(COUNT)), cap)
            val firstDelta = CompletableDeferred<Unit>()
            val counting = async {
                first.generate(request(listOf(user(COUNT)), 512), 60_000, onObservation = {}) { channel, text ->
                    if (channel == 0 && text.isNotEmpty()) firstDelta.complete(Unit)
                }
            }
            withTimeout(45_000) { firstDelta.await() }
            assertFalse("Must cancel a running turn", counting.isCompleted)
            val cancelledAt = SystemClock.elapsedRealtime()
            counting.cancelAndJoin()
            assertTrue(counting.isCancelled)
            close(first)
            report.put("cancelToDeathMs", SystemClock.elapsedRealtime() - cancelledAt)
            val second = newClient()
            assertEquals(PARCEL, turn(second, "replayAfterCancel", history + user(RECALL), 64))
            close(second)
            assertFalse("The main app process must not load the SDK native engine", File("/proc/self/maps").readText().contains("liblitertlm_jni.so"))

            // Both NPU owners have proved process death. CPU close requires normal retirement only.
            val cpu = RustInferenceWorkerClient(app).also { cpuClient = it }
            val cpuCap = 16
            val cpuRequest = RustInferenceWorkerRequest(cpuMetadata.profile, cpuFiles.modelPath,
                cpuFiles.projectorPath, cpuMetadata.originalAssets,
                "Answer arithmetic questions with only the integer result.", listOf(user(CPU_ARITHMETIC)), cpuCap,
                sampler = RustInferenceWorkerSampler(temperature = 0f, seed = 5701),
                backend = RustInferenceWorkerBackend.CPU)
            val cpuStarted = SystemClock.elapsedRealtime()
            var cpuFirstDelta = -1L
            var cpuDeltas = 0
            var cpuLoad: RustInferenceWorkerObservation? = null
            val cpuStreamed = arrayOf(StringBuilder(), StringBuilder())
            cpuAfterNpu.put("started", true).put("model", LocalModelCatalog.balanced.id)
                .put("prompt", CPU_ARITHMETIC).put("expectedAnswer", CPU_EXPECTED)
                .put("requestedOutputTokens", cpuCap).put("lastNpuPid", pid(second))
            val cpuResult = cpu.generate(cpuRequest, 60_000, onObservation = { observation ->
                if (observation.stage == RustInferenceWorkerStage.LOAD_END) cpuLoad = observation
            }) { channel, text ->
                cpuStreamed[channel].append(text)
                if (channel == 0 && text.isNotEmpty()) {
                    if (cpuFirstDelta < 0) cpuFirstDelta = SystemClock.elapsedRealtime() - cpuStarted
                    cpuDeltas++
                }
            }
            val cpuPid = pid(cpu)
            val mainMaps = File("/proc/self/maps").readText()
            val mainLoadedLiteRt = mainMaps.contains("liblitertlm_jni.so")
            val mainLoadedRust = mainMaps.contains("libripple_inference.so")
            cpuAfterNpu.put("workerPid", cpuPid).put("mainPid", Process.myPid())
                .put("loadedBackend", cpuLoad?.loadedBackend?.name ?: "MISSING")
                .put("loadMs", cpuLoad?.durationMs ?: -1L).put("firstDeltaMs", cpuFirstDelta)
                .put("terminalMs", SystemClock.elapsedRealtime() - cpuStarted).put("deltas", cpuDeltas)
                .put("answer", cpuResult.text).put("promptTokens", cpuResult.promptTokens)
                .put("outputTokens", cpuResult.outputTokens).put("finishReason", cpuResult.finishReason)
                .put("mainLoadedLiteRt", mainLoadedLiteRt).put("mainLoadedRust", mainLoadedRust)
            assertNotEquals("CPU inference must run in the private worker", Process.myPid(), cpuPid)
            assertEquals(RustInferenceLoadedBackend.CPU, cpuLoad?.loadedBackend)
            assertEquals(cpuStreamed[0].toString(), cpuResult.text)
            assertEquals(cpuStreamed[1].toString(), cpuResult.thinking)
            assertTrue(cpuResult.thinking.isEmpty())
            assertTrue(cpuDeltas > 0 && cpuFirstDelta >= 0)
            assertTrue(cpuResult.promptTokens in 1..4096 && cpuResult.outputTokens in 1..cpuCap)
            assertEquals("stop", cpuResult.finishReason)
            assertFalse(cpuResult.needsReload)
            assertEquals(CPU_EXPECTED, cpuResult.text.trim())
            assertFalse("The main app process must not load LiteRT native inference", mainLoadedLiteRt)
            assertFalse("The main app process must not load Rust native inference", mainLoadedRust)
            cpu.closeAndJoin()
            cpuRetired = true
            cpuAfterNpu.put("retired", true)
            report.put("bodyPassed", true)
        } catch (failure: Throwable) {
            primary = failure
            report.put("failureClass", failure.javaClass.name).put("failureMessage", failure.message?.take(600))
            throw failure
        } finally {
            var cleanup: Throwable? = null
            cpuClient?.takeUnless { cpuRetired }?.let { cpu ->
                try {
                    cpu.closeAndJoin()
                    cpuRetired = true
                    cpuAfterNpu.put("retired", true)
                } catch (failure: Throwable) { cleanup = failure }
            }
            for (client in clients.filter { it !in retired }) try { close(client) } catch (failure: Throwable) { cleanup = failure }
            try {
                assertEquals(original, app.getSharedPreferences("circle_custom", 0).all)
                assertEquals(LiteRtNpuPolicy.BYTES, model.length()); assertEquals(modelStamp, model.lastModified())
                for ((file, bytes, stamp) in cpuFileStamps) {
                    assertEquals(bytes, file.length()); assertEquals(stamp, file.lastModified())
                }
            } catch (failure: Throwable) { cleanup = failure }
            report.put("allClientsRetired", retired.size == clients.size).put("mainChatUiQualified", false)
            instrumentation.sendStatus(2, Bundle().apply { putString("ripple59LiteRtWorker", report.toString()) })
            cleanup?.let { if (primary != null) primary.addSuppressed(it) else throw it }
        }
    }
    private companion object {
        const val REMEMBER = "Remember these synthetic parcel fields for this chat: code CEDAR-714; destination Boise; budget 510; label amber. Reply only with STORED."
        const val RECALL = "For the parcel I gave you earlier in this chat, return only code|city|budget|color."
        const val PARCEL = "CEDAR-714|Boise|510|amber"
        const val COUNT = "Count from 1 to 400, writing each number on its own line, without skipping any number."
        const val CPU_ARITHMETIC = "What is 7 + 8? Reply with only the integer answer."
        const val CPU_EXPECTED = "15"
    }
}
