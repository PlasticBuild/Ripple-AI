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
class InterfaceAnimationsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)
    @Before fun resetPreference() { prefs.edit().clear().commit() }

    @Test fun enabledByDefaultWithoutWritingOrChangingAnExistingTheme() {
        prefs.edit().putString(InterfaceTheme.KEY, ThemeStyle.MINERAL.id).commit()
        assertTrue(InterfaceAnimations.enabled(context))
        assertFalse(prefs.contains(InterfaceAnimations.KEY))
        assertEquals(ThemeStyle.MINERAL, InterfaceTheme.current(context))
    }

    @Test fun explicitDisabledSurvivesReadsAndMalformedValueDoesNotRewriteUserData() {
        InterfaceAnimations.setEnabled(context, false)
        repeat(3) { assertFalse(InterfaceAnimations.enabled(context)) }
        prefs.edit().putString(InterfaceAnimations.KEY, "future").commit()
        assertTrue(InterfaceAnimations.enabled(context))
        assertEquals("future", prefs.getString(InterfaceAnimations.KEY, null))
    }

    @Test fun everyVisibilitySystemAndPreferenceGateCanIndependentlyStopMotion() {
        fun allow(enabled: Boolean = true, resumed: Boolean = true, focused: Boolean = true,
            visible: Boolean = true, powerSave: Boolean = false, system: Boolean = true, active: Boolean = true) =
            InterfaceMotionPolicy.allowed(enabled, resumed, focused, visible, powerSave, system, active)
        assertTrue(allow())
        assertFalse(allow(enabled = false))
        assertFalse(allow(resumed = false))
        assertFalse(allow(focused = false))
        assertFalse(allow(visible = false))
        assertFalse(allow(powerSave = true))
        assertFalse(allow(system = false))
        assertFalse(allow(active = false))
    }

    @Test fun resumeDoesNotOverrideDisabledPreferenceOrBatterySaver() {
        assertFalse(InterfaceMotionPolicy.allowed(false, true, true, true, false, true))
        assertFalse(InterfaceMotionPolicy.allowed(true, true, true, true, true, true))
        assertTrue(InterfaceMotionPolicy.allowed(true, true, true, true, false, true))
    }
}
