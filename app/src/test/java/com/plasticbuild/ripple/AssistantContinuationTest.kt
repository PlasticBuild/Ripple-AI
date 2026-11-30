package com.plasticbuild.ripple

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter

class AssistantContinuationTest {
    private suspend fun terminal(reason: AssistantCompletionReason) {
        checkNotNull(currentCoroutineContext()[AssistantCompletionCapture]).record(reason)
    }

    @Test fun onlyExplicitTypedLengthIsPermissionToContinue() {
        assertEquals(AssistantCompletionReason.OUTPUT_LIMIT, AssistantCompletionReason.fromWorker("length"))
        assertEquals(AssistantCompletionReason.OUTPUT_LIMIT, AssistantCompletionReason.fromOpenAi("length"))
        for (value in listOf("unknown", "timeout", "context_limit", "content_filter", "max_tokens", "LENGTH", "")) {
            assertEquals(AssistantCompletionReason.UNKNOWN, AssistantCompletionReason.fromWorker(value))
            assertEquals(AssistantCompletionReason.UNKNOWN, AssistantCompletionReason.fromOpenAi(value))
        }
        val capture = AssistantCompletionCapture()
        capture.record(AssistantCompletionReason.OUTPUT_LIMIT)
        capture.record(AssistantCompletionReason.COMPLETED)
        capture.record(AssistantCompletionReason.OUTPUT_LIMIT)
        assertEquals(AssistantCompletionReason.UNKNOWN, capture.reason)
    }

    @Test fun genuineSegmentsStreamInOrderWithoutAnAggregateCharacterCap() = runBlocking {
        val first = "First requested section. ".repeat(20)
        val second = "The remaining requested section is complete."
        val published = StringBuilder(); var calls = 0
        val turn = AssistantTurnCompletion()
        val answer = withContext(turn) {
            AssistantContinuation.run(true, 10_000, { published.append(it) }) { accepted, delta ->
                calls++
                if (calls == 1) {
                    assertEquals("", accepted)
                    delta(first.take(12)); assertTrue(published.isNotEmpty())
                    delta(first.drop(12)); terminal(AssistantCompletionReason.OUTPUT_LIMIT); first
                } else {
                    assertEquals(first, accepted)
                    delta(second); terminal(AssistantCompletionReason.COMPLETED); second
                }
            }
        }
        assertEquals(first + second, answer)
        assertEquals(answer, published.toString()); assertTrue(answer.length > 300)
        assertEquals(2, calls); assertNull(turn.pause)
    }

    @Test fun unknownInitialFinishAndOrdinaryStopNeverCauseAnotherRequest() = runBlocking {
        for (reason in listOf(AssistantCompletionReason.UNKNOWN, AssistantCompletionReason.COMPLETED)) {
            var calls = 0
            val answer = AssistantContinuation.run(true, 10_000, {}) { _, delta ->
                calls++; delta("A complete-looking answer."); terminal(reason); "A complete-looking answer."
            }
            assertEquals(1, calls); assertEquals("A complete-looking answer.", answer)
        }
    }

    @Test fun errorIsNotRetriedAndAcceptedPartialIsExplicitlyIncomplete() = runBlocking {
        val turn = AssistantTurnCompletion(); var calls = 0
        val answer = withContext(turn) {
            AssistantContinuation.run(true, 10_000, {}) { _, delta ->
                if (++calls == 1) { delta("Accepted partial. "); terminal(AssistantCompletionReason.OUTPUT_LIMIT); "Accepted partial. " }
                else throw IOException("Synthetic resource refusal")
            }
        }
        assertEquals("Accepted partial. ", answer); assertEquals(2, calls)
        assertEquals(AssistantContinuationPause.REQUEST_LIMIT, turn.pause)
        calls = 0
        val failed = runCatching { AssistantContinuation.run(true, 10_000, {}) { _, _ ->
            calls++; throw IOException("Synthetic first request error")
        } }.exceptionOrNull()
        assertTrue(failed is IOException); assertEquals(1, calls)
    }

    @Test fun repeatedSegmentIsWithheldAndStopsInsteadOfDuplicatingTheParagraph() = runBlocking {
        val paragraph = "The first requested section is already accepted. "
        val shown = StringBuilder(); val turn = AssistantTurnCompletion(); var calls = 0
        val result = withContext(turn) {
            AssistantContinuation.run(true, 10_000, { shown.append(it) }) { _, delta ->
                calls++; paragraph.chunked(3).forEach(delta)
                terminal(AssistantCompletionReason.OUTPUT_LIMIT); paragraph
            }
        }
        assertEquals(2, calls); assertEquals(paragraph, result); assertEquals(paragraph, shown.toString())
        assertEquals(AssistantContinuationPause.NO_PROGRESS, turn.pause)
    }

