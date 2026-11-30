package com.plasticbuild.ripple

import com.plasticbuild.ripple.data.SearchEngine
import org.junit.Assert.*
import org.junit.Test

class CaptureGhostPolicyTest {
    @Test fun ordinaryCaptureKeepsConfiguredOrderAndExplicitSelection() {
        val configured = listOf(SearchEngine.Bing, SearchEngine.Lumo, SearchEngine.TinEye,
            SearchEngine.LocalAI, SearchEngine.Google)
        assertEquals(configured, CaptureGhostPolicy.allowedEngines(configured, ghost = false))
        configured.forEach { requested ->
            assertSame(requested, CaptureGhostPolicy.destination(requested, configured, ghost = false))
        }
        assertTrue(CaptureGhostPolicy.permitsExternalContent(false))
        assertTrue(CaptureGhostPolicy.permitsPassivePreparation(false))
    }

    @Test fun ghostKeepsTheUsersNativeOrderWithoutRewritingTheConfiguredEngines() {
        val configured = mutableListOf(SearchEngine.Google, SearchEngine.DuckAi, SearchEngine.LocalAI, SearchEngine.TinEye,
            SearchEngine.Lumo, SearchEngine.Bing)
        val before = configured.toList()
        assertEquals(listOf(SearchEngine.LocalAI, SearchEngine.Lumo),
            CaptureGhostPolicy.allowedEngines(configured, ghost = true))
        assertEquals(before, configured)
        assertEquals(before, CaptureGhostPolicy.allowedEngines(configured, ghost = false))
    }

    @Test fun webOnlyOrEmptyConfigurationStillProvidesALocalGhostComposer() {
        for (configured in listOf(emptyList(), listOf(SearchEngine.Google),
            listOf(SearchEngine.Bing, SearchEngine.TinEye))) {
            assertEquals(listOf(SearchEngine.LocalAI), CaptureGhostPolicy.allowedEngines(configured, ghost = true))
            assertSame(SearchEngine.LocalAI, CaptureGhostPolicy.destination(SearchEngine.Google, configured, ghost = true))
        }
        assertTrue(CaptureGhostPolicy.allowedEngines(emptyList(), ghost = false).isEmpty())
    }

    @Test fun everyFormerPublicImageDestinationIsRevalidatedWhenGhostTurnsOn() {
        val available = listOf(SearchEngine.Bing, SearchEngine.Lumo, SearchEngine.LocalAI,
            SearchEngine.Google, SearchEngine.TinEye)
        for (oldDestination in listOf(SearchEngine.Google, SearchEngine.Bing, SearchEngine.TinEye)) {
            assertSame(oldDestination, CaptureGhostPolicy.destination(oldDestination, available, ghost = false))
            assertSame(SearchEngine.Lumo, CaptureGhostPolicy.destination(oldDestination, available, ghost = true))
        }
        assertFalse(CaptureGhostPolicy.permitsExternalContent(true))
        assertFalse(CaptureGhostPolicy.permitsPassivePreparation(true))
    }

    @Test fun enabledNativeSelectionSurvivesGhostWithoutGrantingImageUploadOrPreload() {
        val available = listOf(SearchEngine.LocalAI, SearchEngine.Google, SearchEngine.Lumo)
        for (requested in listOf(SearchEngine.LocalAI, SearchEngine.Lumo)) {
            assertSame(requested, CaptureGhostPolicy.destination(requested, available, ghost = true))
        }
        // A selectable online native assistant does not permit a public image-search route.
        assertFalse(CaptureGhostPolicy.permitsExternalContent(true))
        assertFalse(CaptureGhostPolicy.permitsPassivePreparation(true))
    }

    @Test fun unavailableOrdinarySelectionCannotReactivateADisabledEngine() {
        assertNull(CaptureGhostPolicy.destination(SearchEngine.Google, listOf(SearchEngine.LocalAI), ghost = false))
        assertNull(CaptureGhostPolicy.destination(SearchEngine.Lumo, emptyList(), ghost = false))
        assertSame(SearchEngine.LocalAI,
            CaptureGhostPolicy.destination(SearchEngine.Lumo, listOf(SearchEngine.Google), ghost = true))
    }

    @Test fun privacyToggleDoesNotOverwriteNormalEngineConfiguration() {
        val available = listOf(SearchEngine.Google, SearchEngine.LocalAI)
        for (ghost in listOf(false, true, false, true)) {
            val expected = if (ghost) SearchEngine.LocalAI else SearchEngine.Google
            assertSame(expected, CaptureGhostPolicy.destination(SearchEngine.Google, available, ghost))
        }
        assertEquals(listOf(SearchEngine.Google, SearchEngine.LocalAI), available)
    }
}
