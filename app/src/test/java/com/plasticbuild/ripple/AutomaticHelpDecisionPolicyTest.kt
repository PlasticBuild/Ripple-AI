package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class AutomaticHelpDecisionPolicyTest {
    private val decision = AutomaticTaskScope(AutomaticModelMode.AUTOMATIC,
        AutomaticRequestRole.INTERNAL_DECISION, true, true, true, false, false, false)
    private fun route(scope: AutomaticTaskScope = decision, primary: ChatProvider = ChatProvider.LOCAL,
        invoked: ChatProvider = primary, phase: AssistantHelpPhase = AssistantHelpPhase.DECISION) =
        AutomaticHelpDecisionPolicy.forRouting(scope, primary, invoked, phase)

    @Test fun primaryAutomaticHelpDecisionReusesOrdinaryAnswerScopeWithoutChangingOriginalOrFlags() {
        val answer = route()
        assertEquals(decision.copy(role = AutomaticRequestRole.PRIMARY_ANSWER), answer)
        assertEquals(decision.wireFlags(), answer.wireFlags())
        assertEquals(AutomaticRequestRole.INTERNAL_DECISION, decision.role)
    }

    @Test fun flagExclusionsStillReachTheExistingRustBoundaryUnchanged() {
        listOf(decision.copy(enabled = false), decision.copy(deferredMainChat = false),
            decision.copy(hasLatestUser = false), decision.copy(visual = true),
            decision.copy(historyHasAttachments = true), decision.copy(historyHasSelectedReference = true))
            .forEach { excluded ->
                assertEquals(excluded.copy(role = AutomaticRequestRole.PRIMARY_ANSWER), route(excluded))
                assertEquals(excluded.wireFlags(), route(excluded).wireFlags())
            }
    }

    @Test fun manualFusionImportedOnlineHelpersFinalAndOtherClassifiersRetainTheirOriginalScope() {
        AutomaticModelMode.entries.filter { it != AutomaticModelMode.AUTOMATIC }.forEach { mode ->
            val scope = decision.copy(mode = mode)
            assertSame(scope, route(scope))
        }
        AssistantHelpPhase.entries.filter { it != AssistantHelpPhase.DECISION }.forEach { phase ->
            assertSame(decision, route(phase = phase))
        }
        AutomaticRequestRole.entries.filter { it != AutomaticRequestRole.INTERNAL_DECISION }.forEach { role ->
            val scope = decision.copy(role = role)
            assertSame(scope, route(scope))
        }
        assertSame(decision, route(primary = ChatProvider.LUMO))
        assertSame(decision, route(invoked = ChatProvider.LUMO))
        assertSame(decision, route(primary = ChatProvider.fromKey("imported_test")))
    }

    @Test fun helpDecisionReportsActualCatalogIdentityWithItsOwnDisplayLabel() {
        val profile = LocalModelCatalog.smallestProfile
        val execution = LocalModelExecution.builtin(ResolvedLocalModel(profile,
            LocalModelFiles("/private/model.gguf", "/private/projector.gguf"), "test", "Automatic", false,
            LocalModelTask.CHAT), LocalModelExecutionPhase.DECISION)
        assertTrue(execution.valid())
        assertEquals(profile.modelName, execution.name)
        assertEquals(profile.files.first().name, execution.variant)
        assertEquals(profile.revision, execution.revision)
        assertEquals("Help decision model", execution.phase.title)
        assertFalse(execution.toString().contains("/private"))
        assertEquals("Task router", LocalModelExecutionPhase.ROUTING.title)
        assertEquals("Answer model", LocalModelExecutionPhase.ANSWER.title)
    }

    @Test fun onlyWebsiteHelperUsesReadOnlyResearchPurpose() {
        AssistantHelpPhase.entries.forEach { phase ->
            assertEquals(if (phase == AssistantHelpPhase.HELPER) BraveWebsitePurpose.RESEARCH else BraveWebsitePurpose.ANSWER,
                AutomaticHelpDecisionPolicy.websitePurpose(phase))
        }
    }
}
