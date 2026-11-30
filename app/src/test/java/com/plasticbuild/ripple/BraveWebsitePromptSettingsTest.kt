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
class BraveWebsitePromptSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("circle_custom", 0)
    @Before fun reset() { prefs.edit().clear().commit() }
    @Test fun defaultIsBoundedProposalGuidanceWithoutWritingPreferences() {
        assertEquals(BraveWebsitePromptSettings.DEFAULT, BraveWebsitePromptSettings.get(app))
        assertTrue(BraveWebsitePromptSettings.valid(BraveWebsitePromptSettings.DEFAULT))
        assertTrue(BraveWebsitePromptSettings.DEFAULT.contains("human review"))
        assertTrue(prefs.all.isEmpty())
    }
    @Test fun multilineUnicodeGuidancePersistsExactly() {
        val value = "Use concise proposals.\nPreserve Türkçe and 日本語 text.\tReview first.\r\n"
        assertTrue(BraveWebsitePromptSettings.set(app, value))
        assertEquals(value, BraveWebsitePromptSettings.get(app))
    }
    @Test fun invalidEditsCannotReplaceLastSavedInstructions() {
        assertTrue(BraveWebsitePromptSettings.set(app, "Saved guidance"))
        val before = prefs.all.toMap()
        listOf("", " \n\t", "x".repeat(4001), "bad\u0000control", "bad\u007fcontrol").forEach { value ->
            assertFalse(BraveWebsitePromptSettings.set(app, value))
            assertEquals("Saved guidance", BraveWebsitePromptSettings.get(app))
            assertEquals(before, prefs.all)
        }
        assertTrue(BraveWebsitePromptSettings.valid("x".repeat(4000)))
    }
    @Test fun missingOrCorruptSavedInstructionsUseDefaultWithoutRepairWrites() {
        prefs.edit().putInt(BraveWebsitePromptSettings.KEY, 5).commit()
        val before = prefs.all.toMap()
        assertEquals(BraveWebsitePromptSettings.DEFAULT, BraveWebsitePromptSettings.get(app))
        assertEquals(before, prefs.all)
        prefs.edit().putString(BraveWebsitePromptSettings.KEY, " ").commit()
        val blank = prefs.all.toMap()
        assertEquals(BraveWebsitePromptSettings.DEFAULT, BraveWebsitePromptSettings.get(app))
        assertEquals(blank, prefs.all)
    }
    @Test fun resetRemovesOnlyThisPromptOverride() {
        BraveWebsiteSettings.setUseForTranslation(app, true)
        assertTrue(BraveWebsitePromptSettings.set(app, "Custom guidance"))
        val expected = prefs.all.filterKeys { it != BraveWebsitePromptSettings.KEY }
        BraveWebsitePromptSettings.reset(app)
        assertEquals(expected, prefs.all)
        assertEquals(BraveWebsitePromptSettings.DEFAULT, BraveWebsitePromptSettings.get(app))
        assertTrue(BraveWebsiteSettings.useForTranslation(app))
    }
}
