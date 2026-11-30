package com.plasticbuild.ripple

import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FunModePreferencesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)
    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun absentOrInvalidSelectionDefaultsToOffWithoutWriting() {
        assertEquals(FunMode.OFF, FunModePreferences.selection(context))
        assertTrue(prefs.all.isEmpty())
        prefs.edit().putInt(FunModePreferences.KEY, 7).commit()
        assertEquals(FunMode.OFF, FunModePreferences.selection(context))
        assertEquals(7, prefs.getInt(FunModePreferences.KEY, 0))
        prefs.edit().putString(FunModePreferences.KEY, "future-mode").commit()
        assertEquals(FunMode.OFF, FunModePreferences.selection(context))
        assertEquals("future-mode", prefs.getString(FunModePreferences.KEY, null))
    }

    @Test fun oneExclusiveChoicePersistsAndOtherSettingsRemainExact() {
        prefs.edit().putString("main_chat_id", "synthetic").putBoolean("keep_ghost_mode_on", true).commit()
        FunModePreferences.save(context, FunMode.MATT)
        assertEquals(FunMode.MATT, FunModePreferences.selection(context))
        FunModePreferences.save(context, FunMode.JJ)
        assertEquals(FunMode.JJ, FunModePreferences.selection(context.createConfigurationContext(context.resources.configuration)))
        assertEquals("synthetic", prefs.getString("main_chat_id", null))
        assertTrue(prefs.getBoolean("keep_ghost_mode_on", false))
        assertEquals(setOf("main_chat_id", "keep_ghost_mode_on", FunModePreferences.KEY), prefs.all.keys)
    }

    @Test fun actualSessionEventsNeverPersistCountersOrGhostState() {
        FunModePreferences.save(context, FunMode.JJ)
        val before = prefs.all.toMap()
        val ghost = FunModeSession()
        repeat(6) { id -> ghost.acceptedUserMessage("synthetic-$id", FunModeMessageSource.VOICE, FunMode.JJ, id.toLong())?.let {
            ghost.takeNotice(it, FunModePreferences.selection(context))
        } }
        ghost.close()
        assertEquals(before, prefs.all)
    }

    @Test fun jjVenmoChoiceOnlyChangesTheTipDestinationAndCanBeReversed() {
        val owner = DonationView.destination(context.getString(R.string.donation_url))
        assertFalse(FunModePreferences.jjVenmo(context))
        assertEquals(owner, FunModeDonation.destination(context, forTip = true))
        FunModePreferences.saveJjVenmo(context, true)
        assertEquals("https://venmo.com/u/James-Carmichael-55", FunModeDonation.destination(context, forTip = true).toString())
        assertEquals(owner, FunModeDonation.destination(context))
        FunModePreferences.saveJjVenmo(context, false)
        assertEquals(owner, FunModeDonation.destination(context, forTip = true))
    }
}
