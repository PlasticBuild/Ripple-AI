package com.plasticbuild.ripple

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.TimeUnit
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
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
    @Before fun clear() {
        app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().clear().commit()
        // Robolectric replaces Application between test cases but keeps Kotlin objects.
        WakeWordRuntime::class.java.getDeclaredField("application").apply { isAccessible = true }.set(WakeWordRuntime, null)
    }

    private fun handoverQueued(): Boolean {
        val runtime = WakeWordRuntime::class.java
        val handler = runtime.getDeclaredField("main").apply { isAccessible = true }.get(WakeWordRuntime) as Handler
        val callback = runtime.getDeclaredField("foregroundChanged").apply { isAccessible = true }.get(WakeWordRuntime) as Runnable
        return handler.hasCallbacks(callback)
    }

    @Test fun disabledListenerDoesNotQueueAnyPausedOrDestroyedWork() {
        WakeWordRuntime.initialize(app)
        val first = Robolectric.buildActivity(Activity::class.java).setup()
        val second = Robolectric.buildActivity(Activity::class.java).setup()
        first.pause().stop().destroy()
        assertTrue(WakeWordRuntime.appVisible())
        assertFalse(handoverQueued())
        second.pause()
        assertFalse(WakeWordRuntime.appVisible())
        assertFalse(handoverQueued())
        second.stop().destroy()
        assertFalse(handoverQueued())
    }

    @Test fun activeHandoverHasOneDeadlineAndReturningCancelsIt() {
        // Bind only. Never start the microphone service.
        val service = Robolectric.buildService(WakeWordService::class.java).create()
        try {
            WakeWordPreferences.setForeground(app, true)
            val first = Robolectric.buildActivity(Activity::class.java).setup()
            first.pause()
            assertTrue(handoverQueued())
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            first.stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(110, TimeUnit.MILLISECONDS)
            assertFalse("destroy must not postpone the original handover", handoverQueued())
            val next = Robolectric.buildActivity(Activity::class.java).setup()
            next.pause()
            assertTrue(handoverQueued())
            next.resume()
            assertFalse(handoverQueued())
            next.pause().stop().destroy()
        } finally {
            WakeWordPreferences.disable(app)
            WakeWordRuntime.preferencesChanged(app)
            service.destroy()
            shadowOf(Looper.getMainLooper()).idleFor(310, TimeUnit.MILLISECONDS)
        }
    }

    @Test fun explicitSettingsChangeConsumesOutstandingPreferenceCallbacks() {
        WakeWordRuntime.initialize(app)
        WakeWordPreferences.setForeground(app, true)
        WakeWordPreferences.setBackground(app, true)
        WakeWordPreferences.disable(app)
        WakeWordRuntime.preferencesChanged(app)
        assertEquals("Hey Ripple is off", WakeWordRuntime.state.value.status)
        WakeWordRuntime.publish("Newer service status", false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Newer service status", WakeWordRuntime.state.value.status)
    }

    @Test fun clearingPreferencesInvalidatesWakeConsentAtOnce() {
        assertTrue(WakeWordPreferences.relevant(null))
        assertFalse(WakeWordPreferences.relevant("unrelated"))
    }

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
