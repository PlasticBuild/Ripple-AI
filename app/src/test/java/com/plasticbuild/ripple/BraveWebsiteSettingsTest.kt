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
class BraveWebsiteSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("circle_custom", 0)
    @Before fun reset() { prefs.edit().clear().commit() }
    @Test fun defaultTranslationIsOffAndReadingDoesNotWrite() {
        assertFalse(BraveWebsiteSettings.useForTranslation(app))
        assertTrue(prefs.all.isEmpty())
    }
    @Test fun translationPersistsWithoutChangingConsentOrOtherPreferences() {
        prefs.edit().putBoolean("assistant_local_only", true).putString("main_chat_id", "synthetic-chat").commit()
        val original = prefs.all.toMap()
        BraveWebsiteSettings.setUseForTranslation(app, true)
        assertTrue(BraveWebsiteSettings.useForTranslation(app))
        assertEquals(original, prefs.all.filterKeys { it !in BraveWebsiteSettings.keys })
        BraveWebsiteSettings.setUseForTranslation(app, false)
        assertFalse(BraveWebsiteSettings.useForTranslation(app))
    }
    @Test fun corruptValuesFallBackWithoutRepairWrites() {
        prefs.edit().putString(BraveWebsiteSettings.TRANSLATION_KEY, "true").commit()
        val before = prefs.all.toMap()
        assertFalse(BraveWebsiteSettings.useForTranslation(app))
        assertEquals(before, prefs.all)
    }

    @Test fun translationSelectorAndLegacySwitchAgreeWithoutWritingDuringMigrationReads() {
        prefs.edit().putBoolean(BraveWebsiteSettings.TRANSLATION_KEY,true).commit()
        val before=prefs.all.toMap()
        assertEquals(ProcessingMode.BRAVE,ProcessingSettings.translationPreferred(app))
        assertEquals(before,prefs.all)
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.LOCAL_AI)
        assertFalse(BraveWebsiteSettings.useForTranslation(app))
        assertEquals(ProcessingMode.LOCAL_AI,ProcessingSettings.translationPreferred(app))
        BraveWebsiteSettings.setUseForTranslation(app,true)
        assertEquals(ProcessingMode.BRAVE,ProcessingSettings.translationPreferred(app))
        BraveWebsiteSettings.setUseForTranslation(app,false)
        assertEquals(ProcessingMode.LOCAL,ProcessingSettings.translationPreferred(app))
    }

}
