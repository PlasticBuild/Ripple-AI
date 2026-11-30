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
class OnlineSourceRankingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("circle_custom", 0)
    private val googleFirst = listOf(OnlineSource.GOOGLE, OnlineSource.DUCKDUCKGO, OnlineSource.BRAVE, OnlineSource.BRAVE_AI, OnlineSource.SEARXNG)
    @Before fun reset() { prefs.edit().clear().commit() }

    @Test fun unchangedDefaultsAreReadOnlyAndKeepPrivacyOrder() {
        assertEquals(listOf(OnlineSource.BRAVE_AI, OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE, OnlineSource.SEARXNG), OnlineSourceSettings.order(app))
        assertEquals(listOf(OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO), OnlineSourceSettings.plan(app))
        assertTrue(OnlineSourceSettings.usesPrivacyOrder(app))
        assertFalse(OnlineSourceSettings.hasCustomOrder(app))
        assertFalse(OnlineSourceSettings.enabled(app, OnlineSource.BRAVE_AI))
        assertTrue(prefs.all.isEmpty())
    }
    @Test fun legacyPrivacyChoiceSuppliesDefaultUntilUserRanks() {
        EngineSupport.setEnabled(app,"Google",true)
        OnlineSourceSettings.setPreferPrivacy(app, false)
        val before = prefs.all.toMap()
        assertEquals(OnlineSource.GOOGLE, OnlineSourceSettings.order(app).first())
        assertEquals(OnlineSource.GOOGLE, OnlineSourceSettings.plan(app).first())
        assertFalse(OnlineSourceSettings.hasCustomOrder(app))
        assertEquals(before, prefs.all)
    }
    @Test fun savedOrderOverridesPrivacyChoiceAndPersistsStableIds() {
        EngineSupport.setEnabled(app,"Google",true)
        OnlineSourceSettings.setOrder(app, googleFirst)
        assertEquals("GOOGLE,DUCKDUCKGO,BRAVE,BRAVE_AI,SEARXNG", prefs.getString(OnlineSourceSettings.ORDER_KEY, null))
        assertEquals(googleFirst, OnlineSourceSettings.order(app))
        assertEquals(OnlineSource.GOOGLE, OnlineSourceSettings.plan(app).first())
        assertFalse(OnlineSourceSettings.usesPrivacyOrder(app))
        OnlineSourceSettings.setPreferPrivacy(app, false)
        assertEquals(googleFirst, OnlineSourceSettings.order(app))
        OnlineSourceSettings.setPreferPrivacy(app, true)
        assertEquals(googleFirst, OnlineSourceSettings.order(app))
    }
    @Test fun migrationDeduplicatesUnknownIdsAndAppendsMissingWithoutWriting() {
        prefs.edit().putString(OnlineSourceSettings.ORDER_KEY, "DUCKDUCKGO,REMOVED,DUCKDUCKGO,BRAVE").commit()
        val before = prefs.all.toMap()
        assertEquals(listOf(OnlineSource.DUCKDUCKGO, OnlineSource.BRAVE, OnlineSource.BRAVE_AI, OnlineSource.GOOGLE, OnlineSource.SEARXNG), OnlineSourceSettings.order(app))
        assertEquals(before, prefs.all)
        assertTrue(OnlineSourceSettings.hasCustomOrder(app))
    }
    @Test fun malformedOrUnknownOnlySavedValuesFallBackReadOnly() {
        listOf("", "UNKNOWN", "BRAVE,".repeat(100), "X,".repeat(64) + "BRAVE").forEach { value ->
            prefs.edit().putString(OnlineSourceSettings.ORDER_KEY, value).commit()
            val before = prefs.all.toMap()
            assertFalse(value, OnlineSourceSettings.hasCustomOrder(app))
            assertEquals(OnlineSourceSettings.defaultOrder(true), OnlineSourceSettings.order(app))
            assertEquals(before, prefs.all)
        }
        prefs.edit().putInt(OnlineSourceSettings.ORDER_KEY, 7).commit()
        val before = prefs.all.toMap()
        assertFalse(OnlineSourceSettings.hasCustomOrder(app))
        assertEquals(OnlineSourceSettings.defaultOrder(true), OnlineSourceSettings.order(app))
        assertEquals(before, prefs.all)
    }
    @Test fun disabledTopSourceIsSkippedWithoutLosingItsRank() {
        EngineSupport.setEnabled(app,"Google",true)
        OnlineSourceSettings.setOrder(app, googleFirst)
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, false)
        assertEquals(OnlineSource.DUCKDUCKGO, OnlineSourceSettings.plan(app).first())
        assertEquals(googleFirst, OnlineSourceSettings.order(app))
        OnlineSourceSettings.setEnabled(app, OnlineSource.GOOGLE, true)
        assertEquals(OnlineSource.GOOGLE, OnlineSourceSettings.plan(app).first())
    }
    @Test fun explicitSourceNeverBroadensToRankingFallback() {
        OnlineSourceSettings.setOrder(app, googleFirst)
        assertEquals(listOf(OnlineSource.BRAVE), OnlineSourceSettings.plan(app, OnlineSource.BRAVE))
        OnlineSourceSettings.setEnabled(app, OnlineSource.BRAVE, false)
        assertTrue(OnlineSourceSettings.plan(app, OnlineSource.BRAVE).isEmpty())
    }
    @Test fun customOrderCannotBroadenGhostWhitelistOrLocalOnly() {
        OnlineSourceSettings.setEnabled(app, OnlineSource.SEARXNG, true)
        OnlineSourceSettings.setEnabled(app, OnlineSource.BRAVE_AI, true)
        OnlineSourceSettings.setOrder(app, googleFirst)
        assertEquals(listOf(OnlineSource.DUCKDUCKGO, OnlineSource.BRAVE), OnlineSourceSettings.plan(app, ghost = true))
        assertTrue(OnlineSourceSettings.plan(app, OnlineSource.GOOGLE, ghost = true).isEmpty())
        ChatRoutingSettings.setLocalOnly(app, true)
        assertTrue(OnlineSourceSettings.plan(app).isEmpty())
        assertTrue(OnlineSourceSettings.plan(app, OnlineSource.BRAVE).isEmpty())
    }
    @Test fun movingPersistsAdjacentOrderAndBoundaryMovesDoNotWrite() {
        assertTrue(OnlineSourceSettings.move(app, OnlineSource.BRAVE, -1))
        assertEquals(listOf(OnlineSource.BRAVE, OnlineSource.BRAVE_AI, OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE, OnlineSource.SEARXNG), OnlineSourceSettings.order(app))
        val before = prefs.all.toMap()
        assertFalse(OnlineSourceSettings.move(app, OnlineSource.BRAVE, -1))
        assertFalse(OnlineSourceSettings.move(app, OnlineSource.SEARXNG, 1))
        assertEquals(before, prefs.all)
    }
    @Test fun invalidRankOrDirectionRefusesWithoutMutation() {
        val before = prefs.all.toMap()
        listOf(emptyList(), listOf(OnlineSource.BRAVE), List(4) { OnlineSource.BRAVE }).forEach { order ->
            assertThrows(IllegalArgumentException::class.java) { OnlineSourceSettings.setOrder(app, order) }
        }
        assertThrows(IllegalArgumentException::class.java) { OnlineSourceSettings.move(app, OnlineSource.BRAVE, 0) }
        assertEquals(before, prefs.all)
    }
    @Test fun rankChangeAndResetInvalidateExistingConsentFingerprint() {
        val original = OnlineSourceSettings.fingerprint(app)
        OnlineSourceSettings.move(app, OnlineSource.DUCKDUCKGO, -1)
        assertNotEquals(original, OnlineSourceSettings.fingerprint(app))
        val ranked = OnlineSourceSettings.fingerprint(app)
        OnlineSourceSettings.resetOrder(app)
        assertNotEquals(ranked, OnlineSourceSettings.fingerprint(app))
        assertEquals(original, OnlineSourceSettings.fingerprint(app))
        assertTrue(OnlineSourceSettings.usesPrivacyOrder(app))
    }
    @Test fun resetOnlyRemovesRankAndPreservesSwitchesAndEndpoint() {
        OnlineSourceSettings.setOrder(app, googleFirst)
        OnlineSourceSettings.setEnabled(app, OnlineSource.DUCKDUCKGO, false)
        prefs.edit().putString("assistant_searxng_endpoint", "https://search.example.org").commit()
        val expected = prefs.all.toMap().filterKeys { it != OnlineSourceSettings.ORDER_KEY }
        OnlineSourceSettings.resetOrder(app)
        assertEquals(expected, prefs.all)
        assertFalse(OnlineSourceSettings.hasCustomOrder(app))
    }

    @Test fun legacyRankDoesNotEnableANewUnconfiguredServerOrStartWork() {
        prefs.edit().putString(OnlineSourceSettings.ORDER_KEY, "SEARXNG,BRAVE,GOOGLE")
            .putBoolean("assistant_searxng_sources", true).commit()
        val before=prefs.all.toMap()
        assertEquals(OnlineSource.SEARXNG,OnlineSourceSettings.order(app).first())
        assertTrue(OnlineSource.SEARXNG in OnlineSourceSettings.order(app))
        assertFalse(OnlineSource.SEARXNG in OnlineSourceSettings.plan(app))
        assertTrue(OnlineSourceSettings.plan(app,OnlineSource.SEARXNG).isEmpty())
        assertEquals(before,prefs.all)
    }

}
