package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantHelpConsentSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun onlineHelpStaysDisabledAndAsksByDefault() {
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))
    }

    @Test fun existingEnabledHelperDoesNotBecomeAutomaticAfterUpgrade() {
        app.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(AssistantHelpSettings.ONLINE_KEY, true).commit()
        assertTrue(AssistantHelpSettings.onlineEnabled(app))
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))
        assertEquals(ChatProvider.LUMO, AssistantHelpSettings.onlineProvider(app))
    }

    @Test fun multiModelStatusIsSeparateFromFusionAndDoesNotChangePermissions() {
        LocalFusion.setEnabled(app, true)
        assertFalse(AssistantHelpSettings.multiModelActive(app, ChatProvider.LOCAL))
        assertFalse(AssistantHelpSettings.multiModelActive(app, ChatProvider.LUMO))
        AssistantHelpSettings.setOnlineEnabled(app, true)
        assertTrue(AssistantHelpSettings.multiModelActive(app, ChatProvider.LOCAL))
        assertFalse(AssistantHelpSettings.multiModelActive(app, ChatProvider.LUMO))
        AssistantHelpSettings.setLocalEnabled(app, true)
        assertTrue(AssistantHelpSettings.multiModelActive(app, ChatProvider.LUMO))
        ChatRoutingSettings.setLocalOnly(app, true)
        assertFalse(AssistantHelpSettings.multiModelActive(app, ChatProvider.LOCAL))
        assertTrue(AssistantHelpSettings.multiModelActive(app, ChatProvider.LUMO))
        assertTrue(LocalFusion.enabled(app))
        assertTrue(AssistantHelpSettings.onlineEnabled(app))
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))
    }

    @Test fun privacyLocalHelpCountsAsCooperationWithoutAllowingOnlineHelp() {
        app.getSharedPreferences("circle_custom", 0).edit().putBoolean(PrivacyProcessingSettings.KEY, true).commit()
        assertTrue(AssistantHelpSettings.multiModelActive(app, ChatProvider.LUMO))
        assertFalse(AssistantHelpSettings.multiModelActive(app, ChatProvider.LOCAL))
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
    }

    @Test fun consentPreferenceDoesNotEnableHelpOrChangeLocalOnly() {
        ChatRoutingSettings.setLocalOnly(app, true)
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        assertFalse(AssistantHelpSettings.askBeforeOnline(app))
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
        assertTrue(ChatRoutingSettings.localOnly(app))
        AssistantHelpSettings.setAskBeforeOnline(app, true)
        assertTrue(AssistantHelpSettings.askBeforeOnline(app))
    }

    @Test fun revokingAutomaticConsentCancelsInFlightHelp() = runBlocking {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        val started = CompletableDeferred<Unit>()
        val wait = CompletableDeferred<Unit>()
        var dispatched = false
        val job = async {
            AssistantHelpSettings.guard(app) {
                started.complete(Unit)
                wait.await()
                dispatched = true
            }
        }
        started.await()
        AssistantHelpSettings.setAskBeforeOnline(app, true)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(dispatched)
    }

    @Test fun explicitAlwaysAllowDoesNotCancelItsWaitingTurn() = runBlocking {
        val started = CompletableDeferred<Unit>(); val wait = CompletableDeferred<Unit>()
        var dispatched = false
        val job = async { AssistantHelpSettings.guard(app) {
            started.complete(Unit); wait.await(); dispatched = true
        } }
        started.await(); AssistantHelpSettings.setAskBeforeOnline(app, false)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(job.isCancelled); wait.complete(Unit); job.await(); assertTrue(dispatched)
    }

    @Test fun changingGoogleDisclosureCancelsWaitingOnlineHelp() = runBlocking {
        val started = CompletableDeferred<Unit>(); val wait = CompletableDeferred<Unit>()
        var dispatched = false
        val job = async { AssistantHelpSettings.guard(app) {
            started.complete(Unit); wait.await(); dispatched = true
        } }
        started.await(); GoogleSourceSearch.setEnabled(app, false)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        job.join(); assertTrue(job.isCancelled); assertFalse(dispatched)
    }

    @Test fun settingsSearchFindsOnlineConsentControl() {
        assertTrue(SettingsSearch.find("ask before online help").any { it.id == "askonline" })
        assertTrue(SettingsSearch.find("online consent").any { it.id == "askonline" })
    }
}
