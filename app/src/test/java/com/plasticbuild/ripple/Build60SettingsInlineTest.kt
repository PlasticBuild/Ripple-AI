package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class Build60SettingsInlineTest {
    private fun entry(id: String) = SettingsSearch.entries.single { it.id == id }

    @Test fun debugQueryFindsTheActualDiagnosticControlInsteadOfASubmenu() {
        val groups = SettingsInlineResults.groups(SettingsSearch.find("debug"))
        val debug = groups.single { it.target == SettingControlTarget("developerai", "debugmode") }
        assertTrue(debug.matches.any { it.section == "debugmode" })
        assertTrue(debug.matches.any { it.title.contains("Debug", ignoreCase = true) })
        assertTrue(groups.flatMap { it.matches }.none { it.id == "developer" })
        assertTrue(SettingsSearch.isDeveloperCategory(debug.target.category))
    }

    @Test fun cookieQueryProducesOneControlGroupWithoutLosingItsMatchingLeaves() {
        val matches = SettingsSearch.find("cookies")
        val target = SettingControlTarget("search", "browserprivacy")
        val expected = matches.filter { SettingsInlineResults.target(it) == target }.map { it.id }
        assertTrue("Cookie saving, clearing and blocking should remain discoverable", expected.size > 1)
        val actual = SettingsInlineResults.groups(matches).single { it.target == target }
        assertEquals(expected, actual.matches.map { it.id })
        assertTrue(actual.matches.any { it.id == "browsercookies" })
        assertTrue(actual.matches.any { it.id == "clearbrowsercookies" })
    }

    @Test fun legacyPromptAndMotionNamesShareTheirCurrentControlsAndKeepTheirLabels() {
        val prompts = listOf("localprompt", "lumoprompt", "visualprompt").map(::entry)
        val prompt = SettingsInlineResults.groups(prompts).single()
        assertEquals(SettingControlTarget("prompts", "visualprompt"), prompt.target)
        assertEquals(prompts.map { it.id }, prompt.matches.map { it.id })
        val motion = listOf("chatbackground", "curvedpages", "animations").map(::entry)
        val animation = SettingsInlineResults.groups(motion).single()
        assertEquals(SettingControlTarget("appearance", "animations"), animation.target)
        assertEquals(motion.map { it.id }, animation.matches.map { it.id })
        assertEquals(SettingControlTarget("developerai", "enhancedthinking"),
            SettingsInlineResults.target(entry("enhancedthinking")))
    }

    @Test fun strongestResultStaysFirstAndLaterMatchingLeavesDoNotMoveTheirGroup() {
        val query = SettingsSearch.find("Save first-party cookies")
        assertEquals("browsercookies", query.first().id)
        assertEquals(SettingControlTarget("search", "browserprivacy"),
            SettingsInlineResults.groups(query).first().target)
        val interleaved = listOf("browsercookies", "onlinesources", "adblock", "visualprompt").map(::entry)
        val groups = SettingsInlineResults.groups(interleaved)
        assertEquals(listOf(SettingControlTarget("search", "browserprivacy"),
            SettingControlTarget("search", "sources"), SettingControlTarget("prompts", "visualprompt")),
            groups.map { it.target })
        assertEquals(listOf("browsercookies", "adblock"), groups.first().matches.map { it.id })
    }

    @Test fun ramblerQueryMapsToItsExperimentalInlineControlGroup() {
        val rambler = entry("rambler")
        val target = SettingControlTarget("developerexperimental", "rambler")
        assertEquals(target, SettingsInlineResults.target(rambler))
        val group = SettingsInlineResults.groups(SettingsSearch.find("rambler")).single { it.target == target }
        assertEquals(listOf("rambler"), group.matches.map { it.id })
    }

    @Test fun ramPreparationQueryMapsToItsDeveloperInlineControl() {
        val target = SettingControlTarget("developerai", "preparememory")
        val ram = entry("preparememory")
        assertEquals(target, SettingsInlineResults.target(ram))
        val group = SettingsInlineResults.groups(SettingsSearch.find("Prepare RAM before Local AI loads"))
            .single { it.target == target }
        assertEquals(listOf("preparememory"), group.matches.map { it.id })
    }

    @Test fun everyCatalogControlHasAnExplicitTargetAndUnknownDestinationsFailClosed() {
        val navigationOnly = setOf("setup", "developer")
        SettingsSearch.entries.forEach { item ->
            val target = SettingsInlineResults.target(item)
            if (item.id in navigationOnly) assertNull(item.id, target)
            else {
                assertNotNull("Missing inline control: ${item.id}", target)
                assertTrue(item.id, target!!.category.isNotBlank() && target.section.isNotBlank())
            }
        }
        val groups = SettingsInlineResults.groups(SettingsSearch.entries)
        assertEquals(groups.size, groups.map { it.target }.distinct().size)
        assertEquals(SettingsSearch.entries.filterNot { it.id in navigationOnly }.map { it.id }.toSet(),
            groups.flatMap { it.matches }.map { it.id }.toSet())
        val unknown = SettingSearchEntry("future-control", "future-category", "future-section", "Future", "")
        assertNotNull("Unsupported targets must throw rather than silently navigate or disappear",
            runCatching { SettingsInlineResults.target(unknown) }.exceptionOrNull())
    }

    @Test fun attachingPassiveLanguageControlsDoesNotStartSetupOrChangePackPreferences() {
        val app = RuntimeEnvironment.getApplication()
        val preferences = app.getSharedPreferences("circle_offline_packs", 0)
        assertTrue(preferences.edit().clear().putBoolean("complete", false)
            .putString("sentinel", "untouched").commit())
        val before = preferences.all.toMap()
        assertFalse(ReflectionHelpers.getStaticField<Boolean>(OfflinePacks::class.java, "running"))
        val controller = Robolectric.buildActivity(Activity::class.java).create().start().resume().visible()
        try {
            val view = OfflinePackSettings(app, false)
            controller.get().setContentView(view)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("The real Android attach callback must execute", view.isAttachedToWindow)
            assertEquals(before, preferences.all)
            assertFalse(ReflectionHelpers.getStaticField<Boolean>(OfflinePacks::class.java, "running"))
            assertNull(ReflectionHelpers.getStaticField<Thread?>(OfflinePacks::class.java, "worker"))
            // Preserve source compatibility without attaching the default auto-starting view.
            assertNotNull(OfflinePackSettings(app))
            assertEquals(before, preferences.all)
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
