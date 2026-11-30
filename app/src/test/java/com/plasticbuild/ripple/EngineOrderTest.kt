package com.plasticbuild.ripple

import android.content.Context
import com.plasticbuild.ripple.data.SearchEngine
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class EngineOrderTest {
    @Before fun reset() {
        val app=RuntimeEnvironment.getApplication()
        app.getSharedPreferences("circle_custom",0).edit().clear().commit()
        app.getSharedPreferences("ui_prefs",0).edit().clear().commit()
    }
    @Test fun savedLumoPositionIsSharedBySettingsResultsAndTextChooser() {
        val context=RuntimeEnvironment.getApplication()
        context.getSharedPreferences("circle_custom",Context.MODE_PRIVATE).edit().clear().commit()
        EngineSupport.setEnabled(context,"Google",true)
        EngineSupport.setEnabled(context,"TinEye",true)
        val prefs=context.getSharedPreferences("ui_prefs",Context.MODE_PRIVATE)
        prefs.edit().putString("search_engine_order","Google,TinEye,Lumo,Bing,Yandex").commit()
        assertEquals(listOf("Google","Lumo","Local AI","Brave AI","Duck.ai"),EngineSupport.orderedNames(context))
        assertEquals(listOf("Google","Lumo","Local AI","Brave AI","Duck.ai"),SearchEngine.ordered(context).map{it.name})
        assertEquals(listOf("Google","Lumo","Local AI","Brave AI","Duck.ai"),SearchSupport.destinations(context))
        prefs.edit().putString("search_engine_order","TinEye,Google,Bing,Yandex,Lumo").commit()
        assertEquals(listOf("Google","Lumo","Local AI","Brave AI","Duck.ai"),SearchEngine.ordered(context,false).map{it.name})
        prefs.edit().putString("search_engine_order","Lumo,TinEye,Google,Bing,Yandex").commit()
        assertEquals("Lumo",EngineSupport.orderedNames(context).first())
    }
    @Test fun oldOrMalformedOrderIsCompletedWithoutPinningOrDuplicates() {
        val context=RuntimeEnvironment.getApplication()
        context.getSharedPreferences("ui_prefs",Context.MODE_PRIVATE).edit().putString("search_engine_order","Yandex,Google,unknown,Google").commit()
        assertEquals(listOf("Google","Local AI","Brave AI","Lumo","Duck.ai"),EngineSupport.orderedNames(context))
        assertNull(SearchEngine.fromName("Yandex"))
        assertFalse(EngineSupport.enabled(context,"Yandex"))
    }
    @Test fun googleTextSearchStartsInAllAndPreservesUnicodeQuery() {
        val url=android.net.Uri.parse(SearchSupport.textUrl("Google","sakalı test etmek & 中文"))
        assertNull(url.getQueryParameter("udm"))
        assertEquals("sakalı test etmek & 中文",url.getQueryParameter("q"))
        assertTrue(GoogleAllEntry.isAll(url.toString()))
        assertFalse(GoogleAllEntry.isAll("https://www.google.com/search?udm=50"))
        assertFalse(GoogleAllEntry.isAll("https://www.google.com/search?udm=2"))
        assertFalse(GoogleAllEntry.isAll("https://www.google.com/search?tbm=isch"))
        assertFalse(GoogleAllEntry.isAll("https://evil.test/search"))
    }

    @Test fun freshDefaultsAreLocalFirstWithOnlyRequestedEnginesEnabledAndReadOnly() {
        val app=RuntimeEnvironment.getApplication()
        assertEquals(listOf("Local AI","Brave AI","Lumo","Google","Duck.ai"),EngineSupport.orderedNames(app))
        assertEquals(listOf("Local AI","Brave AI","Lumo","Duck.ai"),SearchEngine.ordered(app).map { it.name })
        assertFalse(EngineSupport.enabled(app,"Google")); assertFalse(EngineSupport.enabled(app,"TinEye"))
        assertTrue(app.getSharedPreferences("circle_custom",0).all.isEmpty())
        assertTrue(app.getSharedPreferences("ui_prefs",0).all.isEmpty())
    }
    @Test fun retiredBingAndAllDisabledLegacyStateCannotSelectASilentOnlineFallback() {
        val app=RuntimeEnvironment.getApplication()
        val prefs=app.getSharedPreferences("circle_custom",0)
        val edit=prefs.edit().putBoolean("engine_enabled_Bing",true).putBoolean("engine_enabled_TinEye",true)
        EngineSupport.NAMES.filterNot { it == AskBraveBrowser.NAME }.forEach { edit.putBoolean("engine_enabled_"+it,false) }
        edit.putBoolean("engine_enabled_Ask Brave",false); edit.commit()
        val before=prefs.all.toMap()
        assertEquals(listOf("Local AI"),SearchEngine.ordered(app).map { it.name })
        assertFalse(EngineSupport.enabled(app,"Bing")); assertNull(SearchEngine.fromName("Bing"))
        assertFalse(EngineSupport.setEnabled(app,"Bing",true))
        assertFalse(EngineSupport.enabled(app,"TinEye")); assertNull(SearchEngine.fromName("TinEye"))
        assertFalse(EngineSupport.setEnabled(app,"TinEye",true))
        assertEquals(before,prefs.all)
    }

    @Test fun everyEnabledBuiltinCanBecomeTheSavedInitialEngineWithoutChangingEnablement() {
        val app = RuntimeEnvironment.getApplication()
        EngineSupport.NAMES.forEach { assertTrue(EngineSupport.setEnabled(app, it, true)) }
        val enablement = app.getSharedPreferences("circle_custom", 0).all.toMap()
        for (name in EngineSupport.NAMES.reversed()) {
            assertTrue(EngineSupport.startWith(app, name))
            assertEquals(name, EngineSupport.orderedNames(app).first())
            assertEquals(name, SearchEngine.ordered(app).first().name)
            assertEquals(enablement, app.getSharedPreferences("circle_custom", 0).all)
        }
        val saved = app.getSharedPreferences("ui_prefs", 0).getString("search_engine_order", null)
        assertEquals(EngineSupport.orderedNames(app).joinToString(","), saved)
        assertEquals(setOf("search_engine_order"), app.getSharedPreferences("ui_prefs", 0).all.keys)
    }

    @Test fun disabledUnknownOrRetiredInitialChoiceDoesNotWriteOrEnableAnEngine() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("ui_prefs", 0)
        prefs.edit().putString("search_engine_order", "Google,Lumo,Local AI").commit()
        val before = prefs.all.toMap()
        val enablement = app.getSharedPreferences("circle_custom", 0).all.toMap()
        for (name in listOf("Google", "unknown", "TinEye", "Bing")) assertFalse(EngineSupport.startWith(app, name))
        assertEquals(before, prefs.all)
        assertEquals(enablement, app.getSharedPreferences("circle_custom", 0).all)
        assertEquals("Lumo", SearchEngine.ordered(app).first().name)
    }

    @Test fun anAlreadyFirstChoiceIsReadOnlyAndLegacyBraveNamesRemainOneStableEntry() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("ui_prefs", 0)
        assertTrue(EngineSupport.startWith(app, "Local AI"))
        assertTrue(prefs.all.isEmpty())
        prefs.edit().putString("search_engine_order", "Ask Brave,Google,Brave AI,Lumo").commit()
        assertTrue(EngineSupport.startWith(app, AskBraveBrowser.LEGACY_NAME))
        assertEquals(AskBraveBrowser.NAME, SearchEngine.ordered(app).first().name)
        assertEquals(1, EngineSupport.orderedNames(app).count { it == AskBraveBrowser.NAME })
    }

    @Test fun movingAnEnabledEngineFirstKeepsDisabledRowsDisabled() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("ui_prefs", 0)
        prefs.edit().putString("search_engine_order", "Google,Lumo,Local AI").commit()
        assertFalse(EngineSupport.enabled(app, "Google"))
        assertEquals("Lumo", SearchEngine.ordered(app).first().name)
        assertTrue(EngineSupport.startWith(app, "Duck.ai"))
        assertEquals("Duck.ai", SearchEngine.ordered(app).first().name)
        assertTrue(EngineSupport.orderedNames(app).contains("Google"))
        assertFalse(EngineSupport.enabled(app, "Google"))
    }

    @Test fun customWebsiteCanStartFutureCapturesButDisabledOrDeletedWebsiteCannot() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("ui_prefs", 0)
        val record = CustomBrowserEngines.save(app, null, "Synthetic initial site", "https://example.org/search?q={query}")
        try {
            val registry = app.getSharedPreferences("circle_custom", 0)
            val savedRegistry = requireNotNull(registry.getString(CustomBrowserEngines.KEY, null))
            registry.edit().remove(CustomBrowserEngines.KEY).commit()
            CustomBrowserEngines.initialize(app)
            registry.edit().putString(CustomBrowserEngines.KEY, savedRegistry).commit()
            val enablement = registry.all.toMap()
            assertTrue(EngineSupport.startWith(app, record.id))
            assertEquals(enablement, app.getSharedPreferences("circle_custom", 0).all)
            CustomBrowserEngines.initialize(app)
            assertEquals(record.id, SearchEngine.ordered(app).first().name)
            assertTrue(SearchEngine.ordered(app).first() is SearchEngine.CustomBrowser)
            assertTrue(EngineSupport.setEnabled(app, record.id, false))
            val disabledOrder = prefs.all.toMap()
            assertFalse(EngineSupport.startWith(app, record.id))
            assertEquals(disabledOrder, prefs.all)
            assertNotEquals(record.id, SearchEngine.ordered(app).first().name)
            CustomBrowserEngines.delete(app, record.id)
            val deletedOrder = prefs.all.toMap()
            assertFalse(EngineSupport.startWith(app, record.id))
            assertEquals(deletedOrder, prefs.all)
        } finally { CustomBrowserEngines.delete(app, record.id) }
    }

    @Test fun pendingCustomDefaultUsesRawDisabledEntriesRatherThanTheLocalSafetyFallback() {
        val app = RuntimeEnvironment.getApplication()
        val order = app.getSharedPreferences("ui_prefs", 0)
        val enabled = app.getSharedPreferences("circle_custom", 0)
        val edit = enabled.edit()
        EngineSupport.NAMES.forEach { name ->
            edit.putBoolean("engine_enabled_" + (if (name == AskBraveBrowser.NAME) AskBraveBrowser.LEGACY_NAME else name), false)
        }
        edit.commit()
        order.edit().putString("search_engine_order", "Local AI,Google,custom_waiting,Lumo").commit()
        assertTrue(EngineSupport.enabled(app, "Local AI")) // Known registry is empty: this is only its safety fallback.
        val beforeOrder = order.all.toMap(); val beforeEnabled = enabled.all.toMap()
        assertTrue(EngineSupport.preferredDefaultNeedsProviderRecords(app))
        assertEquals(beforeOrder, order.all); assertEquals(beforeEnabled, enabled.all)
        enabled.edit().putBoolean("engine_enabled_custom_waiting", false).commit()
        assertFalse(EngineSupport.preferredDefaultNeedsProviderRecords(app))
    }

    @Test fun anEnabledKnownEngineBeforeACustomDefaultDoesNotNeedProviderRecords() {
        val app = RuntimeEnvironment.getApplication()
        val order = app.getSharedPreferences("ui_prefs", 0)
        order.edit().putString("search_engine_order", "unknown,TinEye,Google,Ask Brave,custom_waiting").commit()
        assertFalse(EngineSupport.preferredDefaultNeedsProviderRecords(app))
        order.edit().putString("search_engine_order", "custom_waiting,Ask Brave").commit()
        assertTrue(EngineSupport.preferredDefaultNeedsProviderRecords(app))
    }

    @Test fun aSavedEnabledBrowserBeforeACustomProviderDoesNotWaitForProviderMetadata() {
        val app = RuntimeEnvironment.getApplication()
        val record = CustomBrowserEngines.save(app, null, "Synthetic ready browser", "https://example.org/search?q={query}")
        try {
            app.getSharedPreferences("ui_prefs", 0).edit()
                .putString("search_engine_order", "Google,${record.id},custom_waiting").commit()
            assertFalse(EngineSupport.preferredDefaultNeedsProviderRecords(app))
            assertTrue(EngineSupport.setEnabled(app, record.id, false))
            assertTrue(EngineSupport.preferredDefaultNeedsProviderRecords(app))
        } finally { CustomBrowserEngines.delete(app, record.id) }
    }

    @Test fun anEnabledCustomBrowserPreventsLocalAiFromBeingForcedBackOn() {
        val app = RuntimeEnvironment.getApplication()
        val record = CustomBrowserEngines.save(app, null, "Synthetic only browser", "https://example.org/search?q={query}")
        try {
            EngineSupport.NAMES.forEach { assertTrue(EngineSupport.setEnabled(app, it, false)) }
            assertFalse(EngineSupport.enabled(app, "Local AI"))
            assertEquals(listOf(record.id), SearchEngine.ordered(app).map { it.name })
            assertFalse(EngineSupport.setEnabled(app, record.id, false)) // Keep the one eligible destination.
            CustomBrowserEngines.delete(app, record.id)
            assertEquals(listOf("Local AI"), SearchEngine.ordered(app).map { it.name })
        } finally { CustomBrowserEngines.delete(app, record.id) }
    }

}
