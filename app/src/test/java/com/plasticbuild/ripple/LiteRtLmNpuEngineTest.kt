package com.plasticbuild.ripple

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

private const val LITERT_DIRECTORY = "/owned/local-vision/${LiteRtNpuPolicy.DIRECTORY}"
private fun liteRtModel() = RustInferenceWorkerModel(RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750,
    "$LITERT_DIRECTORY/${LiteRtNpuPolicy.FILE}", "", LITERT_DIRECTORY, RustInferenceWorkerBackend.QUALCOMM_NPU)
private fun liteRtRequest(vararg turns: Pair<RustInferenceWorkerRole, String>, max: Int = 64) = liteRtModel().let {
    RustInferenceWorkerRequest(it.profile, it.model, "", it.originalAssets, "literal system",
        turns.map { (role, text) -> RustInferenceWorkerMessage(role, text) }, maxOutputTokens = max,
        sampler = RustInferenceWorkerSampler(presencePenalty = 0f), backend = it.backend)
}
private fun ask(text: String = "public question", max: Int = 64) = liteRtRequest(RustInferenceWorkerRole.USER to text, max = max)

/** Fake SDK: callbacks run synchronously inside send unless a test drives them from another thread. */
private class FakeConversation(val system: String, val history: List<RustInferenceWorkerMessage>, val max: Int) : LiteRtLmConversationSession {
    val events: MutableList<String> = Collections.synchronizedList(ArrayList())
    @Volatile var sent: String? = null
    @Volatile var sink: LiteRtLmEvents? = null
    var script: (LiteRtLmEvents) -> Unit = { it.chunk(LiteRtLmChunk("public ")); it.chunk(LiteRtLmChunk("answer")); it.done() }
    var counts: LiteRtLmCounts? = LiteRtLmCounts(12, 2)
    var sendFailure: RuntimeException? = null
    var onCancel: (LiteRtLmEvents) -> Unit = {}
    override fun send(user: String, events: LiteRtLmEvents) {
        this.events += "send"; sent = user
        sendFailure?.let { throw it }
        sink = events; script(events)
    }
    override fun cancel() { events += "cancel"; onCancel(requireNotNull(sink)) }
    override fun counts(): LiteRtLmCounts { events += "counts"; return counts ?: throw IllegalStateException("benchmark is not enabled") }
    override fun close() { events += "close" }
}

private class FakeSdk : LiteRtLmRuntime, LiteRtLmEngineSession {
    val events = ArrayList<String>()
    val conversations = ArrayList<FakeConversation>()
    var configure: (FakeConversation) -> Unit = {}
    var insideInitialize: () -> Unit = {}
    override fun initialize(model: String, nativeLibraryDir: String, cacheDir: String): LiteRtLmEngineSession {
        events += "initialize:$model:$nativeLibraryDir:$cacheDir"; insideInitialize(); return this
    }
    override fun conversation(system: String, history: List<RustInferenceWorkerMessage>, maxOutputTokens: Int): LiteRtLmConversationSession =
        FakeConversation(system, history, maxOutputTokens).also { configure(it); conversations += it; events += "conversation" }
}

private class LiteRtFixture {
    val sdk = FakeSdk()
    val events = ArrayList<String>()
    val pieces: MutableList<Pair<Int, String>> = Collections.synchronizedList(ArrayList())
    val firstPiece = CountDownLatch(1)
    @Volatile var accept = true
    val engine = LiteRtLmNpuEngine(verify = { _, current -> events += "verify"; current() },
        runtime = { events += "runtime"; sdk }, nativeLibraryDir = { "/apk/lib/arm64" },
        cacheDir = { "/cache/litert-npu/7" }, waitSliceMs = 5L)
    fun prepare(id: Long = 1) = engine.prepare(id, liteRtModel()) {}
    fun generate(request: RustInferenceWorkerRequest, id: Long = 2, current: () -> Unit = {}) =
        engine.generate(id, request, current) { channel, bytes ->
            pieces += channel to RustInferenceWorkerProtocol.text(bytes); firstPiece.countDown(); accept
        }
}

