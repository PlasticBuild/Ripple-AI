package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class LocalReplyTokenBudgetTest {
    private val plain = "You are a helpful on-device assistant. Answer briefly."

    @Test fun defaultBudgetMatchesTheNativeDefault() {
        assertEquals(LocalVisionRuntime.DEFAULT_OUTPUT_TOKENS, LocalReplyTokenBudget.DEFAULT)
        assertEquals(256, LocalReplyTokenBudget.DEFAULT)
    }

    @Test fun defaultVisibleLimitBoundsGenerationTo182Tokens() {
        assertEquals(300, LocalReplyLimitPreferences.DEFAULT_LIMIT)
        assertEquals(182, LocalReplyTokenBudget.forCharacters(LocalReplyLimitPreferences.DEFAULT_LIMIT))
        assertEquals(182, LocalReplyTokenBudget.forRequest(LocalReplyPolicy(300), false, plain))
    }

    @Test fun boundariesRoundUpAndNeverExceedTheDefault() {
        assertEquals(57, LocalReplyTokenBudget.forCharacters(LocalReplyLimitPreferences.MIN_LIMIT)) // ceil(50/2)+32
        assertEquals(58, LocalReplyTokenBudget.forCharacters(51)) // ceil(51/2)=26
        assertEquals(256, LocalReplyTokenBudget.forCharacters(448))
        assertEquals(255, LocalReplyTokenBudget.forCharacters(445))
        assertEquals(256, LocalReplyTokenBudget.forCharacters(449))
        assertEquals(256, LocalReplyTokenBudget.forCharacters(LocalReplyLimitPreferences.MAX_LIMIT))
        var previous = 0
        for (limit in LocalReplyLimitPreferences.MIN_LIMIT..LocalReplyLimitPreferences.MAX_LIMIT) {
            val budget = LocalReplyTokenBudget.forCharacters(limit)
            assertTrue(budget in previous..LocalReplyTokenBudget.DEFAULT)
            previous = budget
        }
    }

    @Test fun visibleThinkingGetsTheSupportedCeilingWhileOtherUnlimitedCallsKeepTheirDefault() {
        assertEquals(LocalVisionRuntime.MAX_OUTPUT_TOKENS, LocalReplyTokenBudget.THINKING)
        assertEquals(1024, LocalReplyTokenBudget.forRequest(LocalReplyPolicy(null, true), false, plain))
        assertEquals(256, LocalReplyTokenBudget.forRequest(LocalReplyPolicy(null, false), false, plain))
        assertEquals("No reply policy (helpers, preloads, other phases) is never reduced", 256,
            LocalReplyTokenBudget.forRequest(null, false, plain))
    }

    @Test fun internalDecisionsKeepTheUnchangedDefault() {
        assertEquals(256, LocalReplyTokenBudget.forRequest(LocalReplyPolicy(300), true, plain))
        assertEquals(256, LocalReplyTokenBudget.forRequest(LocalReplyPolicy(50), true, plain))
    }

    @Test fun anyStructuredAppProtocolInTheNativePromptKeepsTheUnchangedDefault() {
        val policy = LocalReplyPolicy(300)
        listOf(
            com.plasticbuild.ripple.maps.AssistantPlaceLookup.instruction(),
            AssistantHelpProtocol.instruction(AssistantHelpTarget.entries.first()),
            "Return {\"ripple_tool\":{\"name\":\"pdf\"}} only when asked.",
            "Uppercase RIPPLE_MAP_SEARCH must still count.",
        ).forEach { protocol ->
            assertEquals(protocol.take(40), 256, LocalReplyTokenBudget.forRequest(policy, false, "$plain\n\n$protocol"))
        }
        // The turn reminder is native input too; callers pass prompt + reminder.
        assertEquals(256, LocalReplyTokenBudget.forRequest(policy, false, plain + "\n" + "Use ripple_help for helpers."))
    }

    @Test fun ordinaryMentionsOfTheAppNameAreNotAProtocol() {
        assertEquals(182, LocalReplyTokenBudget.forRequest(LocalReplyPolicy(300), false, "$plain Ripple is the app name. ripple_ alone or ripple-tool is text."))
    }


    @Test fun hiddenDecisionsWinOverThinkingEvenWhenThePromptMentionsAProtocol() {
        val thinking = LocalReplyPolicy(null, true)
        assertEquals(256, LocalReplyTokenBudget.forRequest(thinking, true, plain))
        assertEquals(256, LocalReplyTokenBudget.forRequest(thinking, true, "Return ripple_help only."))
        assertEquals(256, LocalReplyTokenBudget.forRequest(null, true, plain))
    }

    @Test fun visibleThinkingIsNotDefeatedByToolHintsOrQuotedProtocolNames() {
        val thinking = LocalReplyPolicy(null, true)
        listOf(
            "Return a ripple_tool proposal only when the request needs a tool.",
            "The user quoted RIPPLE_MAP_SEARCH; explain the name.",
            AssistantHelpProtocol.instruction(AssistantHelpTarget.entries.first()),
        ).forEach { prompt ->
            assertEquals(prompt.take(40), 1024, LocalReplyTokenBudget.forRequest(thinking, false, prompt))
            assertEquals(prompt.take(40), 256, LocalReplyTokenBudget.forRequest(LocalReplyPolicy(300), false, prompt))
            assertEquals(prompt.take(40), 256, LocalReplyTokenBudget.forRequest(null, false, prompt))
        }
    }

    @Test fun concreteComputeCapsOnlyTheNewThinkingAllowanceAndPreservesLegacyUtilityBudgets() {
        for (backend in RustInferenceWorkerBackend.entries) {
            for (requested in listOf(1, 32, 182, 256, 512, 768, 1024)) {
                val expected = if (requested == 1024 && backend == RustInferenceWorkerBackend.QUALCOMM_NPU) 512 else requested
                assertEquals("$backend/$requested", expected, LocalReplyTokenBudget.forConcreteBackend(requested, backend))
            }
            for (invalid in listOf(Int.MIN_VALUE, 0, 1025, Int.MAX_VALUE)) {
                assertThrows(IllegalArgumentException::class.java) { LocalReplyTokenBudget.forConcreteBackend(invalid, backend) }
            }
        }
    }

    @Test fun cappedConcreteNpuRequestsStillPassTheirExistingStrictPolicies() {
        val backend = RustInferenceWorkerBackend.QUALCOMM_NPU
        val capped = LocalReplyTokenBudget.forConcreteBackend(
            LocalReplyTokenBudget.forRequest(LocalReplyPolicy(null, true), false, plain), backend)
        val genieRoot = "/private/local-vision/${RustInferenceNpuPolicy.DIRECTORY}"
        val genie = RustInferenceWorkerRequest(RustInferenceWorkerProfile.QWEN35_TEXT,
            "$genieRoot/${RustInferenceNpuPolicy.FILE}", "", genieRoot, plain,
            listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "Explain a rainbow.")),
            maxOutputTokens = capped, sampler = RustInferenceWorkerSampler(presencePenalty = 0f), backend = backend)
        RustInferenceWorkerProtocol.validate(genie)
        val liteRoot = "/private/local-vision/${LiteRtNpuPolicy.DIRECTORY}"
        val lite = genie.copy(profile = RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750,
            model = "$liteRoot/${LiteRtNpuPolicy.FILE}", originalAssets = liteRoot,
            maxOutputTokens = LocalReplyTokenBudget.forConcreteRequest(1024,
                RustInferenceWorkerProfile.LITERT_GEMMA4_E2B_SM8750, backend, plain,
                listOf(LocalVisionMessage("user", "Explain a rainbow."))))
        RustInferenceWorkerProtocol.validate(lite)
        assertEquals(512, genie.maxOutputTokens)
        assertEquals(256, lite.maxOutputTokens)
        listOf(genie, lite).forEach { request ->
            assertFalse(request.enableThinking)
            assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerProtocol.validate(request.copy(maxOutputTokens = 1024)) }
        }
    }

    @Test fun taskRouteBudgetIsUnaffected() {
        assertEquals(32, LocalTaskRouter.OUTPUT_TOKENS)
    }
}
