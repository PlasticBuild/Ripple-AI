package com.plasticbuild.ripple

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.plasticbuild.ripple.ui.theme.RippleTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Synthetic control input only: never opens a microphone or invokes an AI provider. */
class AssistantVoiceControlsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val label = "Unmute microphone; hold to talk temporarily"

    @Test fun assistantDiscoveryCannotBecomeTheDefaultSystemRecognizer() {
        val host = compose.activity
        val component = android.content.ComponentName(host, RippleRecognitionService::class.java)
        val info = host.packageManager.getServiceInfo(component, android.content.pm.PackageManager.GET_META_DATA)
        assertEquals("android.permission.BIND_RECOGNITION_SERVICE", info.permission)
        val key = android.speech.RecognitionService.SERVICE_META_DATA
        requireNotNull(info.loadXmlMetaData(host.packageManager, key)).use { xml ->
            // A binary Android resource may still be before START_DOCUMENT.
            var event = xml.next()
            while (event != org.xmlpull.v1.XmlPullParser.START_TAG &&
                event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) event = xml.next()
            assertEquals(org.xmlpull.v1.XmlPullParser.START_TAG, event)
            assertEquals("recognition-service", xml.name)
            assertFalse(xml.getAttributeBooleanValue("http://schemas.android.com/apk/res/android",
                "selectableAsDefault", true))
        }
    }

    @Test fun liveWordsRemainVisibleBesideProcessingStatusAndMuteWorks() {
        var taps = 0
        compose.setContent { RippleTheme {
            AssistantControls(false, false, true, false, "Preparing your request…", { taps++ }, {}, {}, {},
                transcript = "What is on my screen", microphoneLevel = .8f, muted = true)
        } }
        compose.onNodeWithText("What is on my screen").assertIsDisplayed()
        compose.onNodeWithText("Preparing your request…").assertIsDisplayed()
        compose.onNodeWithContentDescription(label).performClick()
        compose.runOnIdle { assertEquals(1, taps) }
    }

    @Test fun holdStartsTemporaryInputAndReleaseDoesNotTogglePersistentMute() {
        var taps = 0
        val holds = mutableListOf<Boolean>()
        compose.setContent { RippleTheme {
            AssistantControls(false, false, false, false, null, { taps++ }, {}, {}, {},
                onTemporaryMicrophone = { holds += it })
        } }
        compose.onNodeWithContentDescription(label).performTouchInput { longClick(durationMillis = 800) }
        compose.runOnIdle { assertEquals(listOf(true, false), holds); assertEquals(0, taps) }
    }

    @Test fun mutedBusyInputIsDisabledButAnActiveMicrophoneCanAlwaysBeMuted() {
        val muted = mutableStateOf(true)
        compose.setContent { RippleTheme {
            AssistantControls(true, false, false, false, null, { muted.value = !muted.value }, {}, {}, {}, muted = muted.value)
        } }
        compose.onNodeWithContentDescription(label).assertIsNotEnabled()
        compose.runOnIdle { muted.value = false }
        compose.onNodeWithContentDescription("Mute microphone").assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(muted.value) }
    }

    @Test fun stoppedDictationCopiesTheWholeTranscriptAsSensitiveText() {
        val app = compose.activity
        org.junit.Assume.assumeTrue(BuildConfig.DEBUG && app.packageName == "com.plasticbuild.ripple.app.fix85qa")
        val voiceText = "Synthetic transcript\nKeep all of this"
        compose.setContent { RippleTheme {
            ChatVoicePanel(false, false, 0f, true, false, voiceText, "Not sent",
                {}, {}, {}, {}, {}, {})
        } }
        compose.onNodeWithContentDescription("Copy transcript").assertIsDisplayed().performClick()
        compose.runOnIdle {
            val clipboard=app.getSystemService(android.content.ClipboardManager::class.java)
            val clip=requireNotNull(clipboard.primaryClip)
            assertEquals(voiceText,clip.getItemAt(0).text.toString())
            assertTrue(requireNotNull(clip.description.extras).getBoolean("android.content.extra.IS_SENSITIVE"))
        }
    }

    @Test fun chatVoicePanelUsesAssistantMicrophoneAndExposesTranscriptPlaybackAndClose() {
        val visible = mutableStateOf(true)
        var taps = 0
        var stops = 0
        var options = 0
        compose.setContent { RippleTheme {
            if (visible.value) ChatVoicePanel(false, true, .5f, false, true,
                "Explain this attachment", "Listening on device…", { taps++ }, {}, {},
                { stops++ }, { options++ }, { visible.value = false })
        } }
        compose.onNodeWithTag("chat-voice-panel").assertIsDisplayed()
        compose.onNodeWithText("Explain this attachment").assertIsDisplayed()
        compose.onNodeWithContentDescription("Mute microphone").performClick()
        compose.onNodeWithContentDescription("Stop reading").performClick()
        compose.onNodeWithContentDescription("Assistant voice options").performClick()
        compose.runOnIdle { assertEquals(1, taps); assertEquals(1, stops); assertEquals(1, options) }
        compose.onNodeWithContentDescription("Close voice conversation").performClick()
        compose.onNodeWithTag("chat-voice-panel").assertDoesNotExist()
    }
}
