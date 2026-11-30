package com.plasticbuild.ripple

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantPdfJobsTest {
    private fun ticket(tool: String? = null) = AssistantPdfJobs.Ticket("synthetic", JSONObject().apply {
        if (tool != null) put("steps", JSONArray().put(JSONObject().put("tool", tool)))
    }, listOf(AssistantPdfJobServer.Input("input.txt", "text/plain", "synthetic input".toByteArray())), {})
    @Test fun UploadAcknowledgmentAloneDoesNotPublishAndExactOwnedRedirectIsRequired() {
        val ticket = ticket()
        val data = "synthetic result".toByteArray()
        ticket.pendingOutputs(listOf(AssistantPdfJobServer.Output("result.txt", "text/plain", data)))
        assertArrayEquals(ByteArray(data.size), data)
        assertFalse(ticket.result.isCompleted)
        assertTrue(ticket.browserReturned(Uri.parse(ticket.returnUrl)))
        assertTrue(ticket.result.isCompleted && !ticket.result.isCancelled)
        assertFalse(ticket.browserReturned(Uri.parse(ticket.returnUrl)))
        ticket.retire()
    }
    @Test fun MissingOrDifferentRedirectDiscardsPendingOutputs() {
        listOf<Uri?>(null, Uri.parse("ripplejob" + "a".repeat(32) + "://result?nonce=" + "b".repeat(64))).forEach { value ->
            val ticket = ticket()
            ticket.pendingOutputs(listOf(AssistantPdfJobServer.Output("result.txt", "text/plain", "synthetic".toByteArray())))
            assertFalse(ticket.browserReturned(value)); assertTrue(ticket.result.isCancelled)
            ticket.retire()
        }
    }
    @Test fun SuccessRedirectWithoutVerifiedOutputIsFailureAndRetirementErasesInput() {
        val ticket = ticket()
        assertFalse(ticket.browserReturned(Uri.parse(ticket.returnUrl))); assertTrue(ticket.result.isCancelled)
        ticket.retire(); assertTrue(ticket.inputs.single().bytes.all { it == 0.toByte() })
    }
    @Test fun WrongPdfHeaderAndUnsupportedMimeCannotBecomeResultAttachments() {
        listOf("application/pdf", "application/x-not-a-supported-document").forEach { mime ->
            val ticket = ticket()
            ticket.pendingOutputs(listOf(AssistantPdfJobServer.Output("result.pdf", mime, "not a pdf".toByteArray())))
            assertFalse(ticket.browserReturned(Uri.parse(ticket.returnUrl))); assertTrue(ticket.result.isCancelled)
            ticket.retire()
        }
    }
    @Test fun WebCancelNeverQualifiesForOnlineFallbackAndStillRequiresTheOwnedBrowserReturn() = runBlocking {
        listOf("convert-file", "word-to-pdf").forEach { tool ->
            val ticket = ticket(tool)
            ticket.fail(AssistantPdfJobServer.FailureReason.USER_CANCELLED)
            assertFalse(ticket.result.isCompleted)
            assertFalse(ticket.browserReturned(Uri.parse(ticket.returnUrl)))
            val failure = runCatching { ticket.result.await() }.exceptionOrNull()
            assertTrue(failure is AssistantPdfJobs.Canceled)
            assertFalse(failure is AssistantPdfJobs.LocalConversionUnavailable)
            ticket.retire()
        }
    }
    @Test fun EngineFailureRemainsEligibleForConversionFallbackOnly() = runBlocking {
        listOf("convert-file", "word-to-pdf").forEach { tool ->
            val ticket = ticket(tool)
            ticket.fail(AssistantPdfJobServer.FailureReason.ENGINE_FAILURE)
            assertFalse(ticket.result.isCompleted)
            assertFalse(ticket.browserReturned(Uri.parse(ticket.returnUrl)))
            val failure = runCatching { ticket.result.await() }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
            assertEquals(tool == "convert-file", failure is AssistantPdfJobs.LocalConversionUnavailable)
            assertFalse(failure is AssistantPdfJobs.Canceled)
            ticket.retire()
        }
    }
    @Test fun LateEngineCallbacksCannotTurnWebCancelIntoAnEligibleFailureOrVerifiedOutput() = runBlocking {
        val canceledTicket = ticket("convert-file")
        canceledTicket.fail(AssistantPdfJobServer.FailureReason.USER_CANCELLED)
        canceledTicket.fail(AssistantPdfJobServer.FailureReason.ENGINE_FAILURE)
        val bytes = "late result".toByteArray()
        canceledTicket.pendingOutputs(listOf(AssistantPdfJobServer.Output("late.txt", "text/plain", bytes)))
        assertArrayEquals(ByteArray(bytes.size), bytes)
        assertFalse(canceledTicket.browserReturned(Uri.parse(canceledTicket.returnUrl)))
        assertTrue(runCatching { canceledTicket.result.await() }.exceptionOrNull() is AssistantPdfJobs.Canceled)
        canceledTicket.retire()

        val disconnected = ticket("convert-file")
        disconnected.fail(AssistantPdfJobServer.FailureReason.USER_CANCELLED)
        disconnected.unavailable("The private browser connection ended.")
        assertTrue(runCatching { disconnected.result.await() }.exceptionOrNull() is AssistantPdfJobs.Canceled)
        disconnected.retire()
    }
    @Test fun CancelAndRetireCannotBeRevivedByLateEngineCallbacks() {
        val ticket = ticket(); ticket.cancel(); ticket.retire()
        ticket.pendingOutputs(listOf(AssistantPdfJobServer.Output("result.txt", "text/plain", "synthetic".toByteArray())))
        assertFalse(ticket.browserReturned(Uri.parse(ticket.returnUrl))); assertTrue(ticket.result.isCancelled)
    }

    @Test fun OwnedDeadlineBecomesVisibleCanceledFailureWithoutCancelingItsParentOrOfferingFallback() = runBlocking<Unit> {
        val pending = CompletableDeferred<String>()
        val failure = runCatching { AssistantPdfJobs.awaitOwnedResult(20) { pending.await() } }.exceptionOrNull()
        assertTrue(failure is AssistantPdfJobs.Canceled)
        assertFalse(failure is AssistantPdfJobs.LocalConversionUnavailable)
        assertFalse(failure is CancellationException)
        assertTrue(failure?.message.orEmpty().contains("timed out"))
        assertTrue(failure?.message.orEmpty().contains("original files are unchanged"))
        currentCoroutineContext().ensureActive()
        assertTrue(pending.isActive)
        pending.complete("late")
    }

    @Test fun ParentCancellationRemainsCancellationInsteadOfBecomingTimeoutOrFallback() = runBlocking {
        val pending = CompletableDeferred<String>()
        val entered = CompletableDeferred<Unit>()
        val observed = CompletableDeferred<Throwable>()
        val owner = async {
            try {
                AssistantPdfJobs.awaitOwnedResult(2_000) { entered.complete(Unit); pending.await() }
            } catch (failure: Throwable) {
                observed.complete(failure)
                throw failure
            }
        }
        withTimeout(2_000) { entered.await() }
        owner.cancel(CancellationException("owner retired"))
        owner.join()
        val failure = withTimeout(2_000) { observed.await() }
        assertTrue(failure is CancellationException)
        assertFalse(failure is AssistantPdfJobs.Canceled)
        assertFalse(failure is AssistantPdfJobs.LocalConversionUnavailable)
        currentCoroutineContext().ensureActive()
        assertTrue(pending.isActive)
        pending.cancel()
    }

    @Test fun NestedDeadlineIsNotMistakenForTheDocumentOwnerDeadline() = runBlocking {
        val pending = CompletableDeferred<String>()
        val failure = runCatching {
            AssistantPdfJobs.awaitOwnedResult(2_000) { withTimeout(20) { pending.await() } }
        }.exceptionOrNull()
        assertTrue(failure is TimeoutCancellationException)
        assertFalse(failure is AssistantPdfJobs.Canceled)
        assertFalse(failure is AssistantPdfJobs.LocalConversionUnavailable)
        currentCoroutineContext().ensureActive()
        assertTrue(pending.isActive)
        pending.cancel()
    }
}
