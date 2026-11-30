package com.plasticbuild.ripple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OnlineMediaSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val preferences get() = app.getSharedPreferences("circle_custom", 0)

    @Before fun clearSyntheticPreferences() { assertTrue(preferences.edit().clear().commit()) }

    @Test fun newInstallDefaultsToErasedMetadataWithoutAnAutomaticPrompt() {
        assertEquals(OnlineMediaMode.ERASE_METADATA, OnlineMediaSettings.mode(app))
        assertFalse(OnlineMediaSettings.askEveryTime(app))
        assertEquals("Only the requested two online media choices are available", 2, OnlineMediaMode.entries.size)
    }

    @Test fun existingPrivateAttachmentChoiceMigratesToLocalDescription() {
        assertTrue(preferences.edit().putBoolean(PrivacyProcessingSettings.KEY, true).commit())
        assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(app))
        assertFalse(OnlineMediaSettings.askEveryTime(app))
    }

    @Test fun existingDisabledPrivateAttachmentChoiceMigratesToErasedMetadata() {
        assertTrue(preferences.edit().putBoolean(PrivacyProcessingSettings.KEY, false).commit())
        assertEquals(OnlineMediaMode.ERASE_METADATA, OnlineMediaSettings.mode(app))
    }

    @Test fun anExplicitNewDefaultTakesPrecedenceOverTheLegacyBoolean() {
        OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA)
        assertTrue(preferences.edit().putBoolean(PrivacyProcessingSettings.KEY, true).commit())
        assertEquals(OnlineMediaMode.ERASE_METADATA, OnlineMediaSettings.mode(app))
        OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
        assertTrue(preferences.edit().putBoolean(PrivacyProcessingSettings.KEY, false).commit())
        assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(app))
    }

    @Test fun askingEachTimeKeepsTheRememberedDefaultAcrossPreferenceReopens() {
        for (mode in OnlineMediaMode.entries) {
            OnlineMediaSettings.setMode(app, mode)
            OnlineMediaSettings.setAskEveryTime(app, true)
            assertTrue(app.getSharedPreferences("circle_custom", 0).contains(OnlineMediaSettings.ASK_KEY))
            assertEquals(mode, OnlineMediaSettings.mode(app))
            assertTrue(OnlineMediaSettings.askEveryTime(app))
            OnlineMediaSettings.setAskEveryTime(app, false)
            assertEquals(mode, OnlineMediaSettings.mode(app))
            assertFalse(OnlineMediaSettings.askEveryTime(app))
        }
    }

    @Test fun malformedSavedChoicesUseTheSafeLegacyFallbackWithoutRewritingPreferences() {
        assertTrue(preferences.edit().putString(OnlineMediaSettings.MODE_KEY, "unrecognized_mode").commit())
        assertEquals(OnlineMediaMode.ERASE_METADATA, OnlineMediaSettings.mode(app))
        assertEquals("unrecognized_mode", preferences.getString(OnlineMediaSettings.MODE_KEY, null))
        assertTrue(preferences.edit().putBoolean(PrivacyProcessingSettings.KEY, true).commit())
        assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(app))
        assertTrue(preferences.edit().putInt(OnlineMediaSettings.MODE_KEY, 17).putString(OnlineMediaSettings.ASK_KEY, "true").commit())
        assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(app))
        assertFalse("A malformed Ask value cannot create permission", OnlineMediaSettings.askEveryTime(app))
    }

    @Test fun changingEitherNewPolicyControlCancelsAnAlreadyPreparingRequest(): Unit = runBlocking {
        for (change in listOf<() -> Unit>(
            { OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION) },
            { OnlineMediaSettings.setAskEveryTime(app, true) })) {
            preferences.edit().clear().commit()
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            var transportCalled = false
            val request = launch {
                PrivacyProcessing.guard(app) { entered.complete(Unit); hold.await(); transportCalled = true }
            }
            try {
                entered.await()
                change()
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                withTimeout(5_000) { request.join() }
                assertTrue("Policy changes must cancel the old preparation", request.isCancelled)
                assertFalse(transportCalled)
            } finally { request.cancelAndJoin() }
        }
    }
}
