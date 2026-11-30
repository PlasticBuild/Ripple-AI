package com.plasticbuild.ripple

import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowTextToSpeech
import java.time.Duration
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantSpeechLifecycleTest {
    @Before fun reset() { ShadowTextToSpeech.reset() }

    @Test fun listingVoicesDoesNotSpeakAndHidesNetworkOrUninstalledVoices() {
        ShadowTextToSpeech.addVoice(Voice("offline", Locale.US, 300, 100, false, emptySet()))
        ShadowTextToSpeech.addVoice(Voice("network", Locale.US, 500, 100, true, emptySet()))
        ShadowTextToSpeech.addVoice(Voice("not installed", Locale.US, 300, 100, false,
            setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)))
        val speech = AssistantSpeech(RuntimeEnvironment.getApplication())
        try {
            speech.prepareVoices()
            val platform = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
            platform.onInitListener.onInit(TextToSpeech.SUCCESS)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(speech.loadingVoices)
            assertEquals(listOf("offline"), speech.voices.map { it.name })
            assertFalse(speech.speaking)
            assertTrue(platform.spokenTextList.isEmpty())
            speech.close()
            assertTrue(platform.isShutdown)
        } finally { speech.close() }
    }

    @Test fun closingWhileInitializingRejectsLateCallbackAndPendingPreview() {
        val speech = AssistantSpeech(RuntimeEnvironment.getApplication())
        speech.preview()
        val platform = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
        speech.close()
        platform.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertTrue(platform.isShutdown)
        assertFalse(speech.loadingVoices)
        assertFalse(speech.speaking)
        assertTrue(platform.spokenTextList.isEmpty())
    }

    @Test fun initializationTimeoutReleasesEngineAndLateSuccessCannotReviveIt() {
        val speech = AssistantSpeech(RuntimeEnvironment.getApplication())
        try {
            speech.prepareVoices()
            val first = ShadowTextToSpeech.getLastTextToSpeechInstance()
            val platform = shadowOf(first)
            assertTrue(speech.loadingVoices)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(9))
            assertTrue(platform.isShutdown)
            assertFalse(speech.loadingVoices)
            assertTrue(speech.status.orEmpty().contains("did not start"))
            platform.onInitListener.onInit(TextToSpeech.SUCCESS)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(speech.voices.isEmpty())
            assertTrue(platform.spokenTextList.isEmpty())
            speech.prepareVoices()
            assertNotSame(first, ShadowTextToSpeech.getLastTextToSpeechInstance())
            assertTrue(speech.loadingVoices)
        } finally { speech.close() }
    }
}
