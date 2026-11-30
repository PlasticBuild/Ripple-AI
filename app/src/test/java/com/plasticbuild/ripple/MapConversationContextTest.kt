package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class MapConversationContextTest {
    private fun mapped(question: String) = listOf(LumoMessage("user", question),
        LumoMessage("assistant", "App-owned place result", tools = listOf("Maps")))

    @Test fun explicitCorrectionKeepsTheNamedAreaAndSupportsAnotherCorrection() {
        val first = mapped("Find Dunkin in Boston")
        assertEquals("Dunkin Donuts in Boston", MapConversationContext.query("Oh I meant Dunkin Donuts", first))
        val second = first + LumoMessage("user", "Oh I meant Dunkin Donuts") +
            LumoMessage("assistant", "Updated places", tools = listOf("Maps"))
        assertEquals("Starbucks in Boston", MapConversationContext.query("Actually I meant Starbucks", second))
        assertEquals("Starbucks in Cambridge", MapConversationContext.query("I meant Starbucks in Cambridge", first))
    }

    @Test fun nearbyCorrectionRetainsLocationNeedWithoutGrantingConsent() {
        assertEquals("Dunkin Donuts near me", MapConversationContext.query("I meant Dunkin Donuts", mapped("Find the nearest Dunkin")))
    }

    @Test fun anExplicitNewTaskIsNotAPlaceNameButQuotedVenuesRemainCorrections() {
        val history = mapped("Find Dunkin in Boston")
        assertNull(MapConversationContext.query("Actually I meant tell me a joke", history))
        assertNull(MapConversationContext.query("I meant explain the sentence 'Starbucks is nearby'", history))
        assertNull(MapConversationContext.query("I meant \"tell me a joke\"", history))
        assertEquals("Starbucks in Boston", MapConversationContext.query("I meant \"Starbucks\"", history))
        assertEquals("Tell Me Cafe in Boston", MapConversationContext.query("I meant \"Tell Me Cafe\"", history))
        assertEquals("Dunkin' Donuts in Boston", MapConversationContext.query("I meant \"Dunkin' Donuts\"", history))
        assertEquals("Starbucks in Cambridge", MapConversationContext.query("I meant 'Starbucks' in Cambridge", history))
        assertEquals("Dunkin Donuts near me", MapConversationContext.query("I meant “Dunkin Donuts”", mapped("Find the nearest Dunkin")))
    }

    @Test fun proseAndUnrelatedOrUntrustedTurnsCannotSupplyMapContext() {
        assertNull(MapConversationContext.query("I meant Starbucks", listOf(LumoMessage("user", "Find Dunkin in Boston"), LumoMessage("assistant", "Maps says …"))))
        assertNull(MapConversationContext.query("I meant Starbucks", mapped("Find Dunkin in Boston") + LumoMessage("user", "Tell me a joke")))
        assertNull(MapConversationContext.query("I meant https://example.com", mapped("Find Dunkin in Boston")))
        assertNull(MapConversationContext.query("I meant a code function", mapped("Find Dunkin in Boston")))
        assertNull(MapConversationContext.query("I meant Starbucks", emptyList()))
    }
}
