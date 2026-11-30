package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LumoModelSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    @Test fun longPressPreferenceOverridesAndRestoresSavedSelectionWithoutChangingIt() {
        LumoModelSettings.set(app, LumoModel.APERTUS)
        LumoModelSettings.togglePreferred(app, LumoModel.MAX)
        assertEquals(LumoModel.MAX, LumoModelSettings.preferred(app))
        assertEquals(LumoModel.MAX, LumoModelSettings.get(app))
        assertEquals(LumoModel.APERTUS, LumoModelSettings.selected(app))
        assertEquals("lumo-max", LumoProtocol.payload(listOf(LumoMessage("user", "fixture")), model = LumoModelSettings.get(app).id).getString("model"))
        LumoModelSettings.togglePreferred(app, LumoModel.LITE)
        assertEquals(LumoModel.LITE, LumoModelSettings.get(app))
        assertEquals(LumoModel.APERTUS, LumoModelSettings.selected(app))
        LumoModelSettings.togglePreferred(app, LumoModel.LITE)
        assertNull(LumoModelSettings.preferred(app))
        assertEquals(LumoModel.APERTUS, LumoModelSettings.get(app))
    }
    @Test fun pickerChoicesSerializeTheActualPublishedApiModelIds() {
        assertEquals(listOf("lumo-lite", "lumo-max", "apertus-15"), LumoModel.entries.map { it.id })
        for (choice in LumoModel.entries) {
            LumoModelSettings.set(app, choice)
            assertEquals(choice, LumoModelSettings.get(app))
            val payload = LumoProtocol.payload(listOf(LumoMessage("user", "fixture")),
                model = LumoModelSettings.get(app).id)
            assertEquals(choice.id, payload.getString("model"))
            assertFalse(payload.has("model_tier"))
            assertEquals("fixture", payload.getJSONArray("messages").getJSONObject(1).getString("content"))
        }
    }
    @Test fun missingOrObsoletePreferenceUsesRipplesInitialLiteChoice() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().remove(LumoModelSettings.KEY).commit()
        assertEquals(LumoModel.LITE, LumoModelSettings.get(app))
        prefs.edit().putString(LumoModelSettings.KEY, "invented-name").commit()
        assertEquals(LumoModel.LITE, LumoModelSettings.get(app))
    }
}
