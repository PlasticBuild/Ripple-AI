package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class ScreenSearchConsentTest {
    @Test fun localModeDoesNotApproveAnyOnlineEngineByDefault() {
        val consent = ScreenSearchConsent()
        listOf("Google", "Bing", "TinEye", "Lumo").forEach { assertFalse(consent.permits(true, it, 1)) }
    }
    @Test fun explicitPermissionCannotLeakToAnotherEngineOrSelection() {
        val consent = ScreenSearchConsent()
        consent.approve("Google", 1)
        assertTrue(consent.permits(true, "Google", 1))
        assertFalse(consent.permits(true, "Bing", 1))
        assertFalse(consent.permits(true, "Google", 2))
        consent.clear()
        assertFalse(consent.permits(true, "Google", 1))
    }
    @Test fun normalModeDoesNotStoreImplicitConsent() {
        val consent = ScreenSearchConsent()
        assertTrue(consent.permits(false, "Google", 1))
        assertFalse(consent.permits(true, "Google", 1))
    }
}
