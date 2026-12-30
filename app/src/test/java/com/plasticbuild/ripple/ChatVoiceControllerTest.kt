package com.plasticbuild.ripple

import android.Manifest
import android.os.Looper
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

/** Synthetic Whisper/TTS boundaries; no microphone, installed voice, model, browser or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ChatVoiceControllerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        UserMemoryStore.setAutoLearn(app, false)
    }
    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val task = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(15_000) {
                while (!task.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) }
            }
            task.await()
        } finally { scope.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun flush() = shadowOf(Looper.getMainLooper()).idle()
    private fun owner(ghost: Boolean = false, complete: suspend () -> String = { "Synthetic answer" }) =
        LumoConversation(app, null, null, homeChat = true, provider = ChatProvider.LOCAL, ghost = ghost,
            completion = ChatCompletionBackend { _, _, _, _, _ -> complete() })

    private inner class Rig(scope: CoroutineScope, val owner: LumoConversation = this@ChatVoiceControllerTest.owner(),
        send: ((String, (Boolean) -> Unit) -> Boolean)? = null) {
        val captures = mutableListOf<Capture>()
        val output = Output()
        var permission = true
        val requests = mutableListOf<String>()
        val voice = ChatVoiceController(app, owner, scope, send = { text, decision ->
            requests += text
            send?.invoke(text, decision) ?: owner.send(text, onMediaDecision = decision)
        }, output = output, sessionFactory = WhisperSessionFactory { callback ->
            Capture(callback).also(captures::add)
        }, hasPermission = { permission }, microphoneOwnership = { _, _ -> })
        fun advance(ready: Boolean = true, resumed: Boolean = true) = voice.advance(ready, resumed)
        fun start() { advance(); assertNull(voice.start()); advance() }
        fun finish(text: String) { captures.last().callbacks.result(text); flush(); advance() }
        fun close() { voice.close(); owner.close() }
    }

    @Test fun compositionResumeAndRecreationDoNotStartCaptureOrReadOldReplies() = onMain {
        val rig = Rig(this)
        try {
            rig.owner.restore(listOf(LumoMessage("assistant", "Old restored answer")), "Existing draft")
            rig.advance(); rig.advance(resumed = false); rig.advance()
            assertFalse(rig.voice.visible); assertTrue(rig.captures.isEmpty()); assertTrue(rig.output.spoken.isEmpty())
            rig.start(); assertEquals(1, rig.captures.size)
            rig.voice.pause(); rig.advance()
            assertEquals(1, rig.captures.size); assertTrue(rig.voice.microphone.muted)
            val recreated = Rig(this, rig.owner)
            try { recreated.advance(); assertFalse(recreated.voice.visible); assertTrue(recreated.captures.isEmpty()) }
            finally { recreated.voice.close() }
        } finally { rig.close() }
    }

    @Test fun finalSpeechUsesCurrentGhostConversationAttachmentsAndPreservesTypedDraftThenSpeaksOnce() = onMain {
        val owner = owner(ghost = true)
        val rig = Rig(this, owner)
        val attachment = LumoAttachment("Synthetic.txt", text = "Synthetic attached detail")
        try {
            assertTrue(owner.stageAttachment { attachment })
            owner.draft = "An unfinished typed draft"
            rig.start(); rig.finish("Please explain this detail")
            withTimeout(8_000) { while (owner.busy) delay(1) }
            rig.advance(); rig.advance()
            assertEquals(listOf("Please explain this detail"), rig.requests)
            assertTrue(owner.ghost); assertTrue(owner.noLearning); assertEquals(ChatProvider.LOCAL, owner.provider)
            assertEquals(owner.workspaceId, WorkspaceStore.id(app))
            assertEquals(listOf(attachment), owner.messages.first { it.role == "user" }.attachments)
            assertEquals("An unfinished typed draft", owner.draft)
            assertEquals(listOf("Synthetic answer"), rig.output.spoken)
        } finally { rig.close() }
    }

    @Test fun pauseRejectsLateTranscriptAndReplyAndResumeDoesNotRestartVoice() = onMain {
        val answer = CompletableDeferred<String>()
        val rig = Rig(this, owner { answer.await() })
        try {
            rig.start(); val capture = rig.captures.single(); rig.finish("Explain a synthetic topic")
            rig.voice.pause()
            capture.callbacks.result("Late command must not send"); capture.callbacks.partial("Late words"); flush()
            answer.complete("Late finished answer")
            withTimeout(8_000) { while (rig.owner.busy) delay(1) }
            rig.advance()
            assertEquals(listOf("Explain a synthetic topic"), rig.requests)
            assertTrue(rig.output.spoken.isEmpty()); assertEquals("", rig.voice.transcript)
            assertEquals(1, rig.captures.size); assertTrue(rig.voice.microphone.muted)
        } finally { rig.close() }
    }

    @Test fun permissionResultBelongsToExplicitTapAndClosedOrDismissedOwnerCannotStart() = onMain {
        val rig = Rig(this)
        try {
            rig.permission = false; rig.advance()
            val denied = rig.voice.start()!!
            rig.voice.permissionResult(denied, false); rig.advance()
            assertTrue(rig.captures.isEmpty()); assertTrue(rig.voice.status!!.contains("not allowed"))
            val backgrounded = rig.voice.start()!!; rig.voice.pause(); rig.permission = true
            rig.voice.permissionResult(backgrounded, true); rig.advance()
            assertTrue(rig.captures.isEmpty())
            rig.permission = false
            val canceled = rig.voice.start()!!; rig.voice.dismiss(); rig.permission = true
            rig.voice.permissionResult(canceled, true); rig.advance()
            assertTrue(rig.captures.isEmpty()); assertFalse(rig.voice.visible)
            rig.permission = false; val closing = rig.voice.start()!!; rig.owner.close(); rig.permission = true
            rig.voice.permissionResult(closing, true); rig.advance()
            assertTrue(rig.captures.isEmpty())
        } finally { rig.close() }
    }

    @Test fun permissionDialogPauseRetainsOnlyItsCurrentExplicitIntent() = onMain {
        val rig = Rig(this)
        try {
            rig.permission = false; rig.advance(); val request = rig.voice.start()!!
            rig.voice.pause(keepPermissionRequest = true)
            rig.permission = true; rig.voice.permissionResult(request, true)
            rig.advance(resumed = false); assertTrue(rig.captures.isEmpty())
            rig.advance(); assertEquals(1, rig.captures.size)
            rig.voice.pause(); rig.advance(); assertEquals(1, rig.captures.size)
        } finally { rig.close() }
    }

    @Test fun holdReleaseUsesExistingFinalDecodeAndCanceledHoldCannotSend() = onMain {
        val rig = Rig(this, send = { _, _ -> false })
        try {
            rig.start(); rig.voice.toggle(); rig.advance()
            rig.voice.temporary(true); rig.advance()
            val held = rig.captures.last(); assertFalse(held.autoSend)
            rig.voice.temporary(false); assertTrue(held.finished)
            held.callbacks.result("Held utterance"); flush(); rig.advance()
            assertEquals(listOf("Held utterance"), rig.requests)
            assertEquals("Held utterance", rig.owner.draft)
            rig.voice.temporary(true); rig.advance(); val canceled = rig.captures.last()
            rig.voice.cancelTemporary(); canceled.callbacks.result("Canceled utterance"); flush(); rig.advance()
            assertEquals(listOf("Held utterance"), rig.requests)
        } finally { rig.close() }
    }

    @Test fun refusalCallbackAndReturnValueRetainOneTranscriptWithoutTrimmingDraft() = onMain {
        val rig = Rig(this, send = { _, decision -> decision(false); false })
        try {
            rig.owner.draft = "Typed text  "
            rig.start(); rig.finish("Spoken request")
            assertEquals("Typed text  \nSpoken request", rig.owner.draft)
            rig.advance()
            assertEquals(1,rig.requests.size)
        } finally { rig.close() }
    }

    @Test fun rejectedSpeechOverBudgetKeepsFullTranscriptAndTypedDraftSeparate() = onMain {
        val rig = Rig(this, send = { _, _ -> false })
        try {
            val typed = "a".repeat(15_996)
            rig.owner.draft = typed
            rig.start(); rig.finish("Complete voice request")
            assertEquals(typed,rig.owner.draft)
            assertEquals("Complete voice request",rig.voice.transcript)
            assertTrue(rig.voice.status.orEmpty().contains("Copy transcript"))
            assertTrue(rig.voice.microphone.muted)
            rig.advance()
            assertEquals(1,rig.requests.size)
        } finally { rig.close() }
    }

    @Test fun failedSendPreservesTypedDraftAndDoesNotReadAnyRetainedReply() = onMain {
        val rig = Rig(this, send = { _, _ -> false })
        try {
            rig.owner.draft = "Typed text"
            rig.start(); rig.finish("Spoken request")
            assertEquals("Typed text\nSpoken request", rig.owner.draft)
            assertTrue(rig.voice.microphone.muted); assertTrue(rig.output.spoken.isEmpty())
            rig.advance(); assertEquals(1, rig.requests.size)
        } finally { rig.close() }
    }

    @Test fun ownerCloseStopsCaptureAndCannotPublishAnotherTurn() = onMain {
        val rig = Rig(this)
        try {
            rig.start(); val capture = rig.captures.single()
            rig.owner.close(); capture.callbacks.result("Closed-owner command"); flush(); rig.advance()
            assertTrue(rig.requests.isEmpty()); assertTrue(capture.stopped); assertFalse(rig.voice.visible)
        } finally { rig.close() }
    }

    @Test fun appOwnedMultiRequestPlanCannotConsumeTheSeparateTypedDraft() = onMain {
        val rig = Rig(this, owner(ghost = true))
        try {
            rig.owner.draft = "A separate unfinished typed thought"
            rig.start(); rig.finish("Explain daylight saving; tell me the current date")
            assertNotNull(rig.owner.currentTaskPlan())
            assertEquals("A separate unfinished typed thought", rig.owner.draft)
            assertTrue(rig.owner.ghost)
        } finally { rig.close() }
    }

    @Test fun closingNeverStartedVoiceOwnerSettlesTheActualObservedSnapshotWithoutFeedbackLoop() = onMain {
        val rig = Rig(this)
        try {
            rig.owner.restore(listOf(LumoMessage("user", "Earlier document request"), LumoMessage("assistant", "Completed")), "")
            closedOwnerSnapshotSettles(rig)
            assertTrue(rig.captures.isEmpty()); assertTrue(rig.requests.isEmpty())
        } finally { rig.close() }
    }

    @Test fun closingActiveVoiceOwnerCleansUpOnceAndSnapshotObservationThenRemainsIdle() = onMain {
        val rig = Rig(this)
        try {
            rig.owner.restore(listOf(LumoMessage("assistant", "Earlier reply")), "")
            rig.start(); val capture = rig.captures.single()
            closedOwnerSnapshotSettles(rig)
            assertEquals(1, capture.stopCalls)
            capture.callbacks.result("Retired-owner request"); flush(); rig.advance()
            assertTrue(rig.requests.isEmpty()); assertTrue(rig.output.spoken.isEmpty())
        } finally { rig.close() }
    }

    private fun observedVoiceState(rig: Rig): List<Any?> = listOf(
        rig.voice.visible, rig.voice.revision, rig.voice.dictation.listening, rig.voice.dictation.revision,
        rig.voice.dictation.retryAllowed, rig.voice.microphone.enabled, rig.voice.microphone.muted,
        rig.voice.microphone.holding, rig.voice.speaking, rig.voice.preparingSpeech,
        rig.owner.busy, rig.owner.mediaConsentPending, rig.owner.error, rig.owner.completedReplyId,
        rig.owner.messages.toList(),
    )

    private suspend fun CoroutineScope.closedOwnerSnapshotSettles(rig: Rig) {
        var emissions = 0
        val observation = async(start = CoroutineStart.UNDISPATCHED) {
            snapshotFlow { observedVoiceState(rig) }.collect {
                check(++emissions <= 8) { "Retired chat voice cleanup continuously invalidates snapshotFlow" }
                rig.advance()
                // A host test has no Recomposer to publish writes. Publish exactly
                // the production collector's own state mutations, with a finite guard.
                Snapshot.sendApplyNotifications()
                yield()
            }
        }
        try {
            yield()
            rig.owner.close(); Snapshot.sendApplyNotifications()
            repeat(12) { yield(); Snapshot.sendApplyNotifications() }
            if (observation.isCompleted) observation.await() // propagate the finite feedback-loop failure
            assertTrue("The owner close and cleanup must be observed", emissions in 2..3)
            assertFalse(rig.voice.visible); assertTrue(rig.voice.microphone.muted)
            assertEquals(1, rig.output.closeCalls)
            val settled = observedVoiceState(rig)
            val settledEmissions = emissions
            repeat(4) {
                rig.advance(); rig.voice.close(); rig.voice.dismiss(); rig.voice.pause()
                Snapshot.sendApplyNotifications(); yield()
            }
            if (observation.isCompleted) observation.await()
            assertEquals(settled, observedVoiceState(rig)); assertEquals(settledEmissions, emissions)
            assertEquals(1, rig.output.closeCalls)
        } finally { observation.cancelAndJoin() }
    }

    private class Capture(val callbacks: WhisperRecordingCallbacks) : WhisperRecordingSession {
        var autoSend = true; var stopped = false; var finished = false
        var stopCalls = 0
        override fun start(autoSend: Boolean) { this.autoSend = autoSend }
        override fun finish() { finished = true }
        override fun stop() { stopped = true; stopCalls++ }
    }
    private class Output : ChatVoiceOutput {
        val spoken = mutableListOf<String>()
        var closeCalls = 0
        override var speaking = false
        override val preparing = false
        override var activeText = ""
        override val status: String? = null
        override fun speak(text: String) { spoken += text; activeText = text; speaking = true }
        override fun stop() { activeText = ""; speaking = false }
        override fun close() { closeCalls++; stop() }
    }
}
