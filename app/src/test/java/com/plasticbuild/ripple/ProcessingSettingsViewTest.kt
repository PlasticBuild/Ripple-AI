package com.plasticbuild.ripple

import android.widget.RadioGroup
import android.widget.Switch
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class ProcessingSettingsViewTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val prefs get()=app.getSharedPreferences("circle_custom",0)
    @Before fun reset(){prefs.edit().clear().commit()}
    @Test fun sharedDefaultsHaveNoCompetingFeatureSwitchesAndDoNotWriteOnOpen(){
        val before=prefs.all.toMap()
        val view=ProcessingSettingsView(app)
        val children=(0 until view.childCount).map(view::getChildAt)
        assertTrue(children.none { it is Switch })
        assertEquals(3,children.filterIsInstance<RadioGroup>().size)
        assertEquals(before,prefs.all)
    }
    @Test fun choosingDisabledAssistancePreservesTheOptOutUntilExplicitEnable(){
        ProcessingSettings.setCopyEnabled(app,false)
        val before=prefs.all.toMap()
        assertFalse(ProcessingSettings.applyDefault(app,ProcessingMode.ONLINE,false))
        assertEquals(before,prefs.all)
        assertEquals(ProcessingMode.LOCAL,ProcessingSettings.preferred(app))
        assertTrue(ProcessingSettings.applyDefault(app,ProcessingMode.ONLINE,false,enableFeature=true))
        assertTrue(ProcessingSettings.copyEnabled(app))
        assertTrue(ProcessingSettings.translationEnabled(app))
        assertFalse(ProcessingSettings.braveCopyEnabled(app))
    }
    @Test fun explicitEnableChangesOnlyTheChosenFeatureAndKeepsPrivacyChoices(){
        prefs.edit().putBoolean("assistant_local_only",true).putString("main_chat_id","synthetic-chat").commit()
        assertTrue(ProcessingSettings.applyDefault(app,ProcessingMode.BRAVE,true,enableFeature=true))
        assertTrue(ProcessingSettings.braveTranslationEnabled(app))
        assertFalse(ProcessingSettings.braveCopyEnabled(app))
        assertEquals(ProcessingMode.LOCAL,ProcessingSettings.preferred(app))
        assertTrue(prefs.getBoolean("assistant_local_only",false))
        assertEquals("synthetic-chat",prefs.getString("main_chat_id",null))
    }
    @Test fun canonicalTranslationChoiceWinsEveryStaleLegacyCombinationWithoutReadWrites(){
        for(mode in ProcessingMode.entries){
            prefs.edit().putString(ProcessingSettings.TRANSLATION_DEFAULT_KEY,mode.name)
                .putBoolean(BraveWebsiteSettings.TRANSLATION_KEY,true).commit()
            val before=prefs.all.toMap()
            assertEquals(mode,ProcessingSettings.translationPreferred(app))
            assertEquals(mode==ProcessingMode.BRAVE,BraveWebsiteSettings.useForTranslation(app))
            assertEquals(before,prefs.all)
        }
    }
    @Test fun legacyFallbackAndMalformedCanonicalValuesNeverMigrateDuringReads(){
        prefs.edit().putBoolean(BraveWebsiteSettings.TRANSLATION_KEY,true).commit()
        assertEquals(ProcessingMode.BRAVE,ProcessingSettings.translationPreferred(app))
        prefs.edit().putInt(ProcessingSettings.TRANSLATION_DEFAULT_KEY,99).commit()
        val before=prefs.all.toMap()
        assertEquals(ProcessingMode.LOCAL,ProcessingSettings.translationPreferred(app))
        assertEquals(before,prefs.all)
    }
    @Test fun oldBraveDisableCannotOverwriteAnotherChosenDefault(){
        ProcessingSettings.setTranslationPreferred(app,ProcessingMode.LOCAL_AI)
        BraveWebsiteSettings.setUseForTranslation(app,false)
        assertEquals(ProcessingMode.LOCAL_AI,ProcessingSettings.translationPreferred(app))
        assertFalse(prefs.contains(BraveWebsiteSettings.TRANSLATION_KEY))
    }
}
