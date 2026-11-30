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
class LocalReplyLimitPreferencesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)
    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun defaultIs300AndThinkingOffWithoutAnyWrite() {
        assertEquals(LocalReplyPolicy(300), LocalReplyLimitPreferences.capture(context))
        assertEquals(300, LocalReplyLimitPreferences.limit(context)); assertTrue(prefs.all.isEmpty())
    }

    @Test fun malformedOrOutOfRangeValuesFallBackWithoutMigration() {
        for (value in listOf(0, 49, 8001, Int.MAX_VALUE)) {
            prefs.edit().putInt(LocalReplyLimitPreferences.LIMIT_KEY, value).putString(LocalReplyLimitPreferences.THINKING_KEY, "true").commit()
            val before = prefs.all.toMap()
            assertEquals(LocalReplyPolicy(300), LocalReplyLimitPreferences.capture(context)); assertEquals(before, prefs.all)
        }
        prefs.edit().putString(LocalReplyLimitPreferences.LIMIT_KEY, "800").commit()
        assertEquals(300, LocalReplyLimitPreferences.limit(context))
    }

    @Test fun admittedReplyKeepsItsChoiceWhenUserChangesTheNextReply() {
        LocalReplyLimitPreferences.setLimit(context, 50)
        val first = LocalReplyLimitPreferences.capture(context)
        LocalReplyLimitPreferences.setThinking(context, true)
        assertEquals(LocalReplyPolicy(50), first)
        assertEquals(LocalReplyPolicy(null, true), LocalReplyLimitPreferences.capture(context))
        LocalReplyLimitPreferences.setLimit(context, 8000)
        LocalReplyLimitPreferences.setThinking(context, false)
        assertEquals(LocalReplyPolicy(8000), LocalReplyLimitPreferences.capture(context))
    }

    @Test fun savedThinkingDefaultUsesTheExistingKeyAndSurvivesANewContext() {
        val admitted = LocalReplyLimitPreferences.capture(context)
        LocalReplyLimitPreferences.setThinking(context, true)
        val reopened = context.createConfigurationContext(context.resources.configuration)
        assertEquals(true, reopened.getSharedPreferences("circle_custom", 0).all[LocalReplyLimitPreferences.THINKING_KEY])
        assertEquals(LocalReplyPolicy(null, true), LocalReplyLimitPreferences.capture(reopened))
        assertEquals(LocalReplyPolicy(300), admitted)
        assertFalse(EnhancedThinkingPreferences.isEnabled(reopened))
        assertEquals("Boolean", PortableSettingsKeys.types[LocalReplyLimitPreferences.THINKING_KEY])
    }

    @Test fun editsPreserveOtherPreferencesAndRejectInvalidWrites() {
        prefs.edit().putString("main_chat_id", "kept").putBoolean("local_only", true).commit()
        assertTrue(runCatching { LocalReplyLimitPreferences.setLimit(context, 49) }.isFailure)
        LocalReplyLimitPreferences.setLimit(context, 450); LocalReplyLimitPreferences.setThinking(context, true)
        assertEquals("kept", prefs.getString("main_chat_id", null)); assertTrue(prefs.getBoolean("local_only", false))
        assertEquals(4, prefs.all.size)
    }
}
