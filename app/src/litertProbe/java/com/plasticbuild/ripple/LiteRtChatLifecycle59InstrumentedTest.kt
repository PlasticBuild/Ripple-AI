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
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Official LiteRT-LM 0.18.0 callback lifecycle under the QA59 UID, NPU with packaged QNN only:
 * two streamed turns in one conversation, a cancelled separate conversation, and a fresh conversation
 * that replays only accepted turns. Uses the MessageCallback overload with plain latches: no Flow,
 * runBlocking or coroutine helpers. One engine. On an uncertain terminal nothing native is closed and
 * the owned cache is retained; root's 120-second force-stop supervisor is the containment. */
@RunWith(AndroidJUnit4::class)
class LiteRtChatLifecycle59InstrumentedTest {

    private class Pin(val bytes: Long, val sha256: String)

    /** One request's callback sink. Events for a non-active request, or after its terminal, are counted and ignored. */
    private class Turn(val id: Int, private val active: AtomicInteger, private val started: Long) : MessageCallback {
        private val lock = Any()
        val terminal = CountDownLatch(1)
        val firstDelta = CountDownLatch(1)
        private val text = StringBuilder()
        private val channels = LinkedHashMap<String, StringBuilder>()
        @Volatile var terminalKind: String? = null; private set
        var error: Throwable? = null; private set
        var deltas = 0; private set
        var nonEmptyDeltas = 0; private set
        var toolCalls = 0; private set
        var nonText = 0; private set
        var rejected = 0; private set
        var truncated = false; private set
        var firstDeltaMs = -1L; private set
        var terminalMs = -1L; private set

        override fun onMessage(message: Message) { synchronized(lock) {
            if (active.get() != id || terminalKind != null) { rejected++; return }
            deltas++
            toolCalls += message.toolCalls.size
            val pieces = message.contents.contents
            nonText += pieces.count { it !is Content.Text }
            val piece = pieces.filterIsInstance<Content.Text>().joinToString("") { it.text }
            message.channels.forEach { (name, value) -> append(channels.getOrPut(name) { StringBuilder() }, value) }
            if (piece.isNotEmpty()) {
                append(text, piece)
                nonEmptyDeltas++
                if (firstDeltaMs < 0) { firstDeltaMs = SystemClock.elapsedRealtime() - started; firstDelta.countDown() }
            }
        } }
        override fun onDone() = finish("DONE", null)
        override fun onError(throwable: Throwable) = finish(if (throwable is CancellationException) "CANCELLED" else "ERROR", throwable)
        private fun finish(kind: String, failure: Throwable?) {
            synchronized(lock) {
                if (active.get() != id || terminalKind != null) { rejected++; return }
                terminalKind = kind; error = failure; terminalMs = SystemClock.elapsedRealtime() - started
            }
            terminal.countDown()
        }
        private fun append(target: StringBuilder, value: String) {
            val room = MAX_COLLECTED_CHARS - target.length
            if (value.length > room) truncated = true
            if (room > 0) target.append(value, 0, minOf(room, value.length))
        }
        fun finalText(): String = synchronized(lock) { text.toString().trim() }
        fun channelText(): Map<String, String> = synchronized(lock) { channels.mapValues { it.value.toString() } }
        fun record(): JSONObject = synchronized(lock) {
            JSONObject().put("requestId", id).put("terminal", terminalKind ?: JSONObject.NULL)
                .put("errorClass", error?.javaClass?.name ?: JSONObject.NULL).put("errorMessage", error?.message?.take(300) ?: JSONObject.NULL)
                .put("deltas", deltas).put("nonEmptyDeltas", nonEmptyDeltas).put("toolCalls", toolCalls).put("nonTextContents", nonText)
                .put("rejectedStaleOrDuplicateEvents", rejected).put("truncated", truncated)
                .put("firstDeltaMs", firstDeltaMs).put("terminalMs", terminalMs)
                .put("finalText", text.toString().trim().take(300)).put("finalCharacters", text.length)
                .put("channels", JSONObject().apply { channels.forEach { (name, value) ->
                    put(name, JSONObject().put("characters", value.length).put("sample", value.take(200))) } })
        }
    }

