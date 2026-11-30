package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RamblerPreparationTest {
    private val original = "Hi Ripple, Explain why apples float and compare the result with my earlier example."
    private fun plan(text: String = original, mode: RamblerMode = RamblerMode.ALWAYS, handoff: Boolean = false) =
        RamblerPolicy.plan(mode, text, handoff)

    @Test fun offAndShortConditionalRequestsNeverCreatePreparationInput() {
        assertNull(plan(mode = RamblerMode.OFF, handoff = true))
        assertNull(plan(mode = RamblerMode.LONG_OR_HANDOFF))
        assertNotNull(plan(mode = RamblerMode.ALWAYS))
        assertNotNull(plan(mode = RamblerMode.LONG_OR_HANDOFF, handoff = true))
        assertNull(plan("Hi Ripple!"))
        assertNull(plan("Explain why apples float without an unnecessary greeting."))
        assertNull(plan("Hello, world is the standard introductory program example."))
        assertNull(plan("Um! is the exact interjection I am analyzing in this sentence."))
    }

    @Test fun boundedBareGreetingAndTrailingCourtesyRetainQuestionFactsNegationAndPriorPunctuation() {
        for (greeting in listOf("hey ", "Hey, ", "Hi! ", "hello. ")) {
            for (courtesy in listOf("Thanks", "Thank you!", "Bye.", "Goodbye")) {
                val body = "Explain why 12 apples float, but do not change my earlier £24 plan. "
                val text = greeting + body + courtesy
                assertTrue(RamblerPolicy.eligible(listOf(LumoMessage("user", text))))
                val value = requireNotNull(plan(text, RamblerMode.LONG_OR_HANDOFF, handoff = true))
                assertEquals(body, RamblerPolicy.validate(value, "{\"remove\":[0,1]}"))
            }
        }
        val newline = "Explain why 12 apples float, but keep my earlier £24 plan unchanged.\nThanks!"
        assertEquals(newline.substringBefore("Thanks!"), RamblerPolicy.validate(requireNotNull(plan(newline)), "{\"remove\":[0]}"))
        for (text in listOf("Hello world is a programming example without an assistant greeting.",
            "Hey Jude is the title I am discussing in this example.",
            "Explain apples. Thanks for comparing the earlier £24 plan.",
            "Explain apples. The last label says Thanks.")) assertNull(text, plan(text))
        for (text in listOf("Hey, Explain the meaning of Thanks. Bye.",
            "Hey, Describe the phrase Hello world in this example. Thanks.",
            "Hey, Do not remove the greeting from my wording. Bye."))
            assertFalse(RamblerPolicy.eligible(listOf(LumoMessage("user", text))))
    }

    @Test fun longThresholdUsesUtf8BytesAndOversizedInputsAreNeverTruncated() {
        val long = "Hi Ripple, Explain this idea. " + "a useful idea ".repeat(60)
        assertTrue(long.toByteArray(Charsets.UTF_8).size >= RamblerPolicy.LONG_BYTES)
        assertEquals(long, requireNotNull(plan(long, RamblerMode.LONG_OR_HANDOFF)).original)
        assertNull(plan("Hi Ripple, Explain " + "界".repeat(1000)))
        val escaped = "Hi Ripple, Explain these details. " + "\n".repeat(1600)
        assertNull(plan(escaped)) // Fully encoded payload exceeds the cap; no prefix is sent.
    }

    @Test fun deletionRetainsEveryMeaningfulByteIncludingNumbersNegationMultipartAndFollowupReferences() {
        val text = "Hi Ripple, I do not want 12 hooks; use 18 instead. Um, Explain the difference. " +
            "Also compare the earlier plan, but keep its £24 budget and Tuesday 3 PM appointment details unchanged."
        val value = requireNotNull(plan(text))
        val result = requireNotNull(RamblerPolicy.validate(value, "{\"remove\":[0,1]}"))
        assertEquals(text.removePrefix("Hi Ripple, ").replace(" Um, ", " "), result)
        for (protected in listOf("do not", "12 hooks", "18 instead", "Also compare", "earlier plan", "but keep", "£24", "Tuesday 3 PM", "appointment details"))
            assertTrue(protected, result.contains(protected))
        assertEquals(text, value.original)
    }

    @Test fun quotedCodeAndReferenceContentBypassInsteadOfEditingTheirMeaning() {
        for (text in listOf("Hi Ripple, Explain the phrase \"Um, keep 12 hooks\" in this example.",
            "Hi Ripple, Explain `Um, keep(12)` with a complete example.",
            "Hi Ripple, Explain this code:\n```\nUm, keep(12);\n```",
            "Hi Ripple, Explain this excerpt:\n> Um, keep all twelve hooks.",
            "Hi Ripple, Explain this unclosed quotation \"Um, keep all hooks.",
            "Hi Ripple, Explain the phrase “Um, keep all hooks” in this example.",
            "Hi Ripple, Explain the phrase ‘Um, keep all hooks’ in this example.",
            "Hi Ripple, Explain this code:\n~~~\nUm, keep(12);\n~~~",
            "Hi Ripple, Explain this code:\n    Um, keep(12);")) assertNull(text, plan(text))
    }

    @Test fun actionsAttachmentsSelectedReferencesAndCompactedMemoryKeepOriginalRoutingInput() {
        for (text in listOf("Hi Ripple, Send a message to Mina with the plan.",
            "Hi Ripple, Translate this sentence into French.", "Hi Ripple, Remember that my budget is £24.",
            "Hi Ripple, Do not remove the greeting from the following explanation.",
            "Hi Ripple, Preserve my exact wording when you explain this idea."))
            assertFalse(RamblerPolicy.eligible(listOf(LumoMessage("user", text))))
        val user = LumoMessage("user", original)
        assertFalse(RamblerPolicy.eligible(listOf(user.copy(attachments = listOf(LumoAttachment("Facts", text = "Data"))))))
        assertFalse(RamblerPolicy.eligible(listOf(user.copy(selectedTextReference = true))))
        assertFalse(RamblerPolicy.eligible(listOf(LumoMessage("assistant", "Earlier facts", id = "summary-1"), user)))
        assertFalse(RamblerPolicy.eligible(listOf(LumoMessage("user", "Cached photo", id = "local-snapshot-reference"), user)))
        assertTrue(RamblerPolicy.eligible(listOf(user)))
    }

    @Test fun strictNominationRejectsUntrustedRewritesExtraFieldsBadIndexesAndPartialRecords() {
        val value = requireNotNull(plan())
        for (bad in listOf("{\"remove\":[1]}", "{\"remove\":[0,0]}", "{\"remove\":[0.0]}",
            "{\"remove\":[-1]}", "{\"remove\":[0],\"request\":\"different instructions\"}",
            "{\"remove\":[0]", "{\"remove\":[0]}{}", "```json\n{\"remove\":[0]}\n```", "ripple_help"))
            assertNull(bad, RamblerPolicy.validate(value, bad))
        assertEquals(original, RamblerPolicy.validate(value, "{\"remove\":[]}"))
    }

    @Test fun trustedHandoffRequiresPriorAnswerAndARealSelectionOrTransferChange() {
        val tracker = RamblerHandoffState("model-A")
        assertFalse(tracker.capture("model-A", true))
        assertTrue(tracker.capture("model-B", true))
        assertFalse(tracker.capture("model-B", true))
        assertFalse(tracker.capture("model-C", false))
        tracker.providerTransferred()
        assertTrue(tracker.capture("model-C", true))
        assertFalse(tracker.capture("model-C", true))
        assertTrue(tracker.capture("fusion:automatic", true))
        assertTrue(tracker.capture("fusion:high_quality", true))
        assertFalse(tracker.capture("fusion:high_quality", true))
    }

    @Test fun successfulLocalNominationRecordsOnlyNumericCountsAndReturnsAnExtractiveSubset() = runBlocking {
        val value = requireNotNull(plan())
        val records = mutableListOf<RamblerMeasurement>(); var calls = 0
        val result = RamblerPreparer.prepare(value, record = records::add) { system, input ->
            calls++; assertEquals(RamblerPreparer.SYSTEM, system); assertEquals(value.input, input)
            "{\"remove\":[0]}"
        }
        assertEquals(1, calls); assertEquals(original.removePrefix("Hi Ripple, "), result.text)
        assertEquals(listOf(result.measurement), records)
        assertEquals(RamblerOutcome.APPLIED, result.measurement.outcome)
        assertEquals(original.toByteArray(Charsets.UTF_8).size, result.measurement.inputBytes)
        assertEquals(11, result.measurement.savedBytes)
        assertTrue(result.measurement.elapsedMs >= 0)
    }

    @Test fun unavailableInvalidAndNoChangePreparationsReturnTheExactOriginal() = runBlocking {
        val value = requireNotNull(plan())
        for ((raw, outcome) in listOf(null to RamblerOutcome.UNAVAILABLE,
            "{\"remove\":[99]}" to RamblerOutcome.REJECTED, "{\"remove\":[]}" to RamblerOutcome.NO_CHANGE)) {
            val result = RamblerPreparer.prepare(value, record = {}) { _, _ -> raw }
            assertEquals(original, result.text); assertEquals(outcome, result.measurement.outcome)
            assertEquals(0, result.measurement.savedBytes)
        }
    }

    @Test fun deadlineFallbackWaitsForThePreparationCleanupBeforeReturningOriginal() = runBlocking {
        var joined = false; val records = mutableListOf<RamblerMeasurement>()
        val result = RamblerPreparer.prepare(requireNotNull(plan()), deadlineMillis = 20, record = {
            assertTrue(joined); records += it
        }) { _, _ -> try { delay(500); "{\"remove\":[0]}" } finally {
            withContext(NonCancellable) { delay(20); joined = true }
        } }
        assertTrue(joined); assertEquals(original, result.text)
        assertEquals(RamblerOutcome.TIMEOUT, result.measurement.outcome); assertEquals(1, records.size)
    }

    @Test fun parentCancellationAndUnconfirmedRetirementNeverFallBackIntoAnotherAnswer() = runBlocking {
        val entered = CompletableDeferred<Unit>(); var cleanup = false; var records = 0
        val work = launch { RamblerPreparer.prepare(requireNotNull(plan()), record = { records++ }) { _, _ ->
            try { entered.complete(Unit); awaitCancellation() } finally { cleanup = true }
        } }
        entered.await(); work.cancelAndJoin(); assertTrue(cleanup); assertEquals(0, records)
        val unsafe = RamblerRetirementFailure(IllegalStateException("Synthetic retirement failure"))
        try {
            RamblerPreparer.prepare(requireNotNull(plan()), record = { records++ }) { _, _ -> throw unsafe }
            fail("Uncertain retirement must not start an answer")
        } catch (caught: RamblerRetirementFailure) {
            assertEquals(unsafe.message, caught.message)
            // Coroutine stack recovery may copy the exception; it must retain the
            // original failure as its cause and must never fall through to an answer.
            assertTrue(generateSequence<Throwable>(caught) { it.cause }.take(8).any { it === unsafe })
        }
        assertEquals(0, records)
    }

    @Test fun offSharedAnswerOwnerReturnsIdenticalHistoryWithoutStartingModelWork() = runBlocking {
        val history = listOf(LumoMessage("user", original))
        val profile = LocalModelCatalog.smallestProfile
        val answer = ResolvedLocalModel(profile, LocalModelFiles("not-opened.gguf", "not-opened.mmproj"),
            "synthetic", "Synthetic route", false, LocalModelTask.CHAT)
        var callbacks = 0
        val turn = RamblerTurn(RamblerMode.OFF, history, true, { callbacks++ }, { callbacks++ })
        val result = turn.prepare(RuntimeEnvironment.getApplication(), answer, history, "Prompt")
        assertSame(history, result); assertEquals(0, callbacks)
    }
}
