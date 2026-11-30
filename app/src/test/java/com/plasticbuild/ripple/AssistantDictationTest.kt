package com.plasticbuild.ripple

import android.Manifest
import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantDictationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val results = mutableListOf<String>()
    private val partials = mutableListOf<String>()
    private val sessions = mutableListOf<FakeSession>()
    private lateinit var dictation: AssistantDictation
    @Before fun prepare() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        dictation = AssistantDictation(app, { results += it }, { partials += it },
            WhisperSessionFactory { callbacks -> FakeSession(callbacks).also { sessions += it } })
    }
    @After fun close() { dictation.stop() }
    private fun flush() { shadowOf(Looper.getMainLooper()).idle() }

    @Test fun liveWordsAndMicrophoneLevelAreVisibleBeforeFinal() {
        dictation.start()
        val session = sessions.single()
        session.callbacks.microphoneReady(); session.callbacks.partial("  What is on  ")
        session.callbacks.level(.7f); flush()
        assertTrue(dictation.listening)
        assertEquals("What is on", dictation.partial)
        assertEquals(listOf("What is on"), partials)
        assertEquals(.7f, dictation.level, 0f)
        assertTrue(results.isEmpty())
        session.callbacks.result("What is on my screen"); flush()
        assertEquals(listOf("What is on my screen"), results)
        assertFalse(dictation.listening); assertTrue(session.stopped)
        assertEquals(0f, dictation.level, 0f)
    }

    @Test fun finalDecodeCannotStartAnOverlappingAutomaticMicrophoneTurn() {
        dictation.start(); sessions.single().callbacks.decoding(); flush()
        assertTrue(dictation.listening)
        assertTrue(dictation.status!!.contains("Recognizing"))
        assertEquals(0f, dictation.level, 0f)
        assertTrue(results.isEmpty())
    }

    @Test fun stoppedSessionCannotPublishLateVoiceOrFinalText() {
        dictation.start(); val old = sessions.single(); dictation.stop()
        old.callbacks.partial("Must not show"); old.callbacks.result("Must not send")
        old.callbacks.level(.9f); old.callbacks.failed("Wrong old error", true); flush()
        assertTrue(results.isEmpty()); assertTrue(partials.isEmpty())
        assertNull(dictation.status); assertEquals(0f, dictation.level, 0f)
        assertTrue(old.stopped)
    }

    @Test fun supersededSessionCannotOverwriteNewerWordsOrStopNewMicrophone() {
        dictation.start(); val old = sessions.single()
        dictation.start(); val current = sessions.last()
        current.callbacks.partial("New request"); old.callbacks.result("Old request")
        old.callbacks.failed("Old error", false); flush()
        assertTrue(dictation.listening); assertEquals("New request", dictation.partial)
        assertTrue(results.isEmpty()); assertFalse(current.stopped)
    }

    @Test fun stopRetainsMicrophoneOwnershipUntilTheCaptureLaneActuallyReleasesIt() {
        dictation.start(); val old = sessions.single()
        assertTrue(dictation.microphoneOwned)
        dictation.stop(); flush()
        assertFalse(dictation.listening); assertTrue(dictation.microphoneOwned)
        old.callbacks.microphoneReleased(); flush()
        assertFalse(dictation.microphoneOwned)
        assertTrue(results.isEmpty())
    }

    @Test fun staleCaptureReleaseCannotReleaseTheNewSessionsMicrophoneOwnership() {
        dictation.start(); val old = sessions.single()
        dictation.start(); val current = sessions.last()
        old.callbacks.microphoneReleased(); flush()
        assertTrue(dictation.microphoneOwned); assertTrue(dictation.listening)
        current.callbacks.microphoneReleased(); flush()
        assertFalse(dictation.microphoneOwned)
        old.callbacks.microphoneReleased(); flush()
        assertFalse(dictation.microphoneOwned)
    }

    @Test fun holdReleaseRequestsFinalAndDoesNotDropTheRecognizedRequest() {
        dictation.start(autoSend = false)
        val active = sessions.single()
        assertFalse(active.autoSend)
        active.callbacks.partial("My full request"); flush(); dictation.finish()
        assertTrue(active.finished); assertTrue(dictation.listening)
        active.callbacks.result("My full request"); flush()
        assertEquals(listOf("My full request"), results)
    }

    @Test fun missingMicrophonePermissionNeverCreatesAWorkerOrRecognizer() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        dictation.start()
        assertFalse(dictation.listening); assertFalse(dictation.retryAllowed)
        assertTrue(sessions.isEmpty()); assertTrue(dictation.status!!.contains("microphone access"))
    }

    @Test fun silenceCanRetryButModelFailureCannotLoopAutomatically() {
        dictation.start(); sessions.last().callbacks.failed("No speech detected", true); flush()
        assertTrue(dictation.retryAllowed); assertFalse(dictation.listening)
        assertTrue(dictation.retryDelayMillis >= 1_000L)
        dictation.start(); sessions.last().callbacks.failed("Model could not load", false); flush()
        assertFalse(dictation.retryAllowed); assertFalse(dictation.listening)
        assertEquals("Model could not load", dictation.status)
    }

    @Test fun microphoneAnimationCannotUseInvalidOrUnboundedLevel() {
        dictation.start(); val callback = sessions.single().callbacks
        for (value in listOf(Float.NaN, Float.POSITIVE_INFINITY, -4f)) {
            callback.level(value); flush(); assertEquals(0f, dictation.level, 0f)
        }
        callback.level(8f); flush(); assertEquals(1f, dictation.level, 0f)
    }

    @Test @Config(sdk = [29]) fun oldAndroidCanUseBundledWhisperWithoutAnAndroidSpeechProvider() {
        dictation.start(); sessions.single().callbacks.microphoneReady(); flush()
        assertTrue(dictation.listening)
    }

    @Test fun finishAndStopAreIdempotentAndCancelOutstandingWork() {
        dictation.start(); val active = sessions.single()
        dictation.finish(); dictation.finish(); assertEquals(1, active.finishCalls)
        dictation.stop(); dictation.stop()
        active.callbacks.result("Not sent"); flush(); assertTrue(results.isEmpty())
        assertEquals(1, active.stopCalls)
    }

    @Test fun emptyFinalDoesNotSendABlankChatTurn() {
        dictation.start(); sessions.single().callbacks.result(" "); flush()
        assertTrue(results.isEmpty()); assertFalse(dictation.listening)
        assertTrue(dictation.status!!.contains("No speech"))
    }

    @Test fun captureTimesReachEchoFilteringBeforeWordsAndRejectSupersededMetadata() {
        val events = mutableListOf<String>()
        val owned = mutableListOf<FakeSession>()
        val local = AssistantDictation(app, { events += "final:$it" }, { events += "partial:$it" },
            sessionFactory = WhisperSessionFactory { callback -> FakeSession(callback).also { owned += it } },
            onSpeechWindow = { start, end -> events += "capture:$start:$end" })
        try {
            local.start()
            owned.single().callbacks.speechWindow(100, 900)
            owned.single().callbacks.partial("Your spoken answer"); flush()
            assertEquals(listOf("capture:100:900", "partial:Your spoken answer"), events)
            val old = owned.single()
            local.start()
            old.callbacks.speechWindow(10, 20); old.callbacks.result("Old answer"); flush()
            assertEquals(2, events.size)
            owned.last().callbacks.speechWindow(2_000, 2_900)
            owned.last().callbacks.result("New request"); flush()
            assertEquals(listOf("capture:2000:2900", "final:New request"), events.takeLast(2))
        } finally { local.stop() }
    }

    private class FakeSession(val callbacks: WhisperRecordingCallbacks) : WhisperRecordingSession {
        var autoSend = true; var stopped = false; var finished = false
        var stopCalls = 0; var finishCalls = 0
        override fun start(autoSend: Boolean) { this.autoSend = autoSend }
        override fun finish() { finished = true; finishCalls++ }
        override fun stop() { stopped = true; stopCalls++ }
    }
}
