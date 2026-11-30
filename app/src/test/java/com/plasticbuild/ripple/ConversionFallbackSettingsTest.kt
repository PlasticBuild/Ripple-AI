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
class ConversionFallbackSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun absentPreferenceIsOffAndDoesNotMigrateOrEnableItself() {
        val preferences = app.getSharedPreferences("circle_custom", 0)
        assertFalse(ConversionFallbackSettings.enabled(app))
        assertFalse(preferences.contains(ConversionFallbackSettings.KEY))
        preferences.edit().putBoolean("online_media_enabled", true).commit()
        assertFalse(ConversionFallbackSettings.enabled(app))
    }
    @Test fun explicitChoicePersistsAndRevisionChangesOnlyForNewPreferenceValue() {
        val before = ConversionFallbackSettings.revision.value
        ConversionFallbackSettings.setEnabled(app, true)
        assertTrue(ConversionFallbackSettings.enabled(app))
        assertTrue(app.getSharedPreferences("circle_custom", 0).getBoolean(ConversionFallbackSettings.KEY, false))
        assertEquals(before + 1, ConversionFallbackSettings.revision.value)
        ConversionFallbackSettings.setEnabled(app, true)
        assertEquals(before + 1, ConversionFallbackSettings.revision.value)
        ConversionFallbackSettings.setEnabled(app, false)
        assertFalse(ConversionFallbackSettings.enabled(app))
        assertEquals(before + 2, ConversionFallbackSettings.revision.value)
    }
    @Test fun togglingDoesNotChangeLocalOnlyOrAuthorizeMediaConsent() {
        val preferences = app.getSharedPreferences("circle_custom", 0)
        preferences.edit().putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).putString("existing_private_value", "unchanged").commit()
        ConversionFallbackSettings.setEnabled(app, true)
        assertEquals(setOf(ChatRoutingSettings.LOCAL_ONLY_KEY, "existing_private_value", ConversionFallbackSettings.KEY), preferences.all.keys)
        assertTrue(ChatRoutingSettings.localOnly(app))
        assertEquals("unchanged", preferences.getString("existing_private_value", null))
    }
}
