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
class EnhancedThinkingPreferencesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)
    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun defaultIsOffWithoutPreferenceWrites() {
        assertFalse(EnhancedThinkingPreferences.isEnabled(context))
        assertFalse(EnhancedThinkingPreferences.isEnabled(null))
        EnhancedThinkingPreferences.setEnabled(context, false)
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun explicitChoiceSurvivesAReadAndPreservesOtherSettings() {
        prefs.edit().putBoolean("local_only", true).putString("main_chat_id", "kept").commit()
        EnhancedThinkingPreferences.setEnabled(context, true)
        assertTrue(EnhancedThinkingPreferences.isEnabled(context))
        assertEquals(true, prefs.all[EnhancedThinkingPreferences.KEY])
        EnhancedThinkingPreferences.setEnabled(context, false)
        assertFalse(EnhancedThinkingPreferences.isEnabled(context))
        assertTrue(prefs.getBoolean("local_only", false))
        assertEquals("kept", prefs.getString("main_chat_id", null))
        assertEquals(3, prefs.all.size)
    }

    @Test fun malformedChoiceFailsClosedWithoutMigration() {
        prefs.edit().putString(EnhancedThinkingPreferences.KEY, "true").commit()
        assertFalse(EnhancedThinkingPreferences.isEnabled(context))
        assertEquals("true", prefs.getString(EnhancedThinkingPreferences.KEY, null))
    }
}
