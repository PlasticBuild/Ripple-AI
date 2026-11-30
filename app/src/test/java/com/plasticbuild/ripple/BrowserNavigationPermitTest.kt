package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class BrowserNavigationPermitTest {
    @Test fun tappedScriptedLinkSurvivesProviderRedirectsAndOpensOnce(){
        var now=100L;val permit=BrowserNavigationPermit{now}
        assertFalse(permit.claim("https://example.org/",false))
        permit.arm();now+=900 // Google's internal redirect does not consume the interaction.
        assertTrue(permit.available());assertTrue(permit.claim("https://example.org/",false))
        assertFalse(permit.available());assertFalse(permit.claim("https://example.org/",true))
        assertFalse(permit.claim("https://another.example/",false))
    }
    @Test fun expiredAndCancelledInteractionsDoNotAuthorizeScripts(){
        var now=0L;val permit=BrowserNavigationPermit{now}
        permit.arm();now=5001;assertFalse(permit.available());assertFalse(permit.claim("https://example.org",false))
        permit.arm();permit.clear();assertFalse(permit.claim("https://example.org",false))
    }
}
