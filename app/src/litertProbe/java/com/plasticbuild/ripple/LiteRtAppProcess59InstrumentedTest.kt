package com.plasticbuild.ripple

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.Message
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Minimal official LiteRT-LM 0.18.0 proof under the QA59 application UID: real in-process
 * Engine/Conversation, one engine, two short single-turn synthetic sends. Compiled only with
 * -PrippleLiteRtProbe=true. Root owns the 120-second force-stop supervisor; blocking native calls
 * are not wrapped in coroutine timeouts. No cancellation, worker, multi-turn or speed claim. */
@RunWith(AndroidJUnit4::class)
class LiteRtAppProcess59InstrumentedTest {

    private class Case(val name: String, val prompt: String, val expected: String, val marker: String)
    private class Pin(val bytes: Long, val sha256: String)

    @OptIn(ExperimentalApi::class)
    @Test fun officialLiteRtEngineLoadsAndAnswersInTargetUid() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit physical QA59 LiteRT app-UID proof opt-in is required",
            args.getString("b59LiteRtAppProof") == "qa59-explicit")
        val backendName = requireNotNull(args.getString("b59LiteRtBackend")) { "b59LiteRtBackend=cpu|npu is required" }
        require(backendName == "cpu" || backendName == "npu") { "b59LiteRtBackend must be cpu or npu" }
        val npu = backendName == "npu"
        val packagedQnn = npu && args.getString("b59LiteRtPackagedQnn") == "qa59-explicit"
        val cycleArgument = args.getString("b59LiteRtRepeatEngine")
        require(cycleArgument == null || cycleArgument == "qa59-explicit")
        val engineCycles = if (cycleArgument == "qa59-explicit") 2 else 1
        val target = instrumentation.targetContext
        assertEquals("Never instrument the original application", "com.plasticbuild.ripple.qa59", target.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(135, BuildConfig.VERSION_CODE)
        assertTrue("Physical ARM64 only", Build.HARDWARE !in setOf("ranchu", "goldfish") && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a")
        assertEquals("Instrumentation must run under the target application UID", target.applicationInfo.uid, Process.myUid())

        val report = JSONObject().put("schema", 1).put("syntheticOnly", true).put("backend", backendName)
            .put("sdkCoordinate", SDK_COORDINATE).put("bodyPassed", false).put("cases", JSONArray())
        val started = SystemClock.elapsedRealtime()
        fun phase(name: String) {
            instrumentation.sendStatus(2, Bundle().apply {
                putString("ripple59LiteRtPhase", JSONObject().put("phase", name)
                    .put("sinceStartMs", SystemClock.elapsedRealtime() - started).toString())
            })
        }

        // One SDK engine only: no Rust worker process or local request may be active.
        val processes = target.getSystemService(ActivityManager::class.java)
        fun rustWorkerListed() = processes.runningAppProcesses.orEmpty().any {
            it.uid == Process.myUid() && it.processName == target.packageName + ":inference"
        }
        val active = LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
        assertFalse("No Rust inference worker may be running", rustWorkerListed())
        assertEquals("No Rust local request may be active", 0L, active.get())
        val originalPrefs = target.getSharedPreferences("circle_custom", 0).all
            .mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }

        report.put("identity", JSONObject()
            .put("targetPackage", target.packageName).put("testPackage", instrumentation.context.packageName)
            .put("processUid", Process.myUid()).put("targetUid", target.applicationInfo.uid)
            .put("testApkUid", instrumentation.context.applicationInfo.uid)
            .put("processName", Application.getProcessName()).put("pid", Process.myPid())
            .put("abi", Build.SUPPORTED_ABIS.first())
            .put("targetNativeLibraryDir", target.applicationInfo.nativeLibraryDir)
            .put("testNativeLibraryDir", instrumentation.context.applicationInfo.nativeLibraryDir)
            .put("engineClassLoader", Engine::class.java.classLoader?.toString()?.take(600) ?: JSONObject.NULL)
            .put("engineClassLoaderIdentity", System.identityHashCode(Engine::class.java.classLoader))
            .put("testClassLoaderIdentity", System.identityHashCode(javaClass.classLoader))
            .put("targetClassLoaderIdentity", System.identityHashCode(target.classLoader)))

        // Root-staged, app-readable inputs. Reject missing, wrong, unknown or canonically escaped files.
        val root = File(target.noBackupFilesDir.canonicalFile, "litert-app-proof/$SDK_VERSION")
        val modelsDir = File(root, "models")
        val nativeDir = File(root, "native")
        listOf(root, modelsDir).forEach { assertTrue("Missing staged input directory $it", it.isDirectory); assertCanonical(it) }
        val modelNames = modelsDir.list()!!.toSet()
        assertTrue("Unknown files in models/: ${modelNames - MODEL_PINS.keys}", MODEL_PINS.keys.containsAll(modelNames))
        val modelName = if (npu) GEMMA_SM8750 else QWEN_06B
        val inputs = JSONArray()
        val modelFile = File(modelsDir, modelName)
        inputs.put(verifiedFile(modelFile, modelsDir, MODEL_PINS.getValue(modelName)))
        if (npu) {
            assertTrue("Missing staged native directory", nativeDir.isDirectory); assertCanonical(nativeDir)
            val nativeNames = nativeDir.list()!!.toSet()
            assertTrue("Unknown files in native/: ${nativeNames - NATIVE_PINS.keys}", NATIVE_PINS.keys.containsAll(nativeNames))
            assertTrue("Missing required NPU libraries: ${REQUIRED_NPU_LIBRARIES - nativeNames}", nativeNames.containsAll(REQUIRED_NPU_LIBRARIES))
            nativeNames.sorted().forEach { inputs.put(verifiedFile(File(nativeDir, it), nativeDir, NATIVE_PINS.getValue(it))) }
        }
        report.put("inputs", inputs)
        val inputDirs = if (npu) listOf(modelsDir, nativeDir) else listOf(modelsDir)
        val inputsBefore = inputSnapshot(inputDirs)

        val cache = File(target.cacheDir.canonicalFile, "litert-app-proof-${UUID.randomUUID()}")
        assertFalse(cache.exists()); assertTrue(cache.mkdir()); assertCanonical(cache)
        val runtimeNativeDir = if (packagedQnn) File(instrumentation.context.applicationInfo.nativeLibraryDir).canonicalFile else nativeDir.canonicalFile
        if (packagedQnn) {
            val packagedInputs = JSONArray()
            REQUIRED_NPU_LIBRARIES.sorted().forEach { name ->
                packagedInputs.put(verifiedFile(File(runtimeNativeDir, name), runtimeNativeDir, NATIVE_PINS.getValue(name)))
            }
            report.put("packagedQnnInputs", packagedInputs)
        }
        val backend: Backend = if (npu) Backend.NPU(nativeLibraryDir = runtimeNativeDir.canonicalPath) else Backend.CPU(threadCount = 2)
        val extra: Map<String, Any> = if (npu) emptyMap() else QWEN_NO_THINKING
        report.put("config", JSONObject().put("modelPath", modelFile.canonicalPath).put("backendName", backend.name)
            .put("npuLibraryDir", if (npu) runtimeNativeDir.canonicalPath else JSONObject.NULL)
            .put("packagedQnn", packagedQnn)
            .put("maxNumTokens", JSONObject.NULL).put("cacheDir", cache.canonicalPath)
            .put("automaticToolCalling", false).put("maxOutputToken", MAX_OUTPUT_TOKENS)
            .put("extraContext", JSONObject(extra)).put("channels", "packaged default").put("chatTemplate", "packaged default"))

        var engineClosed = false
        var engineInitialized = false
        var primary: Throwable? = null
        val cycles = JSONArray()
        report.put("engineCycles", cycles).put("requestedEngineCycles", engineCycles)
        try {
            repeat(engineCycles) { cycle ->
            engineClosed = false
            engineInitialized = false
            val caseStart = report.getJSONArray("cases").length()
            phase("engineCycle:${cycle + 1}")
            // Normal loader first; its DEBUG lines go to stderr/logcat. Do not preload anything.
            System.setProperty("com.google.ai.edge.litertlm.NativeLibraryLoader.DEBUG", "true")
            report.put("adspLibraryPathBefore", System.getenv("ADSP_LIBRARY_PATH") ?: JSONObject.NULL)
            phase("setNativeMinLogSeverity")
            Engine.setNativeMinLogSeverity(if (npu) LogSeverity.VERBOSE else LogSeverity.INFO)
            val engine = Engine(EngineConfig(modelPath = modelFile.canonicalPath, backend = backend,
                maxNumTokens = null, cacheDir = cache.canonicalPath))
            try {
                phase("initialize")
                val initStart = SystemClock.elapsedRealtime()
                engine.initialize()
                engineInitialized = engine.isInitialized()
                report.put("initializeMs", SystemClock.elapsedRealtime() - initStart).put("engineInitialized", engineInitialized)
                assertTrue("Engine must report initialized", engineInitialized)
                report.put("adspLibraryPathAfterInit", System.getenv("ADSP_LIBRARY_PATH") ?: JSONObject.NULL)
                val maps = mappedLibraries()
                report.put("mappedLibrariesAfterInit", JSONArray(maps))
                assertTrue("liblitertlm_jni.so must be mapped in the target process", maps.any { it.endsWith("/liblitertlm_jni.so") })
                if (npu) {
                    // Mapping is necessary, not sufficient: root must retain Qualcomm/QNN/HTP execution logs.
                    val staged = runtimeNativeDir.canonicalPath + "/"
                    report.put("npuDispatchMappedFromStagedDir", maps.any { it == staged + "libLiteRtDispatch_Qualcomm.so" })
                        .put("qnnHtpMappedFromStagedDir", maps.any { it == staged + "libQnnHtp.so" })
                        .put("acceleratedExecutionProven", false)
                    assertTrue("Qualcomm dispatch must load from the verified runtime directory (no silent CPU fallback)",
                        report.getBoolean("npuDispatchMappedFromStagedDir"))
                    assertTrue("QNN HTP must load from the verified runtime directory", report.getBoolean("qnnHtpMappedFromStagedDir"))
                }
                CASES.forEach { case -> runCase(engine, Case("cycle_${cycle + 1}:${case.name}", case.prompt, case.expected, case.marker), extra, npu, report.getJSONArray("cases"), ::phase) }
            } catch (failure: Throwable) {
                primary = failure; throw failure
            } finally {
                // Close exactly once, and only after a successful initialize.
                if (engineInitialized) try {
                    phase("engineClose")
                    val closeStart = SystemClock.elapsedRealtime()
                    engine.close(); engineClosed = true
                    report.put("engineCloseMs", SystemClock.elapsedRealtime() - closeStart)
                } catch (failure: Throwable) {
                    primary?.addSuppressed(failure) ?: run { primary = failure; throw failure }
                }
            }
            cycles.put(JSONObject().put("cycle", cycle + 1).put("initializeMs", report.getLong("initializeMs"))
                .put("engineCloseMs", report.getLong("engineCloseMs")).put("closed", engineClosed)
                .put("caseStart", caseStart).put("caseEndExclusive", report.getJSONArray("cases").length()))
            assertTrue("Previous engine must close before constructing another", engineClosed)
            }
            report.put("bodyPassed", true)
        } catch (failure: Throwable) {
            if (primary == null) primary = failure
            report.put("failureClass", failure.javaClass.name).put("failureMessage", failure.message?.take(600) ?: JSONObject.NULL)
            throw failure
        } finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
                }
            }
            cleanup {
                assertEquals("Staged input files must be preserved", inputsBefore, inputSnapshot(inputDirs))
                report.put("inputsPreserved", true)
            }
            cleanup {
                assertEquals("Original app preferences must be unchanged", originalPrefs,
                    target.getSharedPreferences("circle_custom", 0).all.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value })
                report.put("originalPrefsPreserved", true)
            }
            cleanup {
                assertFalse("No Rust inference worker may start during the proof", rustWorkerListed())
                assertEquals(0L, active.get())
            }
            cleanup {
                // Remove the fresh cache only when no initialized engine can still own it.
                val cacheFiles = cache.walkTopDown().filter { it.isFile }.toList()
                report.put("cacheFiles", cacheFiles.size).put("cacheBytes", cacheFiles.sumOf { it.length() })
                if (!engineInitialized || engineClosed) { assertTrue(cache.deleteRecursively()); report.put("cacheRemoved", true) }
                else report.put("cacheRemoved", false)
            }
            report.put("engineClosed", engineClosed).put("totalMs", SystemClock.elapsedRealtime() - started)
                .put("cancellationQualified", false).put("workerIntegrationQualified", false).put("multiTurnQualified", false)
                .put("requiresJUnitAndHostLogPass", true)
            instrumentation.sendStatus(2, Bundle().apply { putString("ripple59LiteRtAppProof", report.toString()) })
            cleanupFailure?.let { failure ->
                primary?.addSuppressed(failure) ?: throw AssertionError("LiteRT proof cleanup failed", failure)
            }
        }
    }

    /** One fresh conversation per send: two independent single-turn cases, never a multi-turn claim. */
    @OptIn(ExperimentalApi::class)
    private fun runCase(engine: Engine, case: Case, extra: Map<String, Any>, npu: Boolean, cases: JSONArray, phase: (String) -> Unit) {
        val record = JSONObject().put("name", case.name).put("prompt", case.prompt).put("expected", case.expected)
        cases.put(record)
        phase("createConversation:${case.name}")
        val createStart = SystemClock.elapsedRealtime()
        val conversation = engine.createConversation(ConversationConfig(automaticToolCalling = false,
            maxOutputToken = MAX_OUTPUT_TOKENS, extraContext = extra))
        record.put("createConversationMs", SystemClock.elapsedRealtime() - createStart)
        var primary: Throwable? = null
        try {
            if (!npu) {
                // Inspect the exact Qwen no-thinking branch before spending an inference run.
                val rendered = runCatching { conversation.renderMessageIntoString(Message.user(case.prompt), extra) }
                record.put("renderSupported", rendered.isSuccess)
                rendered.exceptionOrNull()?.let { record.put("renderFailureClass", it.javaClass.name) }
                rendered.getOrNull()?.let { text ->
                    val assistantRendered = "<|im_start|>assistant" in text
                    val noThinkingPrefix = text.endsWith(NO_THINKING_SUFFIX)
                    record.put("renderedTail", text.takeLast(160)).put("renderedAssistantPrefix", assistantRendered)
                        .put("renderedNoThinkingPrefix", noThinkingPrefix)
                    if (assistantRendered) assertTrue("Rendered Qwen generation prefix must be the no-thinking branch", noThinkingPrefix)
                }
            }
            phase("send:${case.name}")
            val sendStart = SystemClock.elapsedRealtime()
            val message = conversation.sendMessage(case.prompt)
            record.put("sendMs", SystemClock.elapsedRealtime() - sendStart)
            val texts = message.contents.contents.filterIsInstance<Content.Text>()
            val finalText = texts.joinToString("") { it.text }.trim()
            val nonText = message.contents.contents.size - texts.size
            val strict = finalText == case.expected
            val terminalPeriod = finalText == case.expected + "."
            val channelRecord = JSONObject()
            message.channels.forEach { (name, value) ->
                channelRecord.put(name, JSONObject().put("characters", value.length).put("sample", value.take(300))
                    .put("containsMarker", case.marker in value))
            }
            record.put("finalText", finalText.take(300)).put("finalCharacters", finalText.length)
                .put("strictMatch", strict).put("matchAllowingTerminalPeriod", strict || terminalPeriod)
                .put("nonTextContents", nonText).put("toolCalls", message.toolCalls.size)
                .put("channels", channelRecord).put("markerOnlyInChannels", !finalText.contains(case.marker) &&
                    message.channels.values.any { case.marker in it })
            // A marker inside reasoning/channels is not a final answer.
            assertEquals("No tool calls", 0, message.toolCalls.size)
            assertEquals("Final contents must be text only", 0, nonText)
            assertTrue("Final Content.Text must equal ${case.expected} (one terminal period allowed); got ${JSONObject.quote(finalText.take(300))}",
                strict || terminalPeriod)
        } catch (failure: Throwable) {
            primary = failure; throw failure
        } finally {
            try {
                conversation.close(); record.put("conversationClosed", true)
            } catch (failure: Throwable) {
                record.put("conversationClosed", false)
                primary?.addSuppressed(failure) ?: throw failure
            }
        }
    }

    private fun assertCanonical(file: File) =
        assertEquals("Canonical path escape rejected: $file", file.absolutePath, file.canonicalPath)

    private fun verifiedFile(file: File, dir: File, pin: Pin): JSONObject {
        assertCanonical(file)
        assertEquals(dir.canonicalFile, file.canonicalFile.parentFile)
        assertTrue("Missing staged input $file", file.isFile && file.canRead())
        assertEquals("Wrong size for ${file.name}", pin.bytes, file.length())
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals("Wrong SHA-256 for ${file.name}", pin.sha256, sha)
        return JSONObject().put("name", file.name).put("path", file.canonicalPath).put("bytes", file.length()).put("sha256", sha)
    }

    private fun inputSnapshot(dirs: List<File>): List<String> = dirs.flatMap { dir ->
        dir.listFiles()!!.map { "${dir.name}/${it.name}:${it.isFile}:${it.length()}:${it.lastModified()}" }
    }.sorted()

    /** Paths of shared objects relevant to this proof, read from this process's own maps. */
    private fun mappedLibraries(): List<String> = File("/proc/self/maps").readLines()
        .mapNotNull { line -> line.substringAfter(" /", "").takeIf { it.endsWith(".so") }?.let { "/$it" } }
        .filter { path -> MAPPED_OF_INTEREST.any { path.endsWith("/$it") } }
        .distinct().take(32)

    private companion object {
        const val SDK_VERSION = "0.18.0"
        const val SDK_COORDINATE = "com.google.ai.edge.litertlm:litertlm-android:0.18.0"
        const val MAX_OUTPUT_TOKENS = 64
        const val QWEN_06B = "Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm"
        const val GEMMA_SM8750 = "gemma-4-E2B-it_qualcomm_sm8750.litertlm"
        const val NO_THINKING_SUFFIX = "<|im_start|>assistant\n<think>\n\n</think>\n\n"
        val QWEN_NO_THINKING: Map<String, Any> = mapOf("enable_thinking" to false)
        val CASES = listOf(
            Case("cedar_ok", "Reply only with CEDAR_OK.", "CEDAR_OK", "CEDAR_OK"),
            Case("cedar_parcel", "Reference: parcel code CEDAR-714; destination Boise; budget 510; label amber. Return only code|city|budget|color.",
                "CEDAR-714|Boise|510|amber", "CEDAR-714"))
        val MODEL_PINS = mapOf(
            QWEN_06B to Pin(344_671_744L, "03e7da1eb1108b50dffaa9bb52cc7bcbad2eb0c66ca990267f480c1e545d2856"),
            GEMMA_SM8750 to Pin(3_016_294_400L, "41dd675fbe735b6029012b5576a5716bac614fd8156de0128db4c9dff3cebd4e"))
        // GCS runtime pins (runtime-local-hashes.json) and QAIRT 2.49.0.260730 members (selected-runtime-manifest.json).
        val NATIVE_PINS = mapOf(
            "libLiteRtDispatch_Qualcomm.so" to Pin(691_040L, "2b39ecf83cc15dd492a4cc0ac8d619582a6ff6a08950ee80625fa63b6c9cc445"),
            "libLiteRtOpenClAccelerator.so" to Pin(3_171_112L, "d9dd64c36f6e18661588e71cf6bad5860598e6ccd3a56dfb304c517f89ac609e"),
            "libLiteRtTopKOpenClSampler.so" to Pin(11_819_152L, "8e69e7d010e6787e34369b124b1eade0aa25d60b9d4bbed9dbb1a710901ff582"),
            "libGemmaModelConstraintProvider.so" to Pin(19_606_552L, "f2aa38cecc5c728050652ffdbaed4c6f2d444e098e1ca3ecf8b85be46baae5b9"),
            "libQnnHtp.so" to Pin(3_786_064L, "a09b3af28342331b3ec9e57ecbe42bfe54a5fff37c4323ce5685c395ae3ee604"),
            "libQnnHtpPrepare.so" to Pin(79_343_040L, "db0a4c4811fe0947f6f237978190cbaf4cea8fa8bd607ea14fda67d375403c9e"),
            "libQnnHtpV79Stub.so" to Pin(771_928L, "2f61eb5be87b72878e7c2f66ec1967ce34abaa4e6ff25eadcef9212b958cbcbb"),
            "libQnnIr.so" to Pin(1_944_376L, "daf035816a0c63917519012c7f833693e71c76da9cd2e4836755f669c96a0db9"),
            "libQnnSaver.so" to Pin(809_832L, "8344c8f8c65a0d36a99caa551fba16bf7de8b92a7d5b43cf33958419a8ef6271"),
            "libQnnSystem.so" to Pin(4_072_160L, "536201ed918f4066f9ef35671198c072faf9ef04af24545f5fae0fc79aa05baa"),
            "libQnnHtpV79Skel.so" to Pin(12_038_356L, "a2e4f67567a6484b20de557809dd5c1f6dfe9af658a820cd351bcfa7a6b26777"))
        val REQUIRED_NPU_LIBRARIES = setOf("libLiteRtDispatch_Qualcomm.so", "libQnnHtp.so", "libQnnHtpPrepare.so",
            "libQnnHtpV79Stub.so", "libQnnIr.so", "libQnnSaver.so", "libQnnSystem.so", "libQnnHtpV79Skel.so")
        val MAPPED_OF_INTEREST = listOf("liblitertlm_jni.so") + NATIVE_PINS.keys
    }
}
