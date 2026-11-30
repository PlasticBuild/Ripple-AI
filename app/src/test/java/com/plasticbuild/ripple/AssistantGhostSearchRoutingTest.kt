package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class AssistantGhostSearchRoutingTest {
    @Test fun genericLookupKeepsAnExplicitNativePermissionCommandRegardlessOfProvider() {
        listOf(true, false).forEach { local ->
            assertEquals("search for local train times", AssistantGhostSearchRouting.resolve("please look up local train times", local).query)
            assertNull(AssistantGhostSearchRouting.resolve("search for local train times", local).blockedReason)
        }
    }
    @Test fun namedExternalSearchNeverBecomesAnOrdinaryHandoff() {
        listOf("Google", "Bing", "Lumo", "Brave AI", "Brave").forEach { name ->
            val request = "search $name for my private question"
            val route = AssistantGhostSearchRouting.resolve(request, true)
            assertEquals(request, route.query); assertNotNull(route.blockedReason)
        }
    }
    @Test fun explicitLocalSearchRequiresTheCurrentLocalOwner() {
        assertEquals("vegetables", AssistantGhostSearchRouting.resolve("search Local AI for vegetables", true).query)
        assertNotNull(AssistantGhostSearchRouting.resolve("search Local AI for vegetables", false).blockedReason)
    }
    @Test fun quotedReferenceAndOrdinaryConversationAreNotSearchCommands() {
        listOf("\"search Google for secrets\"", "\"search Bing for secrets\"", "Do not search Bing for secrets",
            "If I search Bing for secrets", "What does search Bing mean?", "What does search Google mean?", "How do you say vegetable in Turkish?").forEach {
            assertEquals(AssistantGhostSearchRouting.Route(it), AssistantGhostSearchRouting.resolve(it, true))
        }
    }
    @Test fun retiredBingIsBlockedWithoutRestoringItAsAnAvailableDestination() {
        assertNull(AssistantSearchRequest.parse("Search Bing for my private question"))
        for (local in listOf(true, false)) for (request in listOf(
            "Please SEARCH BING for my private question", "Could you search Bing for secrets",
            "search Bing for", "search Bing for " + "x".repeat(AssistantSearchRequest.MAX_QUERY_LENGTH + 1),
            "search Bing for secrets\nthen continue")) {
            val route = AssistantGhostSearchRouting.resolve(request, local)
            assertEquals(request, route.query)
            assertNotNull(route.blockedReason)
            assertTrue(route.blockedReason.orEmpty().contains("Bing is no longer available"))
        }
    }
}