    @OptIn(ExperimentalApi::class)
    @Test fun officialCallbackStreamingMultiTurnCancellationAndReplayRecovery() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit physical QA59 LiteRT chat lifecycle opt-in is required",
            args.getString("b59LiteRtChatLifecycle") == "qa59-explicit")
        require(args.getString("b59LiteRtBackend") == "npu") { "The chat lifecycle proof is NPU only (b59LiteRtBackend=npu)" }
        require(args.getString("b59LiteRtPackagedQnn") == "qa59-explicit") { "The chat lifecycle proof requires packaged QNN" }
        val minimalArgument = args.getString("b59LiteRtMinimalQnn")
        require(minimalArgument == null || minimalArgument == "qa59-explicit")
        val minimalQnn = minimalArgument == "qa59-explicit"
        val benchmarkArgument = args.getString("b59LiteRtBenchmark")
        require(benchmarkArgument == null || benchmarkArgument == "qa59-explicit")
        val benchmark = benchmarkArgument == "qa59-explicit"
        val productionLibrariesArgument = args.getString("b59LiteRtProductionLibraries")
        require(productionLibrariesArgument == null || productionLibrariesArgument == "qa59-explicit")
        val productionLibraries = productionLibrariesArgument == "qa59-explicit"
        val tokenCapArgument = args.getString("b59LiteRtTokenCaps")
        require(tokenCapArgument == null || tokenCapArgument == "qa59-explicit")
        val tokenCaps = tokenCapArgument == "qa59-explicit"
        require(!tokenCaps || benchmark)
        val target = instrumentation.targetContext
        assertEquals("Never instrument the original application", "com.plasticbuild.ripple.qa59", target.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(135, BuildConfig.VERSION_CODE)
        assertTrue("Physical ARM64 only", Build.HARDWARE !in setOf("ranchu", "goldfish") && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a")
        assertEquals("Instrumentation must run under the target application UID", target.applicationInfo.uid, Process.myUid())

        val started = SystemClock.elapsedRealtime()
        val report = JSONObject().put("schema", 1).put("syntheticOnly", true).put("backend", "npu").put("packagedQnn", true)
            .put("sdkCoordinate", SDK_COORDINATE).put("bodyPassed", false).put("benchmarkRequested", benchmark)
        fun phase(name: String) {
            instrumentation.sendStatus(2, Bundle().apply {
                putString("ripple59LiteRtChatPhase", JSONObject().put("phase", name)
                    .put("sinceStartMs", SystemClock.elapsedRealtime() - started).toString())
            })
        }
        val processes = target.getSystemService(ActivityManager::class.java)
        fun rustWorkerListed() = processes.runningAppProcesses.orEmpty().any {
            it.uid == Process.myUid() && it.processName == target.packageName + ":inference"
        }
        val activeRust = LocalVisionRuntime::class.java.getDeclaredField("activeRequest").apply { isAccessible = true }
            .get(LocalVisionRuntime) as AtomicLong
        assertFalse("No Rust inference worker may be running", rustWorkerListed())
        assertEquals("No Rust local request may be active", 0L, activeRust.get())
        val originalPrefs = target.getSharedPreferences("circle_custom", 0).all
            .mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        report.put("identity", JSONObject().put("processUid", Process.myUid()).put("targetUid", target.applicationInfo.uid)
            .put("processName", Application.getProcessName()).put("pid", Process.myPid()).put("abi", Build.SUPPORTED_ABIS.first())
            .put("testNativeLibraryDir", instrumentation.context.applicationInfo.nativeLibraryDir)
            .put("engineClassLoaderIdentity", System.identityHashCode(Engine::class.java.classLoader)))

        // Same staged model and packaged-QNN verification as the app-UID proof.
        val modelsDir = File(target.noBackupFilesDir.canonicalFile, "litert-app-proof/$SDK_VERSION/models")
        assertTrue("Missing staged models directory", modelsDir.isDirectory); assertCanonical(modelsDir)
        val modelFile = File(modelsDir, GEMMA_SM8750)
        val runtimeNativeDir = File((if (productionLibraries) target else instrumentation.context).applicationInfo.nativeLibraryDir).canonicalFile
        val inputs = JSONArray().put(verifiedFile(modelFile, modelsDir, GEMMA_PIN))
        val requiredNative = if (minimalQnn) MINIMAL_NATIVE else NATIVE_PINS.keys
        val packagedFiles = runtimeNativeDir.listFiles()!!.filter { it.name.endsWith(".so") }.map { it.name }.toSet()
        val selectedFiles = if (productionLibraries) packagedFiles.filter {
            it.startsWith("libQnn") || it.startsWith("libLiteRtDispatch_") || it == "liblitertlm_jni.so"
        }.toSet() else packagedFiles
        assertEquals("Only the selected verified QNN runtime and SDK JNI may be packaged",
            requiredNative + "liblitertlm_jni.so", selectedFiles)
        requiredNative.sorted().forEach { inputs.put(verifiedFile(File(runtimeNativeDir, it), runtimeNativeDir, NATIVE_PINS.getValue(it))) }
        report.put("minimalQnn", minimalQnn).put("packagedNativeFiles", JSONArray(requiredNative.sorted()))
            .put("productionLibraries", productionLibraries).put("tokenCapsRequested", tokenCaps)
        report.put("inputs", inputs)
        val inputsBefore = inputSnapshot(modelsDir)
        val cache = File(target.cacheDir.canonicalFile, "litert-chat-lifecycle-${UUID.randomUUID()}")
        assertFalse(cache.exists()); assertTrue(cache.mkdir()); assertCanonical(cache)

        val activeTurn = AtomicInteger(0)
        val turnIds = AtomicInteger(0)
        val turns = JSONArray(); report.put("turns", turns)
        var outstanding: Turn? = null // a request whose terminal is not proven
        val openConversations = mutableListOf<Conversation>()
        var engine: Engine? = null
        var engineInitialized = false
        var engineClosed = false
        val benchmarkBefore = ExperimentalFlags.enableBenchmark
        var primary: Throwable? = null

        /** Starts one request and waits a bounded time for its terminal; a timeout leaves it outstanding. */
        fun send(conversation: Conversation, name: String, prompt: String, maxOutput: Int? = null,
                 afterFirstDelta: ((Turn) -> Unit)? = null): Pair<Turn, JSONObject> {
            val turn = Turn(turnIds.incrementAndGet(), activeTurn, SystemClock.elapsedRealtime())
            val record = JSONObject().put("name", name).put("prompt", prompt)
            turns.put(record)
            activeTurn.set(turn.id); outstanding = turn
            phase("send:$name")
            try {
                conversation.sendMessageAsync(Message.user(prompt), turn, maxOutputToken = maxOutput)
            } catch (failure: Throwable) {
                // A JNI exception does not establish whether native work was accepted.
                // Without a terminal callback, leave ownership intact for host containment.
                phase("sendRejectedWithUncertainOwnership:$name")
                throw failure
            }
            if (afterFirstDelta != null) {
                val gotDelta = turn.firstDelta.await(FIRST_DELTA_WAIT_MS, TimeUnit.MILLISECONDS)
                record.put("firstDeltaObservedBeforeAction", gotDelta)
                if (gotDelta) afterFirstDelta(turn)
            }
            val joined = turn.terminal.await(TERMINAL_WAIT_MS, TimeUnit.MILLISECONDS)
            record.put("terminalJoined", joined)
            record.put("result", turn.record())
            if (!joined) {
                phase("uncertainTerminal:$name")
                throw AssertionError("No terminal callback for $name within ${TERMINAL_WAIT_MS}ms; native work is outstanding")
            }
            outstanding = null
            // Late events after a proven terminal are counted (and rejected) during a short observation window.
            SystemClock.sleep(LATE_EVENT_WINDOW_MS)
            activeTurn.set(0)
            record.put("result", turn.record())
            return turn to record
        }
        fun exact(turn: Turn, expected: String, record: JSONObject) {
            val final = turn.finalText()
            val strict = final == expected
            val period = final == "$expected."
            record.put("expected", expected).put("strictMatch", strict).put("matchAllowingTerminalPeriod", strict || period)
                .put("markerOnlyInChannels", expected !in final && turn.channelText().values.any { expected in it })
            assertEquals("Turn ${record.getString("name")} must complete normally", "DONE", turn.terminalKind)
            assertEquals("No tool calls", 0, turn.toolCalls); assertEquals("Final contents must be text only", 0, turn.nonText)
            assertFalse(turn.truncated)
            assertTrue("A real streamed answer delta is required", turn.nonEmptyDeltas >= 1)
            assertTrue("Final Content.Text must equal $expected (one terminal period allowed); got ${JSONObject.quote(final.take(300))}", strict || period)
        }
        fun stats(conversation: Conversation, record: JSONObject) {
            record.put("tokenCountAfter", runCatching { conversation.getTokenCount() }.getOrNull() ?: JSONObject.NULL)
            if (benchmark) runCatching { conversation.getBenchmarkInfo() }.onSuccess { info ->
                record.put("benchmark", JSONObject().put("timeToFirstTokenSeconds", info.timeToFirstTokenInSecond)
                    .put("lastPrefillTokenCount", info.lastPrefillTokenCount).put("lastDecodeTokenCount", info.lastDecodeTokenCount)
                    .put("lastPrefillTokensPerSecond", info.lastPrefillTokensPerSecond).put("lastDecodeTokensPerSecond", info.lastDecodeTokensPerSecond))
            }.onFailure { record.put("benchmarkFailureClass", it.javaClass.name) }
        }
        fun close(conversation: Conversation, label: String) {
            check(outstanding == null) { "Never close a conversation with an uncertain request" }
            val closeStart = SystemClock.elapsedRealtime()
            conversation.close(); openConversations.remove(conversation)
            report.put("${label}CloseMs", SystemClock.elapsedRealtime() - closeStart)
        }
        val config = { initial: List<Message> -> ConversationConfig(initialMessages = initial, automaticToolCalling = false,
            maxOutputToken = MAX_OUTPUT_TOKENS) }

        try {
            System.setProperty("com.google.ai.edge.litertlm.NativeLibraryLoader.DEBUG", "true")
            if (benchmark) ExperimentalFlags.enableBenchmark = true // read only at Engine creation
            Engine.setNativeMinLogSeverity(LogSeverity.VERBOSE)
            val created = Engine(EngineConfig(modelPath = modelFile.canonicalPath,
                backend = Backend.NPU(nativeLibraryDir = runtimeNativeDir.canonicalPath), maxNumTokens = null, cacheDir = cache.canonicalPath))
            engine = created
            phase("initialize")
            val initStart = SystemClock.elapsedRealtime()
            created.initialize()
            engineInitialized = created.isInitialized()
            report.put("initializeMs", SystemClock.elapsedRealtime() - initStart)
            assertTrue("Engine must report initialized", engineInitialized)
            val maps = mappedLibraries()
            report.put("mappedLibrariesAfterInit", JSONArray(maps)).put("acceleratedExecutionProven", false)
            val staged = runtimeNativeDir.canonicalPath + "/"
            assertTrue("Qualcomm dispatch must load from packaged QNN", maps.any { it == staged + "libLiteRtDispatch_Qualcomm.so" })
            assertTrue("QNN HTP must load from packaged QNN", maps.any { it == staged + "libQnnHtp.so" })

            // A: two streamed turns in one conversation.
            phase("createConversation:memory")
            val memory = created.createConversation(config(emptyList())); openConversations += memory
            val (stored, storedRecord) = send(memory, "remember", REMEMBER_PROMPT)
            exact(stored, STORED, storedRecord); stats(memory, storedRecord)
            val (recalled, recallRecord) = send(memory, "recall", RECALL_PROMPT)
            exact(recalled, PARCEL, recallRecord); stats(memory, recallRecord)
            val accepted = listOf(Message.user(REMEMBER_PROMPT), Message.model(stored.finalText()),
                Message.user(RECALL_PROMPT), Message.model(recalled.finalText()))
            close(memory, "memoryConversation")

            // B: separate conversation; cancel from this instrumentation thread after the first real delta.
            phase("createConversation:cancel")
            val cancelled = created.createConversation(config(emptyList())); openConversations += cancelled
            var cancelCalledMs = -1L
            var terminalBeforeCancel: String? = null
            val (counting, cancelRecord) = send(cancelled, "cancel", COUNT_PROMPT, maxOutput = COUNT_MAX_OUTPUT_TOKENS) { turn ->
                terminalBeforeCancel = turn.terminalKind
                cancelCalledMs = SystemClock.elapsedRealtime() - started
                phase("cancelProcess")
                cancelled.cancelProcess()
            }
            cancelRecord.put("cancelCalledSinceStartMs", cancelCalledMs).put("terminalBeforeCancel", terminalBeforeCancel ?: JSONObject.NULL)
            assertTrue("A first non-empty delta must precede cancellation", cancelRecord.getBoolean("firstDeltaObservedBeforeAction"))
            assertNull("Normal completion before cancel is a race, not a cancellation pass", terminalBeforeCancel)
            assertEquals("Cancellation must end with a terminal CancellationException", "CANCELLED", counting.terminalKind)
            assertTrue(counting.error is CancellationException)
            val cancelledPartial = counting.finalText()
            cancelRecord.put("cancelledPartialCharacters", cancelledPartial.length)
            // No rollback is documented: the cancelled conversation is discarded, never reused.
            close(cancelled, "cancelledConversation")

            // C: fresh conversation replaying only the accepted synthetic turns.
            phase("createConversation:replay")
            val replay = created.createConversation(config(accepted)); openConversations += replay
            report.put("replayedMessages", accepted.size).put("replayIncludesCancelledPartial", false)
            val (again, againRecord) = send(replay, "replayRecall", RECALL_PROMPT)
            exact(again, PARCEL, againRecord); stats(replay, againRecord)
            // Short numeric partials (e.g. "1") can legitimately occur in CEDAR-714/510.
            // Exact replay membership and the independent recall oracle establish recovery.
            assertEquals(4, accepted.size)
            assertFalse("The cancelled request must not be replayed", accepted.any { message ->
                message.contents.contents.filterIsInstance<Content.Text>().any { it.text == COUNT_PROMPT }
            })
            report.put("recoveredAnswerOverlapsCancelledPrefix", cancelledPartial.isNotEmpty() &&
                again.finalText().contains(cancelledPartial.take(40)))
            close(replay, "replayConversation")
            if (tokenCaps) {
                for (cap in listOf(8, 32)) {
                    val limited = created.createConversation(config(emptyList())); openConversations += limited
                    val (turn, record) = send(limited, "tokenCap$cap", COUNT_PROMPT, maxOutput = cap)
                    assertEquals("DONE", turn.terminalKind)
                    assertEquals(0, turn.toolCalls); assertEquals(0, turn.nonText)
                    assertFalse(turn.truncated); assertTrue(turn.nonEmptyDeltas > 0)
                    stats(limited, record)
                    val info = record.getJSONObject("benchmark")
                    val outputTokens = info.getInt("lastDecodeTokenCount")
                    assertTrue("Real output count must respect requested $cap", outputTokens in 1..cap)
                    assertTrue("Honest prompt token count required", info.getInt("lastPrefillTokenCount") > 0)
                    record.put("requestedOutputTokens", cap)
                    close(limited, "tokenCap${cap}Conversation")
                }
            }
            report.put("bodyPassed", true)
        } catch (failure: Throwable) {
            primary = failure
            report.put("failureClass", failure.javaClass.name).put("failureMessage", failure.message?.take(600) ?: JSONObject.NULL)
            throw failure
        } finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
                }
            }
            val uncertain = outstanding
            report.put("uncertainTerminal", uncertain != null)
            if (uncertain != null) {
                // Do not close, delete or reuse anything a native call may still own.
                report.put("containment", "root 120-second force-stop; conversations, engine and cache retained")
                    .put("outstandingRequest", uncertain.record()).put("openConversations", openConversations.size)
                phase("containmentRequired")
            } else {
                openConversations.toList().forEach { conversation -> cleanup { close(conversation, "cleanupConversation") } }
                cleanup {
                    if (engineInitialized && openConversations.isEmpty()) {
                        phase("engineClose")
                        val closeStart = SystemClock.elapsedRealtime()
                        engine?.close(); engineClosed = true
                        report.put("engineCloseMs", SystemClock.elapsedRealtime() - closeStart)
                    }
                }
                cleanup {
                    val files = cache.walkTopDown().filter { it.isFile }.toList()
                    report.put("cacheFiles", files.size).put("cacheBytes", files.sumOf { it.length() })
                    if (!engineInitialized || engineClosed) { assertTrue(cache.deleteRecursively()); report.put("cacheRemoved", true) }
                    else report.put("cacheRemoved", false)
                }
            }
            // The flag is read only when an Engine is constructed; restoring it cannot affect a live engine.
            ExperimentalFlags.enableBenchmark = benchmarkBefore
            cleanup { assertEquals("Staged inputs must be preserved", inputsBefore, inputSnapshot(modelsDir)) }
            cleanup {
                assertEquals("Original app preferences must be unchanged", originalPrefs,
                    target.getSharedPreferences("circle_custom", 0).all.mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value })
            }
            cleanup { assertFalse(rustWorkerListed()); assertEquals(0L, activeRust.get()) }
            report.put("engineClosed", engineClosed).put("totalMs", SystemClock.elapsedRealtime() - started)
                .put("workerIntegrationQualified", false).put("rollbackAfterCancelClaimed", false)
                .put("requiresJUnitAndHostLogPass", true)
            instrumentation.sendStatus(2, Bundle().apply { putString("ripple59LiteRtChatLifecycle", report.toString()) })
            cleanupFailure?.let { failure ->
                primary?.addSuppressed(failure) ?: throw AssertionError("LiteRT chat lifecycle cleanup failed", failure)
            }
        }
    }

    private fun assertCanonical(file: File) =
        assertEquals("Canonical path escape rejected: $file", file.absolutePath, file.canonicalPath)

    private fun verifiedFile(file: File, dir: File, pin: Pin): JSONObject {
        assertCanonical(file)
        assertEquals(dir.canonicalFile, file.canonicalFile.parentFile)
        assertTrue("Missing input $file", file.isFile && file.canRead())
        assertEquals("Wrong size for ${file.name}", pin.bytes, file.length())
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals("Wrong SHA-256 for ${file.name}", pin.sha256, sha)
        return JSONObject().put("name", file.name).put("bytes", file.length()).put("sha256", sha)
    }

    private fun inputSnapshot(dir: File): List<String> =
        dir.listFiles()!!.map { "${it.name}:${it.isFile}:${it.length()}:${it.lastModified()}" }.sorted()

    private fun mappedLibraries(): List<String> = File("/proc/self/maps").readLines()
        .mapNotNull { line -> line.substringAfter(" /", "").takeIf { it.endsWith(".so") }?.let { "/$it" } }
        .filter { path -> path.endsWith("/liblitertlm_jni.so") || NATIVE_PINS.keys.any { path.endsWith("/$it") } }
        .distinct().take(32)

    private companion object {
        const val SDK_VERSION = "0.18.0"
        const val SDK_COORDINATE = "com.google.ai.edge.litertlm:litertlm-android:0.18.0"
        const val MAX_OUTPUT_TOKENS = 64
        const val COUNT_MAX_OUTPUT_TOKENS = 512
        const val MAX_COLLECTED_CHARS = 8_000
        const val FIRST_DELTA_WAIT_MS = 45_000L
        const val TERMINAL_WAIT_MS = 30_000L
        const val LATE_EVENT_WINDOW_MS = 300L
        const val GEMMA_SM8750 = "gemma-4-E2B-it_qualcomm_sm8750.litertlm"
        const val STORED = "STORED"
        const val PARCEL = "CEDAR-714|Boise|510|amber"
        const val REMEMBER_PROMPT = "Remember these synthetic parcel fields for this chat: code CEDAR-714; destination Boise; budget 510; label amber. Reply only with STORED."
        const val RECALL_PROMPT = "For the parcel I gave you earlier in this chat, return only code|city|budget|color."
        const val COUNT_PROMPT = "Count from 1 to 400, writing each number on its own line, without skipping any number."
        val GEMMA_PIN = Pin(3_016_294_400L, "41dd675fbe735b6029012b5576a5716bac614fd8156de0128db4c9dff3cebd4e")
        val MINIMAL_NATIVE = setOf("libLiteRtDispatch_Qualcomm.so", "libQnnHtp.so", "libQnnSystem.so", "libQnnHtpV79Stub.so", "libQnnHtpV79Skel.so")
        // The eight packaged NPU members required by the app-UID proof (GCS dispatch + QAIRT 2.49.0.260730).
        val NATIVE_PINS = mapOf(
            "libLiteRtDispatch_Qualcomm.so" to Pin(691_040L, "2b39ecf83cc15dd492a4cc0ac8d619582a6ff6a08950ee80625fa63b6c9cc445"),
            "libQnnHtp.so" to Pin(3_786_064L, "a09b3af28342331b3ec9e57ecbe42bfe54a5fff37c4323ce5685c395ae3ee604"),
            "libQnnHtpPrepare.so" to Pin(79_343_040L, "db0a4c4811fe0947f6f237978190cbaf4cea8fa8bd607ea14fda67d375403c9e"),
            "libQnnHtpV79Stub.so" to Pin(771_928L, "2f61eb5be87b72878e7c2f66ec1967ce34abaa4e6ff25eadcef9212b958cbcbb"),
            "libQnnIr.so" to Pin(1_944_376L, "daf035816a0c63917519012c7f833693e71c76da9cd2e4836755f669c96a0db9"),
            "libQnnSaver.so" to Pin(809_832L, "8344c8f8c65a0d36a99caa551fba16bf7de8b92a7d5b43cf33958419a8ef6271"),
            "libQnnSystem.so" to Pin(4_072_160L, "536201ed918f4066f9ef35671198c072faf9ef04af24545f5fae0fc79aa05baa"),
            "libQnnHtpV79Skel.so" to Pin(12_038_356L, "a2e4f67567a6484b20de557809dd5c1f6dfe9af658a820cd351bcfa7a6b26777"))
    }
}