    @Test fun workCountAndAbsoluteDeadlineDoNotResetAtTheNextSegment() = runBlocking {
        val turn = AssistantTurnCompletion(); var calls = 0
        val result = withContext(turn) {
            AssistantContinuation.run(true, 10_000, {}, maxSegments = 2) { _, delta ->
                val text = if (++calls == 1) "First. " else "Second. "
                delta(text); terminal(AssistantCompletionReason.OUTPUT_LIMIT); text
            }
        }
        assertEquals("First. Second. ", result); assertEquals(2, calls)
        assertEquals(AssistantContinuationPause.WORK_LIMIT, turn.pause)
        var clock = 1_000L; calls = 0
        val deadline = AssistantTurnCompletion()
        withContext(deadline) {
            AssistantContinuation.run(true, 100, {}, now = { clock }) { _, delta ->
                calls++; delta("Kept. "); terminal(AssistantCompletionReason.OUTPUT_LIMIT)
                clock += 101; "Kept. "
            }
        }
        assertEquals(1, calls); assertEquals(AssistantContinuationPause.WORK_LIMIT, deadline.pause)
    }

    @Test fun capturedBudgetAndRouteAreTheSameAcrossSegments() = runBlocking {
        val budget = LocalInferenceBudget(123, 10_000)
        var route: AssistantContinuationRoute? = null; var calls = 0
        withContext(budget) {
            AssistantContinuation.run(true, 10_000, {}) { _, delta ->
                assertSame(budget, currentCoroutineContext()[LocalInferenceBudget])
                val activeRoute = currentCoroutineContext()[AssistantContinuationRoute]
                if (route == null) route = activeRoute else assertSame(route, activeRoute)
                val text = if (++calls == 1) "One. " else "Two. "
                delta(text); terminal(if (calls == 1) AssistantCompletionReason.OUTPUT_LIMIT else AssistantCompletionReason.COMPLETED); text
            }
        }
        assertEquals(2, calls)
    }

    @Test fun failedPrimaryFallbackClearsOnlyExecutionIdentity() {
        val state = AssistantContinuationRoute()
        val history = listOf(LumoMessage("user", "Original request"))
        state.preparedHistory = history
        state.concrete = RustInferenceWorkerModel(RustInferenceWorkerProfile.BONSAI2_4B,
            "/data/model.gguf", "/data/projector.gguf", "/data/assets", RustInferenceWorkerBackend.VULKAN)
        state.backend = RustInferenceWorkerBackend.VULKAN
        state.provider = LocalNpuProvider.GENIEX
        state.cache = RustInferenceWorkerCache.DENSE
        state.resetFailedPrimaryForFallback()
        assertSame(history, state.preparedHistory)
        assertNull(state.concrete)
        assertNull(state.backend)
        assertNull(state.provider)
        assertNull(state.cache)
        assertEquals(AssistantContinuation.CONTINUE,
            AssistantContinuation.history(history, "Accepted partial answer").last().displayText)
    }

    @Test fun unsupportedMediaReplayStopsAfterOneActualLengthResult() = runBlocking {
        var calls = 0; val turn = AssistantTurnCompletion()
        withContext(turn) { AssistantContinuation.run(false, 10_000, {}) { _, delta ->
            calls++; delta("Partial image answer."); terminal(AssistantCompletionReason.OUTPUT_LIMIT); "Partial image answer."
        } }
        assertEquals(1, calls); assertEquals(AssistantContinuationPause.MEDIA_SCOPE, turn.pause)
    }

    @Test fun stopBetweenSegmentsAndLateCallbacksCannotRestartOrPublish() = runBlocking {
        var calls = 0; val shown = StringBuilder(); var late: ((String) -> Unit)? = null
        val owner = launch {
            AssistantContinuation.run(true, 10_000, { shown.append(it) }) { _, delta ->
                calls++; late = delta; delta("Accepted. "); terminal(AssistantCompletionReason.OUTPUT_LIMIT)
                currentCoroutineContext().cancel(CancellationException("Synthetic Stop before continuation dispatch"))
                "Accepted. "
            }
        }
        owner.join()
        assertEquals(1, calls)
        assertTrue(runCatching { late!!.invoke("LATE") }.exceptionOrNull() is CancellationException)
        assertFalse(shown.contains("LATE"))
    }

    @Test fun continuationHistoryPreservesTheExactOriginalAndNeverMutatesIt() {
        val original = listOf(LumoMessage("user", "Original full task"), LumoMessage("assistant", "Earlier reply"),
            LumoMessage("user", "Every requested detail"))
        val copy = original.toList()
        val next = AssistantContinuation.history(original, "Accepted output")
        assertEquals(copy, original); assertEquals(original, next.take(original.size))
        assertEquals("Accepted output", next[next.lastIndex - 1].text)
        assertEquals(AssistantContinuation.CONTINUE, next.last().text)
        assertSame(original, AssistantContinuation.history(original, ""))
    }

    @Test fun incompleteMetadataRoundTripsWithoutPersistingThePrivateContinuationPrompt() {
        val state = ChatRequestState(phase = RequestPhase.FAILED, continuationPause = AssistantContinuationPause.WORK_LIMIT)
        val json = StringWriter().also { output -> JsonWriter(output).use { ChatRequestCodec.write(it, state) } }.toString()
        assertEquals(state, JsonReader(StringReader(json)).use(ChatRequestCodec::read))
        assertFalse(json.contains(AssistantContinuation.CONTINUE)); assertFalse(json.contains("Accepted output"))
        val old = state.copy(continuationPause = null)
        val oldJson = StringWriter().also { output -> JsonWriter(output).use { ChatRequestCodec.write(it, old) } }.toString()
        assertEquals(old, JsonReader(StringReader(oldJson)).use(ChatRequestCodec::read))
        assertFalse(oldJson.contains("continuationPause"))
    }
}