class LiteRtLmNpuEngineTest {
    @Test fun preparesOnceAndStreamsExactAnswerWithUnknownFinishAndMandatoryBenchmarkCounts() {
        val f = LiteRtFixture(); f.prepare(); f.prepare(3)
        assertEquals(listOf("verify", "runtime"), f.events)
        assertEquals(listOf("initialize:${liteRtModel().model}:/apk/lib/arm64:/cache/litert-npu/7"), f.sdk.events)
        assertEquals(LocalNpuProvider.LITERT_LM, f.engine.provider)
        val result = f.generate(ask())
        assertEquals("public answer", result.text); assertEquals("", result.thinking)
        assertEquals(LiteRtNpuPolicy.FINISH_REASON, result.finishReason)
        assertEquals(12, result.promptTokens); assertEquals(2, result.outputTokens); assertFalse(result.needsReload)
        assertEquals(listOf(0 to "public ", 0 to "answer"), f.pieces)
        val conversation = f.sdk.conversations.single()
        assertEquals("literal system", conversation.system); assertTrue(conversation.history.isEmpty()); assertEquals(64, conversation.max)
        assertEquals("public question", conversation.sent)
        assertEquals(listOf("send", "counts", "close"), conversation.events)
        assertTrue(f.engine.touched); assertFalse(f.engine.poisoned)
    }

