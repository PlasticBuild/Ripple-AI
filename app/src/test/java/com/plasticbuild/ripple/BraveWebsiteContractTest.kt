package com.plasticbuild.ripple

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BraveWebsiteContractTest {
    private fun proposal(request: String) = JSONObject().put("ripple_tool", JSONObject().put("name", "text")
        .put("arguments", JSONObject().put("request", request))).toString()
    @Test fun onlyExactPublicAskPageIsEligible() {
        assertTrue(BraveWebsiteContract.publicPage("https://search.brave.com/ask?q=a&conversation=opaque"))
        assertTrue(BraveWebsiteContract.publicPage("https://search.brave.com:443/ask/"))
        listOf("https://search.brave.com.evil.test/ask", "https://user@search.brave.com/ask", "http://search.brave.com/ask",
            "https://search.brave.com:444/ask", "https://search.brave.com/search", "javascript:alert(1)").forEach { assertFalse(it, BraveWebsiteContract.publicPage(it)) }
    }
    @Test fun contextRequiresExplicitChoiceAndGhostNeverIncludesIt() {
        val history = listOf(BraveVisibleMessage("user", "Synthetic earlier text", true), BraveVisibleMessage("assistant", "Synthetic answer"))
        fun build(include: Boolean, ghost: Boolean) = BraveWebsiteContract.prompt("Latest visible query", history, include, ghost,
            BraveWebsitePurpose.ANSWER, "Visible developer guidance", setOf(BraveToolName.TEXT), "Canonical local catalog")
        assertFalse(build(false, false).contains("Synthetic earlier text"))
        val shared = build(true, false)
        assertTrue(shared.contains("Synthetic earlier text")); assertTrue(shared.contains("Synthetic answer"))
        assertTrue(shared.contains("original contents have NOT been sent")); assertTrue(shared.contains("Visible developer guidance"))
        assertTrue(runCatching { build(true, true) }.isFailure)
        assertFalse(build(false, true).contains("Synthetic earlier text"))
    }
    @Test fun oversizedContextIsRefusedRatherThanSilentlyTruncated() {
        assertTrue(runCatching { BraveWebsiteContract.prompt("Question", listOf(BraveVisibleMessage("user", "a".repeat(10_001))),
            true, false, BraveWebsitePurpose.ANSWER, "", emptySet()) }.isFailure)
        assertTrue(runCatching { BraveWebsiteContract.prompt("a".repeat(4_001), emptyList(), false, false,
            BraveWebsitePurpose.ANSWER, "", emptySet()) }.isFailure)
    }
    private fun auto(history: List<BraveVisibleMessage>, query: String = "Latest visible query", editable: String = "Visible guidance",
        purpose: BraveWebsitePurpose = BraveWebsitePurpose.ANSWER) =
        BraveWebsiteContract.automaticHistory(query, history, purpose, editable, setOf(BraveToolName.TEXT), "Catalog")
    private fun finalPrompt(selected: List<BraveVisibleMessage>, editable: String = "Visible guidance") =
        BraveWebsiteContract.prompt("Latest visible query", selected, true, false, BraveWebsitePurpose.ANSWER, editable, setOf(BraveToolName.TEXT), "Catalog")
    private fun numbered(count: Int, size: Int) = List(count) { i ->
        BraveVisibleMessage(if (i % 2 == 0) "user" else "assistant", "MSG_%02d ".format(i) + "x".repeat(size))
    }
    @Test fun automaticHistoryKeepsShortHistoryIntactWithKeyFacts() {
        val history = listOf(BraveVisibleMessage("user", "My project is Cedar and my meeting is Tuesday at 3 PM.", true),
            BraveVisibleMessage("assistant", "Synthetic reply."), BraveVisibleMessage("user", "The project color is teal."))
        assertEquals(history, auto(history))
        val prompt = finalPrompt(auto(history))
        listOf("Cedar", "Tuesday at 3 PM", "teal", "original contents have NOT been sent").forEach { assertTrue(it, prompt.contains(it)) }
    }
    @Test fun automaticHistoryKeepsFirstUserAndNewestWithinMessageCount() {
        val history = listOf(BraveVisibleMessage("assistant", "Leading greeting")) + numbered(30, 10)
        val selected = auto(history)
        assertEquals(20, selected.size)
        assertEquals(history[1], selected.first())
        assertEquals(history.takeLast(19), selected.drop(1))
    }
    @Test fun automaticHistoryRespectsCharacterAndFinalPromptBoundsWithWholeMessages() {
        val history = numbered(40, 890)
        val selected = auto(history)
        assertTrue(selected.sumOf { it.text.length } <= BraveWebsiteContract.MAX_HISTORY)
        assertTrue(selected.all { it in history })
        assertEquals(history.first(), selected.first()); assertEquals(history.last(), selected.last())
        assertEquals(selected.map(history::indexOf).sorted(), selected.map(history::indexOf))
        assertTrue(finalPrompt(selected).length <= BraveWebsiteContract.MAX_PROMPT)
        // A long editable prompt shrinks the history budget so the actual final prompt still fits.
        val editable = "g".repeat(12_000)
        val tight = auto(history, editable = editable)
        assertTrue(tight.isNotEmpty()); assertTrue(tight.size < selected.size)
        assertEquals(history.last(), tight.last())
        assertTrue(finalPrompt(tight, editable).length <= BraveWebsiteContract.MAX_PROMPT)
    }
    @Test fun automaticHistoryLeavesOutOversizedOrBlankMessagesWithoutTruncating() {
        val huge = BraveVisibleMessage("assistant", "HUGE " + "h".repeat(BraveWebsiteContract.MAX_HISTORY))
        val history = listOf(BraveVisibleMessage("user", "First question"), BraveVisibleMessage("assistant", " "),
            BraveVisibleMessage("system", "Not visible"), BraveVisibleMessage("user", "Second question"), huge)
        assertEquals(listOf(history[0], history[3]), auto(history))
    }
    @Test fun automaticHistoryIsEmptyForOtherPurposesAndInvalidBaseRequestStillFails() {
        val history = listOf(BraveVisibleMessage("user", "Earlier"))
        listOf(BraveWebsitePurpose.RESEARCH, BraveWebsitePurpose.TRANSLATION, BraveWebsitePurpose.TASKING,
            BraveWebsitePurpose.SCREEN_TEXT, BraveWebsitePurpose.CAPTURE_IMAGE).forEach { assertTrue(it.name, auto(history, purpose = it).isEmpty()) }
        assertTrue(runCatching { auto(history, query = "a".repeat(4_001)) }.isFailure)
        assertTrue(runCatching { auto(history, editable = "g".repeat(BraveWebsiteContract.MAX_PROMPT)) }.isFailure)
    }
    @Test fun researchTranslationAndTaskingDoNotReceiveEditableToolPrompt() {
        listOf(BraveWebsitePurpose.RESEARCH, BraveWebsitePurpose.TRANSLATION, BraveWebsitePurpose.TASKING).forEach { purpose ->
            val prompt = BraveWebsiteContract.prompt("Exact visible question", emptyList(), false, false, purpose,
                "DO NOT SHARE THIS TOOL PROMPT", setOf(BraveToolName.TEXT), "DO NOT SHARE CATALOG")
            assertFalse(prompt.contains("DO NOT SHARE")); assertFalse(prompt.contains("ripple_tool")); assertTrue(prompt.contains("Exact visible question"))
        }
        assertTrue(runCatching { BraveWebsiteContract.prompt("Question", listOf(BraveVisibleMessage("user", "History")), true, false,
            BraveWebsitePurpose.TASKING, "", emptySet()) }.isFailure)
    }
    @Test fun strictProposalRefusesExtraDuplicateUnquotedAndTrailingFields() {
        val valid = proposal("local tool uppercase {\"input\":\"Hello\",\"options\":{}}")
        assertEquals(BraveToolName.TEXT, BraveWebsiteToolRequests.parse(valid)?.name)
        assertNotNull(BraveWebsiteToolRequests.parse("```json\n$valid\n```"))
        listOf("$valid {}", valid.replace("\"name\":\"text\"", "\"name\":\"text\",\"name\":\"pdf\""),
            valid.replace("\"ripple_tool\"", "ripple_tool"), valid.replace("\"name\":\"text\"", "\"name\":\"shell\""),
            valid.replace("\"arguments\":", "\"execute\":true,\"arguments\":"), "A proposal: $valid",
            proposal("a".repeat(1_025))).forEach { assertNull(it, BraveWebsiteToolRequests.parse(it)) }
    }
    @Test fun proposalMustMatchAnEnabledNativeCommandBeforeReview() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().clear().commit()
        LocalUtilitySettings.setEnabled(app, true)
        try {
            val canonical = BraveWebsiteToolRequests.parse(proposal("local tool uppercase {\"input\":\"Bonjour\",\"options\":{}}"))!!
            assertTrue(BraveNativeToolReview.supported(app, canonical, emptyList()))
            assertFalse(BraveNativeToolReview.supported(app, BraveToolRequest(BraveToolName.TEXT, "Convert to uppercase: Bonjour"), emptyList()))
            LocalUtilitySettings.setEnabled(app, false)
            assertFalse(BraveNativeToolReview.supported(app, canonical, emptyList()))
        } finally { prefs.edit().clear().commit() }
    }
    @Test fun replyAcceptsOnlyBoundedClosedDataAndSafeCitationUrls() {
        val raw = """{"state":"complete","text":"Native answer","citations":[{"title":"Source","url":"https://example.org/article"},{"title":"Private","url":"https://127.0.0.1/private"}]}"""
        val reply = BraveWebsiteContract.reply(raw)
        assertEquals("Native answer", reply.text); assertEquals(1, reply.citations.size)
        assertTrue(reply.nativeText().contains("https://example.org/article"))
        assertTrue(runCatching { BraveWebsiteContract.reply(raw.dropLast(1) + ",\"extra\":true}") }.isFailure)
        assertTrue(runCatching { BraveWebsiteContract.reply(raw.replace("Native answer", "a".repeat(32_001))) }.isFailure)
    }
    @Test fun domScriptReadsOnlyRenderedCompletionForExactLatestQuestion() {
        val script = BraveWebsiteContract.readerScript("Quote \" and newline\n")
        assertTrue(script.contains(".tap-round")); assertTrue(script.contains("expected.trim()"))
        assertTrue(script.contains("aria-busy=\"false\"")); assertTrue(script.contains("Try again"))
        assertTrue(script.contains("v.href.length>2048")); assertFalse(script.contains("followup"))
        listOf("fetch(", "localStorage", "sessionStorage", "XMLHttpRequest", "__svelte", "Finished").forEach { assertFalse(it, script.contains(it)) }
    }
    @Test fun providerFailureHasAStaticClosedMessageAndCannotEchoStatusOrDynamicReasons() {
        val expected = "Brave AI could not finish this request (PROVIDER_ERROR). Retry the message."
        assertEquals(expected, BraveWebsiteContract.refusalMessage("provider_error"))
        val unknown = BraveWebsiteContract.refusalMessage(null)
        for (reason in listOf("Something went wrong Try again", "provider_error\nprivate text",
            "provider_error https://private.example.test/token", "PROVIDER_ERROR")) {
            assertEquals(unknown, BraveWebsiteContract.refusalMessage(reason))
        }
        assertFalse(expected.contains("Something went wrong"))
        assertFalse(expected.contains("https://"))
    }

    @Test fun refusalDiagnosticsAreClosedAndNeverEchoPageContent() {
        val origin = BraveWebsiteContract.refusalMessage("page_origin")
        val bound = BraveWebsiteContract.refusalMessage("answer_bound")
        assertTrue(origin.contains("PAGE_ORIGIN")); assertTrue(bound.contains("ANSWER_BOUND"))
        val unknown = BraveWebsiteContract.refusalMessage(null)
        listOf("", "PAGE_ORIGIN", "https://private.example.test/token", "Synthetic secret body", "answer_bound\nsecret").forEach {
            assertEquals(unknown, BraveWebsiteContract.refusalMessage(it))
        }
        assertTrue(unknown.contains("UNKNOWN_REFUSAL"))
    }

}
