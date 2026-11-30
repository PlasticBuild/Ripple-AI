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
class ChatTopFadeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("circle_custom", 0)
    @Before fun reset() { prefs.edit().clear().commit() }
    @Test fun defaultFadeEnabledWithoutWritesAndMalformedValueFallsBack() {
        assertEquals(96, ChatTopFade.extent(app)); assertTrue(prefs.all.isEmpty())
        prefs.edit().putString(ChatTopFade.KEY, "bad").commit()
        val before = prefs.all.toMap()
        assertEquals(96, ChatTopFade.extent(app)); assertEquals(before, prefs.all)
    }
    @Test fun zeroDisablesAndBoundsDoNotChangeOtherAppearanceChoices() {
        prefs.edit().putBoolean("oled_black", true).putInt("overlay_edge_breathing_ms", 1800).commit()
        ChatTopFade.setExtent(app, -1); assertEquals(0, ChatTopFade.extent(app))
        ChatTopFade.setExtent(app, Int.MAX_VALUE); assertEquals(200, ChatTopFade.extent(app))
        assertTrue(prefs.getBoolean("oled_black", false))
        assertEquals(1800, prefs.getInt("overlay_edge_breathing_ms", 0))
    }
}
