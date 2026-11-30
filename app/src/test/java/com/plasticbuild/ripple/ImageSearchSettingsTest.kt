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
class ImageSearchSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("circle_custom", 0)
    @Before fun reset() { prefs.edit().clear().commit() }

    @Test fun unconfiguredSearxngIsAbsentFromDefaultsAndPickerWithoutRewritingSavedChoices() {
        assertEquals(VisualAppearanceLookup.SOURCES.filterNot { it == OnlineSource.SEARXNG }, ImageSearchSettings.sources(app))
        assertFalse(prefs.contains(ImageSearchSettings.KEY))
        assertFalse(OnlineSourceSettings.enabled(app, OnlineSource.SEARXNG))
        val match = SettingsSearch.find("image search sources").first()
        assertEquals("imagesearch", match.id); assertEquals("tools", match.category)
    }
    @Test fun removedOnlySelectionUsesCurrentDefaultsWithoutRevivingTheOldEngine() {
        assertFalse(OnlineSource.SEARXNG in ImageSearchSettings.pickerSources(app))
        prefs.edit().putStringSet(ImageSearchSettings.KEY, setOf("SEARXNG"))
            .putString("assistant_searxng_endpoint", "https://search.example.org/custom")
            .putBoolean("assistant_searxng_sources", true).commit()
        val before = prefs.all.toMap()
        OnlineSourceSettings.setEnabled(app, OnlineSource.SEARXNG, true)
        assertFalse(OnlineSourceSettings.enabled(app, OnlineSource.SEARXNG))
        assertEquals(VisualAppearanceLookup.SOURCES, ImageSearchSettings.sources(app))
        assertFalse(OnlineSource.SEARXNG in ImageSearchSettings.pickerSources(app))
        assertThrows(IllegalArgumentException::class.java) { ImageSearchSettings.setSources(app, listOf(OnlineSource.SEARXNG)) }
        assertEquals(before, prefs.all)
        prefs.edit().putStringSet(ImageSearchSettings.KEY, setOf("SEARXNG", "GOOGLE")).commit()
        assertEquals(listOf(OnlineSource.GOOGLE), ImageSearchSettings.sources(app))
    }
    @Test fun subsetPersistsInCanonicalOrderAndFingerprintTracksOnlyThatChoice() {
        val original = ImageSearchSettings.fingerprint(app)
        assertTrue(ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE, OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE)))
        assertEquals(listOf(OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE), ImageSearchSettings.sources(app))
        assertNotEquals(original, ImageSearchSettings.fingerprint(app))
        val selected = ImageSearchSettings.fingerprint(app)
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, false)
        assertEquals(selected, ImageSearchSettings.fingerprint(app))
        assertEquals(setOf("GOOGLE", "DUCKDUCKGO"), prefs.getStringSet(ImageSearchSettings.KEY, emptySet()))
    }
    @Test fun finalSourceAndUnsupportedChoicesCannotEmptyTheSelection() {
        ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE))
        assertFalse(ImageSearchSettings.setEnabled(app, OnlineSource.GOOGLE, false))
        assertTrue(runCatching { ImageSearchSettings.setSources(app, emptyList()) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { ImageSearchSettings.setSources(app, listOf(OnlineSource.BRAVE_AI)) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(listOf(OnlineSource.GOOGLE), ImageSearchSettings.sources(app))
    }
    @Test fun malformedSavedSelectionFallsBackWithoutRewritingIt() {
        for (value in listOf(emptySet<String>(), setOf("BRAVE_AI", "unknown"))) {
            prefs.edit().putStringSet(ImageSearchSettings.KEY, value).commit()
            assertEquals(ImageSearchSettings.pickerSources(app), ImageSearchSettings.sources(app))
            assertEquals(value, prefs.getStringSet(ImageSearchSettings.KEY, null))
        }
        prefs.edit().putString(ImageSearchSettings.KEY, "GOOGLE").commit()
        assertEquals(ImageSearchSettings.pickerSources(app), ImageSearchSettings.sources(app))
        prefs.edit().putStringSet(ImageSearchSettings.KEY, setOf("GOOGLE", "unknown")).commit()
        assertEquals(listOf(OnlineSource.GOOGLE), ImageSearchSettings.sources(app))
    }
    @Test fun selectionNeverEnablesOnlineHelpersSourcesOrChangesLocalOnly() {
        ChatRoutingSettings.setLocalOnly(app, true)
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, false)
        AssistantHelpSettings.setOnlineEnabled(app, false)
        ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE))
        assertTrue(ChatRoutingSettings.localOnly(app))
        assertFalse(OnlineSourceSettings.enabled(app, OnlineSource.GOOGLE))
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
        assertFalse(OnlineSourceSettings.allowed(app, OnlineSource.GOOGLE))
    }
    private fun verifiedSearxng() {
        val config = SearxngSettings.save(app, "https://search.example.org/ripple")
        assertTrue(SearxngSettings.recordVerification(app, config, text = true, images = true))
        assertTrue(SearxngSettings.setEnabled(app, true))
    }
    @Test fun testedSearxngRequiresANewExplicitImageSelection() {
        prefs.edit().putStringSet(ImageSearchSettings.KEY, setOf("SEARXNG")).commit()
        verifiedSearxng()
        assertTrue(OnlineSource.SEARXNG in ImageSearchSettings.pickerSources(app))
        assertEquals(VisualAppearanceLookup.SOURCES, ImageSearchSettings.sources(app))
        assertFalse(prefs.contains(ImageSearchSettings.SEARXNG_OPT_IN))
        ImageSearchSettings.setSources(app, listOf(OnlineSource.SEARXNG))
        assertEquals(listOf(OnlineSource.SEARXNG), ImageSearchSettings.sources(app))
        assertTrue(prefs.getBoolean(ImageSearchSettings.SEARXNG_OPT_IN, false))
    }
    @Test fun invalidatedExplicitSearxngChoiceNeverBroadensToOtherSources() {
        verifiedSearxng(); ImageSearchSettings.setSources(app, listOf(OnlineSource.SEARXNG))
        SearxngSettings.save(app, "https://different.example.org")
        assertFalse(SearxngSettings.imagesReady(app))
        assertEquals(listOf(OnlineSource.SEARXNG), ImageSearchSettings.sources(app))
        assertTrue(OnlineSource.SEARXNG in ImageSearchSettings.pickerSources(app))
        assertFalse(ImageSearchSettings.setEnabled(app, OnlineSource.SEARXNG, false))
        ImageSearchSettings.setSources(app, listOf(OnlineSource.GOOGLE))
        assertFalse(prefs.getBoolean(ImageSearchSettings.SEARXNG_OPT_IN, true))
    }
    @Test fun textOnlyCapabilityCannotEnableSearxngImageSearch() {
        val config = SearxngSettings.save(app, "https://search.example.org")
        assertTrue(SearxngSettings.recordVerification(app, config, text = true, images = false))
        assertTrue(SearxngSettings.setEnabled(app, true))
        assertFalse(OnlineSource.SEARXNG in ImageSearchSettings.pickerSources(app))
        assertThrows(IllegalArgumentException::class.java) { ImageSearchSettings.setSources(app, listOf(OnlineSource.SEARXNG)) }
    }
}
