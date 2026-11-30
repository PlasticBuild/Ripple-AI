package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantVoiceOptionsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("circle_custom", 0)
    private fun voice(name: String, language: String = "en-US", network: Boolean = false, installed: Boolean = true,
        quality: Int = 300, latency: Int = 100) = AssistantInstalledVoice(name, language, quality, latency, network, installed)

    @Before fun clear() { prefs.edit().clear().commit() }

    @Test fun defaultsDoNotWritePreferencesAndAdjustmentsAreIndependent() {
        assertEquals(AssistantVoiceOptions(), AssistantVoicePreferences.load(app))
        assertTrue(prefs.all.isEmpty())
        prefs.edit().putBoolean(AssistantPreferences.SPEAK_KEY, false).commit()
        AssistantVoicePreferences.select(app, "engine.example", "English voice")
        AssistantVoicePreferences.setRate(app, 1.25f)
        AssistantVoicePreferences.setPitch(app, .8f)
        assertEquals(AssistantVoiceOptions("engine.example", "English voice", 1.25f, .8f), AssistantVoicePreferences.load(app))
        assertFalse(AssistantPreferences.speakReplies(app))
        AssistantVoicePreferences.systemDefault(app)
        assertEquals(AssistantVoiceOptions(rate = 1.25f, pitch = .8f), AssistantVoicePreferences.load(app))
        AssistantVoicePreferences.resetAdjustments(app)
        assertEquals(AssistantVoiceOptions(), AssistantVoicePreferences.load(app))
        assertFalse(AssistantPreferences.speakReplies(app))
    }

    @Test fun malformedLegacyValuesAndNonfiniteNumbersHaveSafeBounds() {
        prefs.edit().putString(AssistantVoicePreferences.RATE, "incorrect type")
            .putFloat(AssistantVoicePreferences.PITCH, Float.NaN)
            .putString(AssistantVoicePreferences.ENGINE, "engine\ninvalid")
            .putString(AssistantVoicePreferences.VOICE, "x".repeat(300)).commit()
        assertEquals(AssistantVoiceOptions(), AssistantVoicePreferences.load(app))
        AssistantVoicePreferences.setRate(app, 9f); AssistantVoicePreferences.setPitch(app, .1f)
        assertEquals(2f, AssistantVoicePreferences.load(app).rate, 0f)
        assertEquals(.5f, AssistantVoicePreferences.load(app).pitch, 0f)
        assertThrows(IllegalArgumentException::class.java) { AssistantVoicePreferences.setRate(app, Float.POSITIVE_INFINITY) }
        assertThrows(IllegalArgumentException::class.java) { AssistantVoicePreferences.select(app, "", "voice") }
    }

    @Test fun savedInstalledVoiceTakesPrecedenceOnlyInItsOriginalEngine() {
        val chosen = voice("chosen", "tr-TR")
        val default = voice("system")
        val choices = listOf(default, chosen)
        val options = AssistantVoiceOptions("engine.one", "chosen")
        assertEquals(chosen, AssistantVoiceSelection.choose(choices, "engine.one", "system", options, Locale.US))
        assertEquals(default, AssistantVoiceSelection.choose(choices, "engine.two", "system", options, Locale.US))
    }

    @Test fun systemDefaultWinsWhenOfflineOtherwiseClosestInstalledLanguageIsUsed() {
        val system = voice("system", "fr-FR")
        val exact = voice("exact", "tr-TR", quality = 100)
        val language = voice("language", "tr-CY", quality = 500)
        val english = voice("english", "en-US", quality = 500)
        val choices = listOf(english, language, exact, system)
        val turkish = Locale.forLanguageTag("tr-TR")
        assertEquals(system, AssistantVoiceSelection.choose(choices, "engine", "system", AssistantVoiceOptions(), turkish))
        assertEquals(exact, AssistantVoiceSelection.choose(choices, "engine", "missing", AssistantVoiceOptions(), turkish))
        assertEquals(language, AssistantVoiceSelection.choose(listOf(english, language), "engine", null, AssistantVoiceOptions(), turkish))
    }

    @Test fun removedNetworkAndNotInstalledSelectionsCannotEnableNetworking() {
        val safe = voice("offline")
        val choices = listOf(voice("network", network = true), voice("missing data", installed = false), safe)
        listOf("removed", "network", "missing data").forEach { selected ->
            assertEquals(safe, AssistantVoiceSelection.choose(choices, "engine", "network",
                AssistantVoiceOptions("engine", selected), Locale.US))
        }
        assertNull(AssistantVoiceSelection.choose(choices.take(2), "engine", "network", AssistantVoiceOptions(), Locale.US))
        assertNull(AssistantVoiceSelection.choose(emptyList(), "engine", null, AssistantVoiceOptions(), Locale.US))
    }

    @Test fun fallbackDoesNotOverwriteSavedChoiceOrSettings() {
        AssistantVoicePreferences.select(app, "engine", "temporarily removed")
        AssistantVoicePreferences.setRate(app, 1.4f)
        val before = prefs.all.toMap()
        assertEquals("available", AssistantVoiceSelection.choose(listOf(voice("available")), "engine", null,
            AssistantVoicePreferences.load(app), Locale.US)?.name)
        assertEquals(before, prefs.all)
    }

    @Test fun equallySuitableVoicesHaveStableSelectionRegardlessOfSetOrder() {
        val a = voice("a", quality = 400, latency = 100)
        val b = voice("b", quality = 400, latency = 100)
        val slower = voice("z", quality = 400, latency = 200)
        val low = voice("low", quality = 100, latency = 10)
        assertEquals(a, AssistantVoiceSelection.choose(listOf(b, slower, low, a), "engine", null, AssistantVoiceOptions(), Locale.US))
        assertEquals(a, AssistantVoiceSelection.choose(listOf(a, low, slower, b), "engine", null, AssistantVoiceOptions(), Locale.US))
    }
}
