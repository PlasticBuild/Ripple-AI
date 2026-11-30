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
class RamblerPreferencesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("circle_custom", 0)
    @Before fun reset() { prefs.edit().clear().commit() }

    @Test fun defaultOffReadingDoesNotWriteAMigrationOrEnableAnything() {
        assertEquals(RamblerMode.OFF, RamblerPreferences.capture(app))
        assertTrue(prefs.all.isEmpty())
        repeat(3) { assertEquals(RamblerMode.OFF, RamblerPreferences.capture(app)) }
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun malformedOrUnknownStoredValuesFailClosedWithoutMutatingThem() {
        listOf<(android.content.SharedPreferences.Editor) -> Unit>(
            { it.putBoolean(RamblerPreferences.KEY, true) }, { it.putInt(RamblerPreferences.KEY, 1) },
            { it.putLong(RamblerPreferences.KEY, 1L) }, { it.putFloat(RamblerPreferences.KEY, 1f) },
            { it.putStringSet(RamblerPreferences.KEY, setOf("always")) },
            { it.putString(RamblerPreferences.KEY, "ALWAYS") }, { it.putString(RamblerPreferences.KEY, "always ") },
            { it.putString(RamblerPreferences.KEY, "") }, { it.putString(RamblerPreferences.KEY, "unknown") }
        ).forEach { put ->
            val edit = prefs.edit().clear(); put(edit); assertTrue(edit.commit())
            val before = prefs.all.toMap()
            assertEquals(RamblerMode.OFF, RamblerPreferences.capture(app))
            assertEquals(before, prefs.all)
        }
    }

    @Test fun eachExplicitModeRoundTripsWithOnlyTheOnePreferenceChanged() {
        prefs.edit().putBoolean("chat_local_only", true).putString("local_ai_model_profile", "max_quality")
            .putBoolean("local_automatic_tasking", false).commit()
        val untouched = prefs.all.toMap()
        RamblerMode.entries.forEach { choice ->
            RamblerPreferences.setMode(app, choice)
            assertEquals(choice, RamblerPreferences.capture(app))
            assertEquals(choice.storageValue, prefs.getString(RamblerPreferences.KEY, null))
            assertEquals(untouched, prefs.all.filterKeys { it != RamblerPreferences.KEY })
        }
        assertEquals(4, prefs.all.size)
    }

    @Test fun stableStorageIdsAndVisibleChoicesAreUnambiguous() {
        assertEquals(listOf("off", "always", "long_or_handoff", "long_or_handoff_or_reply"), RamblerMode.entries.map { it.storageValue })
        assertEquals(listOf("Off", "Always", "Long messages or model handoffs", "Long messages, handoffs or long replies"), RamblerMode.entries.map { it.title })
        assertEquals("rambler_mode", RamblerPreferences.KEY)
    }
}
