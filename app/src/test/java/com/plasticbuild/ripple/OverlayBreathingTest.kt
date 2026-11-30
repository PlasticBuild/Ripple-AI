package com.plasticbuild.ripple

import androidx.compose.runtime.mutableLongStateOf
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayBreathingTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)
    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun defaultAndMalformedPeriodReadsDoNotMigrateOrWrite() {
        assertEquals(4200, OverlayHazePreferences.breathingMillis(context))
        assertEquals(4200, OverlayHazePreferences.breathingMillis(null))
        OverlayHazePreferences.setBreathingMillis(context, 4200)
        assertTrue(prefs.all.isEmpty())
        prefs.edit().putString(OverlayHazePreferences.BREATHING_SPEED_KEY, "invalid").commit()
        val before = prefs.all.toMap()
        assertEquals(4200, OverlayHazePreferences.breathingMillis(context))
        assertEquals(before, prefs.all)
    }

    @Test fun periodIsBoundedAndSurvivesOffWithoutChangingEntranceOrPrivacy() {
        prefs.edit().putBoolean("synthetic_private_choice", true).commit()
        OverlayHazePreferences.setSpeedMillis(context, 1250)
        OverlayHazePreferences.setBreathingMillis(context, Int.MIN_VALUE)
        assertEquals(1000, OverlayHazePreferences.breathingMillis(context))
        OverlayHazePreferences.setBreathingMillis(context, Int.MAX_VALUE)
        assertEquals(20000, OverlayHazePreferences.breathingMillis(context))
        OverlayHazePreferences.setEdgeBreathing(context, false)
        assertEquals(20000, OverlayHazePreferences.breathingMillis(context))
        OverlayHazePreferences.setEdgeBreathing(context, true)
        assertEquals(20000, OverlayHazePreferences.breathingMillis(context))
        assertEquals(1250, OverlayHazePreferences.speedMillis(context))
        assertTrue(prefs.getBoolean("synthetic_private_choice", false))
        val state = OverlayHazePreferences.read(context)
        assertEquals(20000, state.options(false).breathingMillis)
        assertEquals(20000, state.options(true).breathingMillis)
    }

    @Test fun idleEdgesKeepLegacyPreferencesButNeverAdvanceAPerimeterPhase() {
        val now = mutableLongStateOf(1500L)
        val frame = CaptureEffectFrame(OverlayHazeOptions(false, true, 900, 2000), true,
            null, 1000L, now)
        assertEquals(0f, frame.breathPhase, 0f)
        assertEquals(0f, frame.idlePhase, 0f)
        now.longValue = 3000L
        assertEquals(0f, frame.breathPhase, .00001f)
        now.longValue = 3500L
        assertEquals(0f, frame.breathPhase, 0f)
        assertFalse(frame.options.needsClock(true, false))
        val still = CaptureEffectFrame(OverlayHazeOptions(false, true, 900, 2000), false,
            null, 1000L, now)
        assertEquals(0f, still.breathPhase, 0f)
    }

    @Test fun finiteEntranceStillReachesItsEndWithEdgesEnabledAndDoesNotUseLegacyBreathing() {
        val now = mutableLongStateOf(1450L)
        val frame = CaptureEffectFrame(OverlayHazeOptions(true, true, 900, 2000), true,
            CaptureEffectSession(1000L), 1000L, now)
        assertEquals(.5f, frame.progress, .00001f)
        now.longValue = 1900L
        assertEquals(1f, frame.progress, 0f)
        assertEquals(Float.POSITIVE_INFINITY, frame.chromeRadius(400f, 800f), 0f)
        assertEquals(0f, frame.breathPhase, 0f)
    }

    @Test fun brightnessVariesSpatiallyAndWrapsWithoutAnEdgeOrCycleSeam() {
        val geometry = OverlayHazeGeometry
        assertTrue(geometry.spatialBreathingStrength(0f, 0f) > geometry.spatialBreathingStrength(.5f, 0f))
        for (step in 0..100) {
            val phase = step / 100f
            assertEquals(geometry.spatialBreathingStrength(0f, phase), geometry.spatialBreathingStrength(1f, phase), .00001f)
            assertEquals(geometry.spatialBreathingStrength(phase, phase), geometry.spatialBreathingStrength(0f, 0f), .00001f)
            assertEquals(geometry.spatialBreathingStrength(.25f, phase), geometry.spatialBreathingStrength(.25f, phase + 1f), .00001f)
            assertTrue(geometry.spatialBreathingStrength(.25f, phase) in .67999f..1.00001f)
        }
        assertEquals(1f, geometry.spatialBreathingStrength(Float.NaN, 0f), 0f)
        assertEquals(1f, geometry.spatialBreathingStrength(0f, Float.POSITIVE_INFINITY), 0f)
    }
}
