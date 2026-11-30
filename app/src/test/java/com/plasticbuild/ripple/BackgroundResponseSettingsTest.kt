package com.plasticbuild.ripple

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BackgroundResponseSettingsTest {
    @Test fun newPreferenceContinuesRepliesButAnExplicitOffChoiceSurvives() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().remove(BackgroundResponseSettings.KEY).commit()
        assertTrue(BackgroundResponseSettings.enabled(app))
        prefs.edit().putBoolean(BackgroundResponseSettings.KEY, false).commit()
        assertFalse(BackgroundResponseSettings.enabled(app))
    }
}
