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
@Config(sdk = [35], manifest = Config.NONE)
class LocalAutomaticTaskingPreferencesTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    @Before fun clear() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun freshInstallDefaultsOnButMissingContextDoesNotAuthorizeWork() {
        assertTrue(LocalAutomaticTaskingPreferences.enabled(app))
        assertFalse(LocalAutomaticTaskingPreferences.enabled(null))
    }

    @Test fun explicitChoicePersistsWithoutChangingModelOrPrivacyChoices() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putString("local_ai_profile", "quality").putBoolean("local_only", true).commit()
        val before = prefs.all.toMap()
        LocalAutomaticTaskingPreferences.setEnabled(app, false)
        assertFalse(LocalAutomaticTaskingPreferences.enabled(app.createPackageContext(app.packageName, 0)))
        assertEquals(before, prefs.all.filterKeys { it != LocalAutomaticTaskingPreferences.KEY })
        LocalAutomaticTaskingPreferences.setEnabled(app, true)
        assertTrue(LocalAutomaticTaskingPreferences.enabled(app))
    }

    @Test fun malformedPreferenceFailsClosedAndExplicitChoiceRepairsIt() {
        app.getSharedPreferences("circle_custom", 0).edit().putString(LocalAutomaticTaskingPreferences.KEY, "true").commit()
        assertFalse(LocalAutomaticTaskingPreferences.enabled(app))
        LocalAutomaticTaskingPreferences.setEnabled(app, true)
        assertTrue(LocalAutomaticTaskingPreferences.enabled(app))
    }
}
