package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BrowserPrivacySettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    @Test fun absentChoiceDefaultsToBlockingWithoutWritingPreferences() {
        assertTrue(BrowserPrivacySettings.enabled(app))
        assertFalse(BrowserPrivacySettings.acceptFirstPartyCookies(app))
        assertTrue(BrowserPrivacySettings.automaticAdBlockRetry(app))
        assertFalse(app.getSharedPreferences("circle_custom", 0).contains(BrowserPrivacySettings.KEY))
    }
    @Test fun compatibilityChoicePersistsAndOnlyActualChangesReviseState() {
        val before = BrowserPrivacySettings.revision.value
        BrowserPrivacySettings.setEnabled(app, false)
        assertFalse(BrowserPrivacySettings.enabled(app)); assertEquals(before + 1, BrowserPrivacySettings.revision.value)
        BrowserPrivacySettings.setEnabled(app, false)
        assertEquals(before + 1, BrowserPrivacySettings.revision.value)
        BrowserPrivacySettings.setEnabled(app, true)
        assertTrue(BrowserPrivacySettings.enabled(app)); assertEquals(before + 2, BrowserPrivacySettings.revision.value)
    }
    @Test fun cookieSavingDefaultsOffAndAnUnchangedDefaultDoesNotWriteOrRevise() {
        val before = BrowserPrivacySettings.revision.value
        BrowserPrivacySettings.setAcceptFirstPartyCookies(app, false)
        assertFalse(BrowserPrivacySettings.acceptFirstPartyCookies(app))
        assertFalse(app.getSharedPreferences("circle_custom", 0).contains(BrowserPrivacySettings.COOKIES_KEY))
        assertEquals(before, BrowserPrivacySettings.revision.value)
    }
    @Test fun firstPartyCookieChoicePersistsWithoutChangingAdBlockingOrRetry() {
        val before = BrowserPrivacySettings.revision.value
        BrowserPrivacySettings.setAcceptFirstPartyCookies(app, true)
        assertTrue(BrowserPrivacySettings.acceptFirstPartyCookies(app))
        assertEquals(before + 1, BrowserPrivacySettings.revision.value)
        BrowserPrivacySettings.setAcceptFirstPartyCookies(app, true)
        assertEquals(before + 1, BrowserPrivacySettings.revision.value)
        BrowserPrivacySettings.setAcceptFirstPartyCookies(app, false)
        assertFalse(BrowserPrivacySettings.acceptFirstPartyCookies(app))
        assertTrue(BrowserPrivacySettings.enabled(app)); assertTrue(BrowserPrivacySettings.automaticAdBlockRetry(app))
        assertEquals(before + 2, BrowserPrivacySettings.revision.value)
    }
    @Test fun automaticRetryDefaultsOnAndOffPersistsIndependently() {
        val before = BrowserPrivacySettings.revision.value
        BrowserPrivacySettings.setAutomaticAdBlockRetry(app, false)
        assertFalse(BrowserPrivacySettings.automaticAdBlockRetry(app))
        assertTrue(BrowserPrivacySettings.enabled(app)); assertFalse(BrowserPrivacySettings.acceptFirstPartyCookies(app))
        assertEquals(before + 1, BrowserPrivacySettings.revision.value)
        BrowserPrivacySettings.setAutomaticAdBlockRetry(app, false)
        assertEquals(before + 1, BrowserPrivacySettings.revision.value)
        BrowserPrivacySettings.setAutomaticAdBlockRetry(app, true)
        assertTrue(BrowserPrivacySettings.automaticAdBlockRetry(app))
        assertEquals(before + 2, BrowserPrivacySettings.revision.value)
    }
    @Test fun toggleDoesNotChangeCookieBrowserDestinationOrLocalOnlyPreferences() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putBoolean("default_browser_links", true).putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).commit()
        BrowserPrivacySettings.setEnabled(app, false)
        assertTrue(BrowserLinks.useDefault(app)); assertTrue(ChatRoutingSettings.localOnly(app))
        assertEquals(setOf("default_browser_links", ChatRoutingSettings.LOCAL_ONLY_KEY, BrowserPrivacySettings.KEY), prefs.all.keys)
    }
}
