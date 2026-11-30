package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class RamblerSettingsSearchTest {
    @Test fun ramblerHasOneActualExperimentalControlAndUsefulSearchTerms() {
        val target = SettingsSearch.entries.single { it.id == "rambler" }
        assertEquals("Rambler mode", target.title)
        assertEquals("developerexperimental", target.category)
        assertEquals("rambler", target.section)
        for (query in listOf("Rambler mode", "request cleanup", "prompt distillation", "long messages", "model handoffs")) {
            assertTrue(query, SettingsSearch.find(query).any { it.id == target.id })
        }
    }

    @Test fun ramblerUsesTheExistingDeveloperVisibilityGateWithoutChangingNormalSearchDestinations() {
        val target = SettingsSearch.find("Rambler mode").single { it.id == "rambler" }
        val destination = SettingsSearch.destinationCategory(target.category, target.section)
        assertEquals("developerexperimental", destination)
        assertTrue(SettingsSearch.isDeveloperCategory(target.category))
        assertTrue(SettingsSearch.isDeveloperCategory(destination))
        assertEquals("assistant", SettingsSearch.entries.single { it.id == "automatictaskrouting" }.category)
        assertFalse(SettingsSearch.isDeveloperCategory("assistant"))
    }
}
