package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

/** Explicit assistant selection uses the real preparation state machine, without native/model/network work. */
class AssistantLocalSelectionTest {
    @Test fun namedLocalChoiceClearsStaleFusionBeforePreparationAndWaitsForTheLoad() = runBlocking {
        val preparation = LocalModelPreparation(this)
        val finish = CompletableDeferred<Unit>()
        var fusion = true
        var automatic = true
        var selected: String? = null
        var loads = 0
        var job: Job? = null
        try {
            AssistantProviderChoice(ChatProvider.LOCAL, profileId = "max_quality").applyLocalSelection(
                setFusion = { fusion = it },
                selectAutomatic = { error("A named choice cannot select Automatic") },
                selectAndPrepare = { profile ->
                    selected = profile; automatic = false
                    check(LocalModelPreparation.eligible(automatic, fusion, installed = true))
                    job = preparation.start(profile, { LocalAiPreparationAdmission { it() } }) {
                        loads++; finish.await(); 73L
                    }
                })
            assertFalse(fusion)
            assertFalse(automatic)
            assertEquals("max_quality", selected)
            assertEquals(LocalModelPreparationPhase.LOADING, preparation.state.value.phase)
            yield()
            assertEquals(1, loads)
            assertEquals(LocalModelPreparationPhase.LOADING, preparation.state.value.phase)
            finish.complete(Unit)
            requireNotNull(job).join()
            assertEquals(LocalModelPreparationPhase.READY, preparation.state.value.phase)
            assertEquals("max_quality", preparation.state.value.profileId)
            assertEquals(73L, preparation.state.value.request)
        } finally {
            // A failed assertion must not leave runBlocking waiting for its synthetic load.
            finish.complete(Unit)
            job?.cancelAndJoin()
        }
    }

    @Test fun automaticAndFusionStayPreferenceOnlyWithoutStartingPreparation() {
        for (choice in listOf(AssistantProviderChoice(ChatProvider.LOCAL, automatic = true),
                AssistantProviderChoice(ChatProvider.LOCAL, fusion = true))) {
            var fusion = !choice.fusion
            var automaticSelections = 0
            choice.applyLocalSelection(setFusion = { fusion = it },
                selectAutomatic = { automaticSelections++ },
                selectAndPrepare = { error("Automatic and Fusion must not load a model on selection") })
            assertEquals(choice.fusion, fusion)
            assertEquals(if (choice.automatic) 1 else 0, automaticSelections)
        }
    }

    @Test fun onlineAndImportedProviderChoicesCannotChangeTheBuiltInLocalSelection() {
        for (provider in listOf(ChatProvider.LUMO, ChatProvider.BRAVE, ChatProvider.fromKey("custom_photo_fixture"))) {
            AssistantProviderChoice(provider).applyLocalSelection(
                setFusion = { error("An unrelated provider must not alter Fusion") },
                selectAutomatic = { error("An unrelated provider must not select Automatic") },
                selectAndPrepare = { error("An unrelated provider must not prepare a built-in model") })
        }
    }
}
