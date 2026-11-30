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
class LocalUtilitySettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun absentOrInvalidPreviewPreferenceDefaultsOffWithoutWriting() {
        val preferences = app.getSharedPreferences("circle_custom", 0)
        assertFalse(LocalUtilitySettings.enabled(app))
        assertFalse(preferences.contains(LocalUtilitySettings.KEY))
        preferences.edit().putString(LocalUtilitySettings.KEY, "true").commit()
        assertFalse(LocalUtilitySettings.enabled(app))
    }
    @Test fun explicitChoicePersistsIndependentlyOfOnlineAndMemorySettings() {
        val preferences = app.getSharedPreferences("circle_custom", 0)
        preferences.edit().putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).putString("private_test", "unchanged").commit()
        val before = LocalUtilitySettings.revision.value
        LocalUtilitySettings.setEnabled(app, true)
        assertTrue(LocalUtilitySettings.enabled(app))
        assertEquals(before + 1, LocalUtilitySettings.revision.value)
        LocalUtilitySettings.setEnabled(app, true)
        assertEquals(before + 1, LocalUtilitySettings.revision.value)
        LocalUtilitySettings.setEnabled(app, false)
        assertFalse(LocalUtilitySettings.enabled(app))
        assertEquals(before + 2, LocalUtilitySettings.revision.value)
        assertEquals(setOf(ChatRoutingSettings.LOCAL_ONLY_KEY, "private_test", LocalUtilitySettings.KEY), preferences.all.keys)
        assertTrue(ChatRoutingSettings.localOnly(app))
        assertEquals("unchanged", preferences.getString("private_test", null))
    }
}
