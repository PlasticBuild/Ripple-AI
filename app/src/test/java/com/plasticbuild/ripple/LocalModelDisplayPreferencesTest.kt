package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalModelDisplayPreferencesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)
    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun defaultOffDoesNotCreatePreferences() {
        assertFalse(LocalModelDisplayPreferences.enabled(context))
        assertFalse(LocalModelDisplayPreferences.enabled(null))
        LocalModelDisplayPreferences.setEnabled(context, false)
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun choicePersistsWithoutChangingRoutingOrOtherDisplays() {
        prefs.edit().putBoolean("local_automatic_tasking", false)
            .putBoolean(EnhancedThinkingPreferences.KEY, true).putString("local_ai_model_profile", "quality").commit()
        LocalModelDisplayPreferences.setEnabled(context, true)
        assertTrue(LocalModelDisplayPreferences.enabled(context))
        assertEquals(true, prefs.all[LocalModelDisplayPreferences.KEY])
        LocalModelDisplayPreferences.setEnabled(context, false)
        assertFalse(LocalModelDisplayPreferences.enabled(context))
        assertFalse(prefs.getBoolean("local_automatic_tasking", true))
        assertTrue(EnhancedThinkingPreferences.isEnabled(context))
        assertEquals("quality", prefs.getString("local_ai_model_profile", null))
        assertEquals(4, prefs.all.size)
    }

    @Test fun malformedValueIsOffWithoutMigration() {
        prefs.edit().putString(LocalModelDisplayPreferences.KEY, "true").commit()
        assertFalse(LocalModelDisplayPreferences.enabled(context))
        assertEquals("true", prefs.getString(LocalModelDisplayPreferences.KEY, null))
    }
}
