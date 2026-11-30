package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class GhostBrowserSessionsTest {
    @Test fun separateChatsHaveDistinctCapabilities() {
        val sessions = GhostBrowserSessions<Any>()
        val a = sessions.open(); val b = sessions.open()
        assertNotEquals(a, b); assertTrue(sessions.active(a)); assertTrue(sessions.active(b))
    }
    @Test fun unknownAndRetiredTokensCannotBind() {
        val sessions = GhostBrowserSessions<Any>()
        assertFalse(sessions.bind("a".repeat(32), Any()) { fail("Unknown owner") })
        val token = sessions.open(); sessions.retire(token)
        assertFalse(sessions.bind(token, Any()) { fail("Retired owner") })
    }
    @Test fun retirementRevokesBeforeCleanupCallbacksAndIsIdempotent() {
        val sessions = GhostBrowserSessions<Any>(); val token = sessions.open(); var closed = 0
        sessions.bind(token, Any()) { assertFalse(sessions.active(token)); closed++ }
        sessions.retire(token).forEach { it() }; sessions.retire(token).forEach { it() }
        assertEquals(1, closed)
    }
    @Test fun retirementClosesMainAndPopupButNotAnotherChat() {
        val sessions = GhostBrowserSessions<Any>(); val a = sessions.open(); val b = sessions.open()
        var retired = 0
        sessions.bind(a, Any()) { retired++ }; sessions.bind(a, Any()) { retired++ }
        sessions.bind(b, Any()) { fail("Another chat must remain alive") }
        sessions.retire(a).forEach { it() }
        assertEquals(2, retired); assertTrue(sessions.active(b))
    }
    @Test fun closingBrowserViewDoesNotRetireItsLiveChatCookieCapability() {
        val sessions = GhostBrowserSessions<Any>(); val token = sessions.open(); val oldView = Any()
        sessions.bind(token, oldView) { fail("Already released") }; sessions.release(oldView)
        assertTrue(sessions.active(token)); assertTrue(sessions.bind(token, Any()) {})
        assertEquals(1, sessions.retire(token).size)
    }
    @Test fun oldCapabilityIsInvalidInANewProcessRegistry() {
        val token = GhostBrowserSessions<Any>().open()
        val restarted = GhostBrowserSessions<Any>()
        assertFalse(restarted.active(token)); assertFalse(restarted.bind(token, Any()) {})
    }
    @Test fun repeatedBindOfSameViewRetiresItOnlyOnce() {
        val sessions = GhostBrowserSessions<Any>(); val token = sessions.open(); val view = Any(); var closed = 0
        sessions.bind(token, view) { closed++ }; sessions.bind(token, view) { closed++ }
        sessions.retire(token).forEach { it() }
        assertEquals(1, closed)
    }
    @Test fun sameOrdinaryChatReopensItsStableProfileWithANewOwnerCapability() {
        val sessions = GhostBrowserSessions<Any>()
        val old = sessions.openChat("4:work5:chatA"); val profile = requireNotNull(sessions.profile(old))
        sessions.retire(old)
        val next = sessions.openChat("4:work5:chatA")
        assertNotEquals(old, next); assertFalse(sessions.active(old))
        assertEquals(profile, sessions.profile(next)); assertFalse(profile.ghost)
    }
    @Test fun ordinaryProfileIdentitySurvivesANewProcessRegistry() {
        val old = GhostBrowserSessions<Any>(); val a = old.openChat("4:work5:chatA")
        val restarted = GhostBrowserSessions<Any>(); val b = restarted.openChat("4:work5:chatA")
        assertEquals(old.profile(a), restarted.profile(b)); assertNotEquals(a, b)
        assertFalse(restarted.active(a))
    }
    @Test fun differentChatsAndWorkspacesCannotShareOrdinaryProfiles() {
        val sessions = GhostBrowserSessions<Any>()
        val names = listOf("4:work5:chatA", "4:work5:chatB", "4:else5:chatA").map {
            requireNotNull(sessions.profile(sessions.openChat(it))).name
        }
        assertEquals(3, names.toSet().size)
    }
    @Test fun normalProfileNamesExposeOnlyAHashAndGhostUsesAnIndependentNamespace() {
        val sessions = GhostBrowserSessions<Any>(); val secret = "private-workspace-and-chat-id"
        val normal = requireNotNull(sessions.profile(sessions.openChat(secret)))
        val ghost = requireNotNull(sessions.profile(sessions.open()))
        assertTrue(normal.name.matches(Regex("ripple_chat_[a-f0-9]{64}")))
        assertFalse(normal.name.contains(secret)); assertTrue(ghost.ghost)
        assertTrue(ghost.name.matches(Regex("ripple_ghost_[a-f0-9]{32}")))
    }
    @Test fun retiringOneAliasCannotRevokeAnotherActiveOwnerOfTheSameNormalProfile() {
        val sessions = GhostBrowserSessions<Any>(); val a = sessions.openChat("same"); val b = sessions.openChat("same")
        val profile = requireNotNull(sessions.profile(a)).name
        sessions.retire(a)
        assertTrue(sessions.active(b)); assertTrue(sessions.profileActive(profile))
        sessions.retire(b); assertFalse(sessions.profileActive(profile))
    }
    @Test fun googleQueriesAreTemporaryWithoutBecomingGhostOrSharingChatProfiles() {
        val sessions=GhostBrowserSessions<Any>()
        val chat=sessions.openChat("same chat");val a=sessions.openGoogleQuery();val b=sessions.openGoogleQuery()
        val first=requireNotNull(sessions.profile(a));val second=requireNotNull(sessions.profile(b))
        assertFalse(first.ghost);assertTrue(first.transient);assertEquals(BrowserSessionKind.GOOGLE_QUERY,first.kind)
        assertTrue(first.name.matches(Regex("ripple_google_query_[a-f0-9]{32}")))
        assertNotEquals(first.name,second.name);assertNotEquals(first.name,sessions.profile(chat)?.name)
        var callbacks=0;sessions.bind(a,Any()){assertFalse(sessions.active(a));callbacks++}
        sessions.bind(a,Any()){callbacks++};sessions.retire(a).forEach{it()}
        assertEquals(2,callbacks);assertTrue(sessions.active(b));assertTrue(sessions.active(chat));assertFalse(sessions.active(a))
    }
}
