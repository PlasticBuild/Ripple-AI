package com.plasticbuild.ripple

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A visible chat owns voice only after its microphone is explicitly tapped. Nothing is restored. */
internal class ChatVoiceController(
    context: Context,
    private val conversation: LumoConversation,
    private val scope: CoroutineScope,
    private val send: (String, (Boolean) -> Unit) -> Boolean,
    private val output: ChatVoiceOutput = OfflineChatVoiceOutput(context),
    sessionFactory: WhisperSessionFactory = WhisperSessionFactory { callbacks ->
        WhisperDictationSession(context.applicationContext, callbacks)
    },
    private val hasPermission: () -> Boolean = {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    },
    private val microphoneOwnership: (Context, Boolean) -> Unit = WakeWordRuntime::assistantMicrophoneOwned,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    // A distinct capture owner prevents an old release callback from releasing a newer chat's lease.
    private val captureOwner = ContextWrapper(context.applicationContext)
    private val session = AssistantVoiceSession(false)
    private val echo = AssistantVoiceEcho()
    private val silence = AssistantSilenceTimeout()
    val microphone = AssistantMicrophoneState()
    var visible by mutableStateOf(false); private set
    var transcript by mutableStateOf(""); private set
    var message by mutableStateOf<String?>(null); private set
    var revision by mutableIntStateOf(0); private set
    private var foreground = false
    private var available = false
    private var closed = false
    private var generation = 0L
    private var permissionRequest: Long? = null
    private var microphoneReady = false
    private var restart: Job? = null
    private var quiet: Job? = null
    val speaking get() = output.speaking
    val preparingSpeech get() = output.preparing
    val status get() = message ?: dictation.status ?: output.status

    val dictation: AssistantDictation = AssistantDictation(context, onText = { text ->
        if (current() && !isEcho(text)) {
            transcript = text
            if (output.speaking && AssistantVoicePolicy.shouldInterrupt(text, output.activeText)) output.stop()
            if (session.recognized(text)) { message = "Preparing your request…"; revision++ }
        }
    }, onPartial = { text ->
        if (current() && !isEcho(text)) {
            transcript = text
            if (output.speaking && AssistantVoicePolicy.shouldInterrupt(text, output.activeText)) output.stop()
        }
    }, sessionFactory = sessionFactory, onSpeechWindow = echo::heardBetween,
        onMicrophoneReady = ::armSilence,
        onVoiceActivity = { voiced, capturedAt -> if (voiced) silence.heard(capturedAt) },
        onSilence = ::muteAfterSilence,
        onMicrophoneReleased = ::microphoneReleased)

    private fun microphoneReleased() {
        microphoneOwnership(captureOwner, dictation.microphoneOwned)
        if (!closed) revision++
    }

    private fun ownerAvailable() = conversation.canExportFiles() && runCatching {
        WorkspaceStore.isSelected(WorkspaceStore.bound(conversation.context(), conversation.workspaceId))
    }.getOrDefault(false)
    private fun current() = !closed && visible && foreground && ownerAvailable()
    private fun isEcho(text: String): Boolean {
        echo.observe(output.activeText.takeIf { output.speaking }, now())
        return echo.isCapturedEcho(text)
    }

    /** Null means no permission dialog is needed. A result may approve only this explicit tap. */
    fun start(): Long? {
        if (closed || !foreground || !available || !ownerAvailable()) return null
        visible = true
        output.stop(); session.cancel(); stopCapture(); message = null
        val request = ++generation
        if (!hasPermission()) { permissionRequest = request; return request }
        permissionRequest = null; microphone.enable(); microphoneReady = true; revision++
        return null
    }

    fun permissionResult(request: Long, granted: Boolean) {
        if (closed || permissionRequest != request || generation != request || !visible || !ownerAvailable()) return
        permissionRequest = null
        if (granted && hasPermission()) { microphone.enable(); microphoneReady = true; revision++ }
        else { microphone.pause(); message = "Microphone access was not allowed. You can type instead." }
    }

    fun toggle(): Long? {
        if (microphone.muted || !microphone.enabled || !dictation.retryAllowed) return start()
        session.discardPendingSpeech(); stopCapture(); microphone.pause()
        message = "Microphone muted. Hold to talk, or tap to unmute."
        return null
    }

    fun temporary(pressed: Boolean) {
        if (!current()) return
        cancelSilence()
        if (pressed) {
            if (!available || !microphone.hold()) return
            if (!hasPermission()) { microphone.pause(); message = "Tap the microphone to allow access, then hold to talk."; return }
            restart?.cancel(); restart = null; output.stop(); microphoneReady = true; revision++
        } else if (microphone.release()) {
            restart?.cancel(); restart = null; microphoneReady = false; dictation.finish(); revision++
        }
    }

    fun cancelTemporary() {
        if (microphone.release()) { microphoneReady = false; dictation.stop(); session.discardPendingSpeech() }
    }

    /** Typed Send still uses its original route; only this opted-in visible session reads its reply. */
    fun beforeTypedSend() {
        if (!current()) return
        output.stop(); stopCapture(keepSilence = true); session.cancel()
        session.awaitingReply(conversation.messages.map { it.id }.toSet())
        message = null
    }

    fun advance(ready: Boolean, resumed: Boolean) {
        if (closed) return
        foreground = resumed
        available = ready && !conversation.busy && !conversation.mediaConsentPending && conversation.editingMessageId == null
        // The old chat can close before its composition is disposed. Terminal
        // cleanup must happen once: dictation.stop() changes an observed revision.
        if (!ownerAvailable()) { close(); return }
        if (!current()) return
        echo.observe(output.activeText.takeIf { output.speaking }, now())
        session.takeSpeech(available, true)?.let { spoken ->
            stopCapture(keepSilence = true); output.stop(); message = null
            session.awaitingReply(conversation.messages.map { it.id }.toSet())
            val turn = generation
            val typedDraft = conversation.draft
            // Some routes report a decision synchronously and also return it. Settle
            // one transcript once, including when a consent callback arrives later.
            var settled = false
            fun finishVoiceSend(accepted: Boolean) {
                if (settled || !current() || generation != turn) return
                settled = true
                if (accepted) {
                    restoreClearedDraft(typedDraft)
                    message = null
                } else {
                    session.forgetReply()
                    microphone.pause()
                    message = if (retainSpeech(spoken)) conversation.error
                        ?: "Your voice request is in the composer. Review it and send when ready."
                    else "Your draft is unchanged. Use Copy transcript to keep the voice request."
                }
                revision++
            }
            val accepted = send(spoken, ::finishVoiceSend)
            if (accepted || !conversation.mediaConsentPending) finishVoiceSend(accepted)
        }
        session.completedReply(conversation.busy || conversation.mediaConsentPending, conversation.error,
            conversation.completedReplyId, conversation.messages.toList())?.let(output::speak)
        val canListen = available && !conversation.busy && microphone.wantsInput && !dictation.listening &&
            (dictation.retryAllowed || microphoneReady)
        if (microphoneReady && canListen) { microphoneReady = false; beginCapture() }
        else if (canListen && restart?.isActive != true) {
            restart = scope.launch {
                delay(dictation.retryDelayMillis); restart = null
                if (current() && available && !conversation.busy && !conversation.mediaConsentPending &&
                    microphone.wantsInput && dictation.retryAllowed && !dictation.listening) beginCapture()
            }
        }
    }

    private fun retainSpeech(spoken: String): Boolean {
        val draft = conversation.draft
        val combined = when {
            draft.isEmpty() -> spoken
            draft.endsWith('\n') -> draft + spoken
            else -> "$draft\n$spoken"
        }
        if (combined.length > ChatQueue.MAX_CHARACTERS ||
            !ChatQueue.withinCharacters(conversation.queuedMessages, combined)) return false
        conversation.draft = combined
        return conversation.draft == combined
    }

    private fun restoreClearedDraft(original: String) {
        // App-owned task-plan/consent routes may consume the composer synchronously.
        // Voice sent its own transcript, so a separate typed draft still belongs to the user.
        if (original.isNotBlank() && conversation.draft.isBlank()) conversation.draft = original
    }

    private fun beginCapture() {
        val time = now()
        echo.observe(output.activeText.takeIf { output.speaking }, time); echo.beginUtterance(time)
        message = null; transcript = ""
        microphoneOwnership(captureOwner, true)
        dictation.start(autoSend = !microphone.holding)
        microphoneOwnership(captureOwner, dictation.microphoneOwned)
    }

    private fun armSilence() {
        if (quiet?.isActive == true && silence.remaining(now()) != null) return
        cancelSilence()
        if (!current() || microphone.holding || !microphone.wantsInput) return
        val turn = generation
        silence.start(now())
        quiet = scope.launch {
            while (current() && turn == generation && microphone.wantsInput && !microphone.holding) {
                val remaining = silence.remaining(now()) ?: break
                if (remaining == 0L) { muteAfterSilence(); break }
                delay(remaining)
            }
        }
    }

    private fun muteAfterSilence() {
        cancelSilence()
        if (!current() || microphone.holding) return
        microphone.pause(); restart?.cancel(); restart = null; microphoneReady = false
        if (dictation.capturing) dictation.stop()
        message = "Microphone muted after 3 seconds of silence. Tap to unmute, or hold to talk."
    }

    private fun cancelSilence() { silence.cancel(); quiet?.cancel(); quiet = null }
    private fun stopCapture(keepSilence: Boolean = false) {
        if (!keepSilence) cancelSilence()
        restart?.cancel(); restart = null; microphoneReady = false; dictation.stop()
    }

    fun stopReading() { if (!closed) output.stop() }
    fun pause(keepPermissionRequest: Boolean = false) {
        if (closed) return
        resetVoice(keepPermissionRequest)
    }
    private fun resetVoice(keepPermissionRequest: Boolean) {
        foreground = false; available = false
        if (!keepPermissionRequest || permissionRequest == null) { generation++; permissionRequest = null }
        microphone.pause(); stopCapture(); session.cancel(); echo.clear(); output.stop(); transcript = ""; message = null
    }
    fun dismiss() { if (!closed) { pause(); visible = false } }
    fun close() {
        if (closed) return
        closed = true
        resetVoice(keepPermissionRequest = false); visible = false; output.close()
    }
}

/** The same installed-offline TTS selection and playback runtime used by the power-button assistant. */
internal interface ChatVoiceOutput {
    val speaking: Boolean
    val preparing: Boolean
    val activeText: String
    val status: String?
    fun speak(text: String)
    fun stop()
    fun close()
}
private class OfflineChatVoiceOutput(context: Context) : ChatVoiceOutput {
    private val speech = AssistantSpeech(context)
    override val speaking get() = speech.speaking
    override val preparing get() = speech.preparing
    override val activeText get() = speech.activeText
    override val status get() = speech.status
    override fun speak(text: String) = speech.speak(text)
    override fun stop() = speech.stop()
    override fun close() = speech.close()
}
