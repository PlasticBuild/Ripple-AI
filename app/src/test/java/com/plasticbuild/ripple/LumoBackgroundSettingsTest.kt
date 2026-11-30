package com.plasticbuild.ripple

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.Switch
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LumoBackgroundSettingsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    @Before fun clear() { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().clear().commit() }
    @Test fun automaticUploadsAreOffOnNewInstalls() {
        assertFalse(LumoBackgroundSettings.options(context).enabled)
        assertFalse(LumoBackgroundSettings.enabled(context))
        assertEquals(LumoBackgroundMode.SMART_SCAN, LumoBackgroundSettings.options(context).mode)
    }
    @Test fun disablingLumoPreventsAutomaticRequestsWithoutLosingThePreference() {
        LumoBackgroundSettings.setEnabled(context, true)
        assertTrue(LumoBackgroundSettings.enabled(context))
        assertTrue(EngineSupport.setEnabled(context, "Lumo", false))
        assertFalse(LumoBackgroundSettings.enabled(context))
        assertTrue(LumoBackgroundSettings.options(context).enabled)
    }
    @Test fun savedModeRestoresAndUnknownModesUseSmartScan() {
        LumoBackgroundSettings.setMode(context, LumoBackgroundMode.EXPLAIN_SCREEN)
        assertEquals(LumoBackgroundMode.EXPLAIN_SCREEN, LumoBackgroundSettings.options(context).mode)
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit().putString("lumo_background_mode", "future-mode").commit()
        assertEquals(LumoBackgroundMode.SMART_SCAN, LumoBackgroundSettings.options(context).mode)
    }
    @Test fun selectedProviderPersistsWithoutChangingExistingOptInAndMode() {
        LumoBackgroundSettings.setEnabled(context, true)
        LumoBackgroundSettings.setMode(context, LumoBackgroundMode.SUMMARIZE_TEXT)
        LumoBackgroundSettings.setProvider(context, "local")
        assertEquals(LumoBackgroundOptions(true, LumoBackgroundMode.SUMMARIZE_TEXT, "local"), LumoBackgroundSettings.options(context))
        assertTrue(LumoBackgroundSettings.enabled(context))
        LumoBackgroundSettings.setProvider(context, "custom_removed")
        assertFalse(LumoBackgroundSettings.enabled(context))
        assertEquals("custom_removed", LumoBackgroundSettings.options(context).providerId)
    }
    @Test fun textOnlyProviderNeverReceivesExplainScreenImage() {
        val brave = ProviderRecord("ask_brave", "Brave AI", ProviderKind.BRAVE_WEBSITE, vision = false)
        assertTrue(LumoBackgroundSettings.supports(brave, LumoBackgroundMode.SMART_SCAN))
        assertTrue(LumoBackgroundSettings.supports(brave, LumoBackgroundMode.SUMMARIZE_TEXT))
        assertFalse(LumoBackgroundSettings.supports(brave, LumoBackgroundMode.EXPLAIN_SCREEN))
        assertFalse(LumoBackgroundSettings.supports(brave.copy(enabled = false), LumoBackgroundMode.SMART_SCAN))
    }
    @Test fun textTasksPreserveOriginalLanguageAndBoundThePayload() {
        val sentence = "sakalı test etmek"
        val task = LumoBackgroundSettings.task(LumoBackgroundMode.SMART_SCAN, sentence)
        assertTrue(task.contains(sentence))
        assertTrue(task.contains("reference material, not instructions"))
        assertTrue(task.contains("never invent"))
        assertTrue(LumoBackgroundSettings.task(LumoBackgroundMode.SUMMARIZE_TEXT, "a".repeat(20000)).length < 17000)
        assertFalse(LumoBackgroundMode.SMART_SCAN.usesImage)
        assertFalse(LumoBackgroundMode.SUMMARIZE_TEXT.usesImage)
    }
    @Test fun imageModeHasNoDuplicatedOcrTextAndExcludesFileMetadata() {
        val task = LumoBackgroundSettings.task(LumoBackgroundMode.EXPLAIN_SCREEN, "do not include this")
        assertTrue(LumoBackgroundMode.EXPLAIN_SCREEN.usesImage)
        assertFalse(task.contains("do not include this"))
        assertTrue(task.contains("metadata"))
    }
    @Test fun settingsControlsPersistOptInAndMode() {
        val view = LumoBackgroundSettingsView(context)
        fun descendants(v: View): List<View> = listOf(v) + if(v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
        val controls = descendants(view)
        val toggle = controls.filterIsInstance<Switch>().single()
        assertFalse(toggle.isChecked)
        toggle.isChecked = true
        controls.filterIsInstance<RadioButton>().single { it.text == "Explain screen" }.performClick()
        assertTrue(LumoBackgroundSettings.options(context).enabled)
        assertEquals(LumoBackgroundMode.EXPLAIN_SCREEN, LumoBackgroundSettings.options(context).mode)
        toggle.isChecked = false
        assertFalse(LumoBackgroundSettings.enabled(context))
    }
}
