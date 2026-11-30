package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WakeWordPreferencesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun clear() { app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun bothWakeModesAreOffUntilExplicitlyEnabled() {
        assertFalse(WakeWordPreferences.foreground(app)); assertFalse(WakeWordPreferences.background(app))
        WakeWordPreferences.setForeground(app, true)
        assertTrue(WakeWordPreferences.foreground(app)); assertFalse(WakeWordPreferences.background(app))
        WakeWordPreferences.setBackground(app, true)
        assertTrue(WakeWordPreferences.foreground(app)); assertTrue(WakeWordPreferences.background(app))
        WakeWordPreferences.setForeground(app, false)
        assertFalse(WakeWordPreferences.foreground(app)); assertTrue(WakeWordPreferences.background(app))
    }

    @Test fun notificationStopDisablesBothWithoutChangingOtherAssistantOrPrivacyChoices() {
        val prefs = app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("local_only", true).putString("assistant_search_target", "google").commit()
        WakeWordPreferences.setForeground(app, true); WakeWordPreferences.setBackground(app, true)
        WakeWordPreferences.disable(app)
        assertFalse(WakeWordPreferences.foreground(app)); assertFalse(WakeWordPreferences.background(app))
        assertTrue(prefs.getBoolean("local_only", false)); assertEquals("google", prefs.getString("assistant_search_target", null))
    }

    @Test fun settingsSearchCanFindWakeWordControlAndGrokConnection() {
        assertEquals("wakeword", SettingsSearch.find("hey ripple").first().id)
        assertEquals("wakeword", SettingsSearch.find("wake word").first().id)
        assertEquals("connections", SettingsSearch.find("grok").first().id)
    }

    @Test fun mutedAssistantCanLendCaptureButBusyOrUnmutedOwnerSuspendsIt() {
        val owner = ContextWrapper(app)
        WakeWordRuntime.assistantVisible(owner, true)
        try {
            assertTrue(WakeWordRuntime.assistantNeedsMicrophone())
            WakeWordRuntime.assistantWakeReady(owner, true) {}
            assertFalse(WakeWordRuntime.assistantNeedsMicrophone())
            WakeWordRuntime.assistantWakeReady(owner, false)
            assertTrue(WakeWordRuntime.assistantNeedsMicrophone())
        } finally { WakeWordRuntime.assistantVisible(owner, false) }
    }

    @Test fun closingUiDoesNotReleaseAnActuallyOwnedMicAndOlderActivityCannotClearNewOwner() {
        val old = ContextWrapper(app); val current = ContextWrapper(app)
        WakeWordRuntime.assistantVisible(old, true)
        WakeWordRuntime.assistantMicrophoneOwned(old, true)
        WakeWordRuntime.assistantVisible(old, false)
        assertTrue(WakeWordRuntime.assistantNeedsMicrophone())
        WakeWordRuntime.assistantVisible(current, true)
        WakeWordRuntime.assistantWakeReady(current, true) {}
        WakeWordRuntime.assistantVisible(old, false)
        assertTrue(WakeWordRuntime.assistantNeedsMicrophone())
        WakeWordRuntime.assistantMicrophoneOwned(old, false)
        assertFalse(WakeWordRuntime.assistantNeedsMicrophone())
        WakeWordRuntime.assistantVisible(current, false)
    }
}