    @Test fun everyRequestReplaysOnlyAcceptedHistoryInAFreshConversation() {
        val f = LiteRtFixture(); f.prepare()
        f.generate(liteRtRequest(RustInferenceWorkerRole.USER to "remember CEDAR-714", RustInferenceWorkerRole.ASSISTANT to "STORED",
            RustInferenceWorkerRole.USER to "recall"))
        f.generate(liteRtRequest(RustInferenceWorkerRole.USER to "remember CEDAR-714", RustInferenceWorkerRole.ASSISTANT to "STORED",
            RustInferenceWorkerRole.USER to "recall", RustInferenceWorkerRole.ASSISTANT to "public answer",
            RustInferenceWorkerRole.USER to "again"), id = 3)
        val (first, second) = f.sdk.conversations
        assertNotSame(first, second)
        assertEquals(listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "remember CEDAR-714"),
            RustInferenceWorkerMessage(RustInferenceWorkerRole.ASSISTANT, "STORED")), first.history)
        assertEquals("recall", first.sent)
        assertEquals(4, second.history.size); assertEquals("again", second.sent)
        assertEquals(listOf("send", "counts", "close"), first.events)
        assertEquals(listOf("send", "counts", "close"), second.events)
    }

    @Test fun reasoningChannelStaysSeparateAndIsNeverInvented() {
        val f = LiteRtFixture(); f.prepare()
        f.sdk.configure = { it.script = { events ->
            events.chunk(LiteRtLmChunk("", mapOf("thought" to "plan")))
            events.chunk(LiteRtLmChunk("answer")); events.done()
        } }
        val result = f.generate(ask())
        assertEquals("answer", result.text); assertEquals("plan", result.thinking)
        assertEquals(listOf(1 to "plan", 0 to "answer"), f.pieces)
        f.sdk.configure = {}
        assertEquals("", f.generate(ask(), id = 3).thinking)
    }

    @Test fun toolCallsAndNonTextContentAreRefusedPoisonAndNeverClose() {
        for (chunk in listOf(LiteRtLmChunk("", toolCalls = 1), LiteRtLmChunk("", nonText = 1))) {
            val f = LiteRtFixture(); f.prepare()
            f.sdk.configure = { it.script = { events -> events.chunk(chunk); events.chunk(LiteRtLmChunk("after")); events.done() } }
            val failure = assertThrows(LiteRtLmNpuFailure::class.java) { f.generate(ask()) }
            assertEquals(if (chunk.toolCalls != 0) LiteRtLmNpuFailure.Reason.TOOL_CALL else LiteRtLmNpuFailure.Reason.NON_TEXT, failure.reason)
            assertTrue(f.pieces.isEmpty())
            assertEquals(listOf("send"), f.sdk.conversations.single().events)
            assertTrue(f.engine.poisoned)
            assertThrows(IllegalStateException::class.java) { f.generate(ask(), id = 3) }
            assertThrows(IllegalStateException::class.java) { f.prepare(4) }
        }
    }

    @Test fun cancelRequestsTheSdkTerminalButNeverClosesReusesOrCompletes() {
        val f = LiteRtFixture(); f.prepare()
        f.sdk.configure = { conversation ->
            conversation.script = { events -> events.chunk(LiteRtLmChunk("1\n2\n")) } // No terminal until cancelled.
            conversation.onCancel = { events -> events.failed(cancelled = true) }
        }
        var failure: Throwable? = null
        val worker = Thread { try { f.generate(ask("Count from 1 to 400.", max = 512)) } catch (t: Throwable) { failure = t } }
        worker.start()
        assertTrue(f.firstPiece.await(5, TimeUnit.SECONDS))
        assertFalse(f.engine.cancel(99))
        assertTrue(f.engine.cancel(2))
        worker.join(5_000); assertFalse(worker.isAlive)
        assertTrue(failure is IllegalStateException)
        assertTrue(f.engine.poisoned)
        val conversation = f.sdk.conversations.single()
        assertEquals(listOf("send", "cancel"), conversation.events.toList())
        // Late SDK events after the owning request ended are dropped; nothing reaches the Service.
        requireNotNull(conversation.sink).chunk(LiteRtLmChunk("late")); requireNotNull(conversation.sink).done()
        assertEquals(listOf(0 to "1\n2\n"), f.pieces.toList())
        assertFalse(f.engine.cancel(2))
        assertThrows(IllegalStateException::class.java) { f.generate(ask(), id = 3) }
    }

    @Test fun cancellationWinningNativeAdmissionPreventsSendCountsAndClose() {
        for (boundary in listOf("send", "counts", "close")) {
            val f = LiteRtFixture(); f.prepare()
            val atBoundary = CountDownLatch(1)
            val resumeOwner = CountDownLatch(1)
            val gated = AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    f.generate(ask(), current = {
                        val conversation = f.sdk.conversations.singleOrNull()
                        val ready = conversation != null && when (boundary) {
                            "send" -> conversation.sent == null
                            "counts" -> conversation.sent != null && !conversation.events.contains("counts")
                            else -> conversation.events.contains("counts") && !conversation.events.contains("close")
                        }
                        if (ready && gated.compareAndSet(false, true)) {
                            // Pause after the outer ownership check, before the native-call lock is acquired.
                            atBoundary.countDown()
                            check(resumeOwner.await(5, TimeUnit.SECONDS))
                        }
                    })
                } catch (caught: Throwable) { failure.set(caught) }
            }
            worker.start()
            try {
                assertTrue("Owner must reach $boundary admission", atBoundary.await(5, TimeUnit.SECONDS))
                assertTrue(f.engine.cancel(2))
            } finally {
                resumeOwner.countDown()
                worker.join(5_000)
            }
            assertFalse("Owner must retire after cancellation before $boundary", worker.isAlive)
            assertTrue(failure.get() is IllegalStateException)
            assertTrue(f.engine.poisoned)
            val expected = when (boundary) {
                "send" -> emptyList()
                "counts" -> listOf("send", "cancel")
                else -> listOf("send", "counts", "cancel")
            }
            assertEquals("No native call may follow cancellation before $boundary", expected,
                f.sdk.conversations.single().events.toList())
            assertFalse(f.engine.cancel(2))
        }
    }

    @Test fun duplicateTerminalsAndStaleCallbacksFromAnEarlierConversationAreDropped() {
        val f = LiteRtFixture(); f.prepare()
        f.sdk.configure = { it.script = { events ->
            events.chunk(LiteRtLmChunk("a")); events.done(); events.done(); events.chunk(LiteRtLmChunk("late")); events.failed(false)
        } }
        assertEquals("a", f.generate(ask()).text)
        val earlier = requireNotNull(f.sdk.conversations.single().sink)
        f.sdk.configure = { it.script = { events ->
            earlier.chunk(LiteRtLmChunk("stale")); earlier.done(); earlier.failed(true)
            events.chunk(LiteRtLmChunk("fresh")); events.done()
        } }
        assertEquals("fresh", f.generate(ask(), id = 3).text)
        assertEquals(listOf(0 to "a", 0 to "fresh"), f.pieces)
        assertFalse(f.engine.poisoned)
    }

    @Test fun anUncertainTerminalOrUncertainSendPoisonsWithoutAnotherNativeCall() {
        val waiting = LiteRtFixture(); waiting.prepare()
        waiting.sdk.configure = { it.script = { events -> events.chunk(LiteRtLmChunk("partial")) } }
        // The Service deadline/owner check fails while no terminal has arrived.
        assertThrows(IllegalStateException::class.java) {
            waiting.generate(ask(), current = { if (waiting.sdk.conversations.firstOrNull()?.sent != null) error("deadline") })
        }
        assertEquals(listOf("send"), waiting.sdk.conversations.single().events)
        assertTrue(waiting.engine.poisoned)

        val rejected = LiteRtFixture(); rejected.prepare()
        rejected.sdk.configure = { it.sendFailure = IllegalStateException("jni") }
        assertThrows(IllegalStateException::class.java) { rejected.generate(ask()) }
        assertEquals(listOf("send"), rejected.sdk.conversations.single().events)
        assertTrue(rejected.engine.poisoned)

        val errored = LiteRtFixture(); errored.prepare()
        errored.sdk.configure = { it.script = { events -> events.chunk(LiteRtLmChunk("x")); events.failed(false) } }
        assertEquals(LiteRtLmNpuFailure.Reason.TERMINAL_ERROR, assertThrows(LiteRtLmNpuFailure::class.java) { errored.generate(ask()) }.reason)
        assertEquals(listOf("send"), errored.sdk.conversations.single().events)
    }

    @Test fun benchmarkCountsAreMandatoryBoundedAndConsistent() {
        val unavailable = LiteRtFixture(); unavailable.prepare()
        unavailable.sdk.configure = { it.counts = null }
        assertEquals(LiteRtLmNpuFailure.Reason.COUNTS_UNAVAILABLE,
            assertThrows(LiteRtLmNpuFailure::class.java) { unavailable.generate(ask()) }.reason)
        assertEquals(listOf("send", "counts"), unavailable.sdk.conversations.single().events)
        assertTrue(unavailable.engine.poisoned)
        for (counts in listOf(LiteRtLmCounts(0, 2), LiteRtLmCounts(LiteRtNpuPolicy.MAX_PROMPT_TOKENS + 1, 2),
            LiteRtLmCounts(12, 65), LiteRtLmCounts(12, -1), LiteRtLmCounts(12, 0))) {
            val f = LiteRtFixture(); f.prepare()
            f.sdk.configure = { it.counts = counts }
            assertEquals(LiteRtLmNpuFailure.Reason.COUNTS_INVALID, assertThrows(LiteRtLmNpuFailure::class.java) { f.generate(ask()) }.reason)
            assertFalse(f.sdk.conversations.single().events.contains("close"))
            assertTrue(f.engine.poisoned)
        }
        val empty = LiteRtFixture(); empty.prepare()
        empty.sdk.configure = { it.counts = LiteRtLmCounts(9, 0); it.script = { events -> events.done() } }
        assertEquals(0, empty.generate(ask()).outputTokens)
    }

    @Test fun serviceRefusalAndOversizedStreamsPoison() {
        val refused = LiteRtFixture(); refused.prepare(); refused.accept = false
        assertEquals(LiteRtLmNpuFailure.Reason.STREAM_REFUSED, assertThrows(LiteRtLmNpuFailure::class.java) { refused.generate(ask()) }.reason)
        assertTrue(refused.engine.poisoned)
        val huge = LiteRtFixture(); huge.prepare()
        huge.sdk.configure = { it.script = { events ->
            events.chunk(LiteRtLmChunk("x".repeat(RustInferenceWorkerProtocol.MAX_RESPONSE_BYTES))); events.chunk(LiteRtLmChunk("y")); events.done()
        } }
        assertEquals(LiteRtLmNpuFailure.Reason.RESPONSE_TOO_LONG, assertThrows(LiteRtLmNpuFailure::class.java) { huge.generate(ask()) }.reason)
    }

    @Test fun longUnicodeChunksStayCompleteBoundedAndByteExact() {
        val f = LiteRtFixture(); f.prepare()
        val text = "é😀".repeat(4000)
        f.sdk.configure = { it.counts = LiteRtLmCounts(12, 64); it.script = { events -> events.chunk(LiteRtLmChunk(text)); events.done() } }
        val result = f.generate(ask())
        assertEquals(text, result.text)
        assertTrue(f.pieces.size > 1)
        assertTrue(f.pieces.all { (channel, piece) -> channel == 0 && RustInferenceWorkerProtocol.utf8(piece).size in 1..RustInferenceWorkerProtocol.MAX_PIECE_BYTES })
        assertEquals(text, f.pieces.joinToString("") { it.second })
    }

    @Test fun cancellationDuringInitializeCannotBecomeReadyAndInvalidRequestsNeverReachTheSdk() {
        val f = LiteRtFixture()
        f.sdk.insideInitialize = { assertFalse(f.engine.cancel(2)); assertTrue(f.engine.cancel(1)) }
        assertThrows(IllegalStateException::class.java) { f.prepare() }
        assertTrue(f.engine.touched); assertTrue(f.engine.poisoned)
        assertThrows(IllegalStateException::class.java) { f.prepare(3) }

        for (bad in listOf(ask().copy(enableThinking = true), ask(max = LiteRtNpuPolicy.MAX_OUTPUT_TOKENS + 1),
            ask().copy(model = "$LITERT_DIRECTORY/other.litertlm"), ask().copy(profile = RustInferenceWorkerProfile.QWEN35_TEXT))) {
            val fresh = LiteRtFixture(); fresh.prepare()
            assertThrows(IllegalArgumentException::class.java) { fresh.generate(bad) }
            assertTrue(fresh.sdk.conversations.isEmpty())
        }
        val unprepared = LiteRtFixture()
        assertThrows(IllegalStateException::class.java) { unprepared.generate(ask()) }
        assertTrue(unprepared.sdk.events.isEmpty())
    }
}
