package com.plasticbuild.ripple

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.plasticbuild.ripple.RippleAccessibilityService
import com.plasticbuild.ripple.MainActivity
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import com.plasticbuild.ripple.ui.theme.RippleTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import java.util.UUID

/** The system assistant shares CTS's capture/chat surface but owns its own local-first chat. */
class AssistantActivity : ComponentActivity() {
    companion object {
        private const val REQUEST = "assistant_request"
        private const val CHAT = "assistant_chat"
        private const val RETIRING_CHAT = "assistant_retiring_chat"
        private const val CAMERA = "assistant_camera_uri"
        private const val CAMERA_CHAT = "assistant_camera_chat"
        private const val CAMERA_GUARD = "assistant_camera_guard"
        private const val EFFECT_START = "assistant_effect_start"
        internal fun intent(context: Context, requestId: String) = Intent(context, AssistantActivity::class.java)
            .putExtra(REQUEST, requestId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_NO_USER_ACTION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }

    private var requestId = ""
    // Android retains this object only in RAM across configuration changes, never in the saved Bundle.
    private data class RetainedGhostOwner(val requestId: String, val url: String,
        val camera: Uri? = null, val cameraGuard: String? = null)
    private var chatUrl by mutableStateOf<String?>(null)
    private var screenshot by mutableStateOf<Bitmap?>(null)
    private var copyManager by mutableStateOf<CopyTextOverlayManager?>(null)
    private var loading by mutableStateOf(true)
    private var staging by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)
    private var captureComplete by mutableStateOf(false)
    private var voiceRevision by mutableIntStateOf(0)
    private var microphoneReady by mutableStateOf(false)
    private var searchNavigation by mutableStateOf<AssistantSearchNavigation?>(null)
    private var voiceSession = AssistantVoiceSession(false)
    private val voiceMic = AssistantMicrophoneState()
    private var voiceTranscript by mutableStateOf("")
    private var microphoneRestart: Job? = null
    private var microphoneSilence: Job? = null
    private val silenceDeadline = AssistantSilenceTimeout()
    private val voiceEcho = AssistantVoiceEcho()
    private var retiringChat: String? = null
    private var sessionGeneration = 0
    private var assistantEffectStart = android.os.SystemClock.uptimeMillis()
    private var createJob: Job? = null
    private var stageJob: Job? = null
    private var phoneActionJob: Job? = null
    private var translationJob: Job? = null
    private var translationSerial = 0L
    private var translation by mutableStateOf<AssistantTranslationPresentation?>(null)
    private var pendingMapAction by mutableStateOf<AssistantPhoneAction.Map?>(null)
    private var pendingCamera: Uri? = null
    private var pendingCameraChat: String? = null
    private var cameraGuardToken: String? = null
    private var pendingMicrophoneChat: String? = null
    private lateinit var dictation: AssistantDictation
    private lateinit var speech: AssistantSpeech
    private var screenDismissal: ScreenSessionDismissal? = null
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = pendingMicrophoneChat; pendingMicrophoneChat = null
        if (target != null && target == chatUrl && !isFinishing) {
            if (granted) { voiceMic.enable(); microphoneReady = true } else { voiceMic.pause(); message = "Microphone access was not allowed. You can type instead." }
        }
    }
    private val camera = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        ExternalActivityGuard.finish(this, cameraGuardToken); cameraGuardToken = null
        val uri = pendingCamera ?: return@registerForActivityResult
        val target = pendingCameraChat
        pendingCamera = null; pendingCameraChat = null
        if (!success || target == null || target != chatUrl || isFinishing) {
            AssistantCamera.delete(this, uri)
            if (success) message = "The photo was not added because that assistant conversation closed."
        } else {
            message = null
            ChatAttachmentOperations.start(this, target, home = false, uri = uri, camera = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val now = android.os.SystemClock.uptimeMillis()
        assistantEffectStart = savedInstanceState?.getLong(EFFECT_START)?.takeIf { it in 1L..now } ?: now
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        enableEdgeToEdge()
        ThemeSupport.initialize(this)
        AssistantWindowSurface.apply(window)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        OverlayNavigation.opened(this)
        RippleAccessibilityService.setCaptureVisible(true)
        dictation = AssistantDictation(this, onText = { value ->
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isVoiceEcho(value)) {
                voiceTranscript = value
                if (speech.speaking && AssistantVoicePolicy.shouldInterrupt(value, speech.activeText)) speech.stop()
                if (voiceSession.recognized(value)) { message = "Preparing your request…"; voiceRevision++ }
            }
        }, onPartial = { value ->
            if (!isVoiceEcho(value)) {
                voiceTranscript = value
                if (speech.speaking && AssistantVoicePolicy.shouldInterrupt(value, speech.activeText)) {
                    speech.stop()
                }
            }
        }, onSpeechWindow = voiceEcho::heardBetween,
            onMicrophoneReady = ::armSilenceDeadline,
            onVoiceActivity = { voiced, capturedAt -> if (voiced) silenceDeadline.heard(capturedAt) },
            onSilence = ::muteAfterSilence,
            onMicrophoneReleased = {
                WakeWordRuntime.assistantMicrophoneOwned(this, dictation.microphoneOwned)
                voiceRevision++; refreshMutedWake()
            })
        speech = AssistantSpeech(this)
        screenDismissal = ScreenSessionDismissal(this, Runnable { finish() }, allowLockedInvocation = true)
        val retained = lastCustomNonConfigurationInstance as? RetainedGhostOwner
        val retainedChat = retained?.takeIf { it.requestId == savedInstanceState?.getString(REQUEST) && AssistantLaunchCapture.accepts(it.requestId) }
            ?.url?.takeIf { url -> LumoSupport.conversation(url)?.let { it.ghost && runCatching { it.workspaceId == WorkspaceStore.id(this) }.getOrDefault(false) } == true }
        val savedChat = savedInstanceState?.getString(CHAT) ?: retainedChat
        if (retained != null && retainedChat == null) LumoSupport.closeAssistant(retained.url)
        val invocation = AssistantInvocationState.resolve(intent.getStringExtra(REQUEST),
            savedInstanceState?.getString(REQUEST), savedChat, AssistantLaunchCapture::accepts) {
            LumoSupport.conversation(it) != null
        }
        if (retained != null && (!invocation.restoring || invocation.chat != retained.url)) {
            retained.camera?.let { AssistantCamera.delete(this, it) }
            ExternalActivityGuard.finish(this, retained.cameraGuard)
        }
        requestId = invocation.trustedId ?: AssistantLaunchCapture.begin().also(AssistantLaunchCapture::completeWithoutScreenshot)
        retiringChat = (savedInstanceState?.getString(RETIRING_CHAT) ?: savedChat)?.takeUnless { it == invocation.chat }
        voiceSession = AssistantVoiceSession(invocation.trustedId != null && !invocation.restoring && AssistantPreferences.voiceOnLaunch(this))
        pendingCamera = AssistantCamera.restore(this, savedInstanceState?.getString(CAMERA))
        pendingCameraChat = savedInstanceState?.getString(CAMERA_CHAT)
        cameraGuardToken = savedInstanceState?.getString(CAMERA_GUARD)
        if (invocation.restoring && invocation.chat == retainedChat && retained != null) {
            pendingCamera = AssistantCamera.restore(this, retained.camera?.toString())
            pendingCameraChat = retainedChat.takeIf { pendingCamera != null }
            cameraGuardToken = retained.cameraGuard
        }
        if (!invocation.restoring) clearPendingCamera()
        openConversation(invocation.chat)
        lifecycleScope.launch {
            AssistantLaunchCapture.state.collect { capture ->
                if (capture.requestId == requestId) {
                    if (capture.screenshot !== screenshot) updateScreenshot(capture.screenshot)
                    captureComplete = capture.received
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                snapshotFlow {
                    val conversation = chatUrl?.let(LumoSupport::conversation)
                    listOf(chatUrl, loading, staging, captureComplete, voiceRevision, microphoneReady,
                        conversation?.busy, conversation?.mediaConsentPending, conversation?.error, conversation?.completedReplyId, conversation?.messages?.toList(),
                        dictation.listening, dictation.microphoneOwned, dictation.revision, speech.speaking, speech.preparing,
                        voiceMic.enabled, voiceMic.muted, voiceMic.holding)
                }.combine(ChatAttachmentOperations.state) { values, _ -> values }.collect { advanceVoice() }
            }
        }
        setContent {
            RippleTheme {
                val url = chatUrl
                val attachmentStates by ChatAttachmentOperations.state.collectAsState()
                val attachmentBusy = attachmentStates[url]?.busy == true
                val lifecycleState by lifecycle.currentStateFlow.collectAsState()
                if (url != null) RippleCaptureScreen(screenshot, onClose = { finish() }, copyTextManager = copyManager,
                    assistantUrl = url, onAssistantSubmit = { if (chatUrl == url) submitRequest(it) else false }, assistantSearchNavigation = searchNavigation, onAssistantSelectScreen = ::stopVoiceWork,
                    assistantGhost = LumoSupport.conversation(url)?.ghost, onAssistantGhostChange = ::changeGhost,
                    onAssistantNewChat = ::startFreshChat,
                    captureEffectStartUptime = assistantEffectStart,
                    // Keep the draft editable during preparation, but expose Send
                    // only while submitRequest can accept this assistant turn.
                    assistantSubmissionEnabled = !loading && !staging && !attachmentBusy && !isFinishing && lifecycleState == Lifecycle.State.RESUMED,
                    assistantMicrophone = {
                        val conversation = LumoSupport.conversation(url)
                        AssistantMicrophone(loading || staging || attachmentBusy || conversation?.busy == true, dictation.listening, dictation.level, voiceMic.muted,
                            ::toggleMicrophone, ::temporaryMicrophone, { if(voiceMic.release()){microphoneReady=false;dictation.stop();voiceSession.discardPendingSpeech()} })
                    },
                    assistantHeader = {
                        val conversation = LumoSupport.conversation(url)
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            // The title is centered over the entire header,
                            // including two 48dp controls and two 8dp gaps.
                            val titleWidth = (maxWidth - 136.dp).coerceAtLeast(48.dp).coerceAtMost(120.dp)
                            Text(conversation?.provider?.title ?: "Local AI", modifier = Modifier
                                .align(Alignment.Center).offset(x = 56.dp).width(titleWidth).semantics { selected = true; role = Role.Tab },
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                color = androidx.compose.ui.graphics.Color(ThemeSupport.text(this@AssistantActivity)),
                                style = MaterialTheme.typography.titleMedium)
                        }
                    },
                    assistantComposerHeader = { actions ->
                        val conversation = LumoSupport.conversation(url)
                        AssistantProviderPicker(conversation, loading || staging || attachmentBusy || conversation?.busy == true,
                            onInteraction = ::stopVoiceWork, onChoose = { choice, keep -> changeProvider(choice, keep) },
                            onReviewedContinue = { choice -> changeProvider(choice, true, reviewedWebsiteHistory = true) },
                            onOpenSettings = { if (!requireUnlock()) { stopVoiceWork(); startActivity(MainActivity.modelSettingsIntent(this@AssistantActivity)) } },
                            inlineComposer = true, composerActions = { actions() })
                    },
                    assistantControls = {
                        val conversation = LumoSupport.conversation(url)
                        Column {
                            translation?.let { result ->
                                // Ignore queued taps from an earlier card, provider or privacy session.
                                fun currentCard() = translation === result && chatUrl == url && conversation != null &&
                                    LumoSupport.conversation(url) === conversation && !isFinishing &&
                                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                                AssistantTranslationCard(result,
                                    onCancel = { if (currentCard()) {
                                        cancelTranslation()
                                        message = "Translation canceled. Nothing was sent online."
                                    } },
                                    onDismiss = { if (currentCard()) cancelTranslation() },
                                    onCopy = { value ->
                                        if (currentCard() && !deviceLocked()) {
                                            val copied = CaptureClipboard.write(this@AssistantActivity,
                                                "On-device translation", value, conversation?.ghost != false)
                                            if (!copied || android.os.Build.VERSION.SDK_INT < 33) {
                                                android.widget.Toast.makeText(this@AssistantActivity,
                                                    if (copied) "Translation copied" else "Could not copy this translation. Try again.",
                                                    android.widget.Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                    onRead = { if (currentCard() && !deviceLocked()) readTranslation(it) },
                                    onSettings = { if (currentCard() && !requireUnlock()) {
                                        stopVoiceWork()
                                        startActivity(MainActivity.settingsIntent(this@AssistantActivity))
                                    } })
                            }
                            AssistantControls(
                            showMicrophone = false,
                            busy = loading || staging || attachmentBusy || conversation?.busy == true,
                            hasScreen = screenshot != null,
                            listening = dictation.listening, speaking = speech.speaking,
                            status = message ?: dictation.status ?: speech.status,
                            transcript = voiceTranscript, microphoneLevel = dictation.level, muted = voiceMic.muted,
                            onTemporaryMicrophone = ::temporaryMicrophone,
                            onCancelTemporaryMicrophone = { if(voiceMic.release()){microphoneReady=false;dictation.stop();voiceSession.discardPendingSpeech()} },
                            onDictate = ::toggleMicrophone, onCamera = ::takePhoto,
                            onScreen = { voiceSession.cancelLaunch(); screenshot?.let { stageImage(it, ownsBitmap = false) } },
                            onSpeak = ::readReply,
                            searchService = AssistantPreferences.availableSearchTargets(this@AssistantActivity)
                                .firstOrNull { it.key == AssistantPreferences.searchTarget(this@AssistantActivity) }?.title ?: "Selected search service",
                            )
                        }
                    }, onAssistantCrop = { voiceSession.cancelLaunch(); stageImage(it, ownsBitmap = true) })
                else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface.copy(alpha = .94f)) {
                        Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            if (loading) CircularProgressIndicator()
                            Text(message ?: "Opening Local AI…")
                            if (!loading) TextButton(onClick = { openConversation(null) }) { Text("Retry") }
                            TextButton(onClick = { finish() }) { Text("Close") }
                        }
                    }
                }
                pendingMapAction?.let { action -> com.plasticbuild.ripple.maps.DefaultMapsAppPicker(
                    onDismiss = { pendingMapAction=null }, onChoose = { chosen ->
                        pendingMapAction = null
                        if (!requireUnlock()) {
                            val result = AssistantPhoneActions.launch(this@AssistantActivity, action, chosen)
                            if (result.opened) com.plasticbuild.ripple.maps.DefaultMapsApp.select(this@AssistantActivity, chosen)
                            message = result.message
                        }
                    }) }
            }
        }
        if (savedInstanceState == null) FeedbackHaptics.onActivation(this)
    }

    private fun openConversation(restored: String?) {
        createJob?.cancel()
        val turn = sessionGeneration
        loading = true
        createJob = lifecycleScope.launch {
            try {
                retiringChat?.let { previous ->
                    LumoSupport.finishAssistantSession(this@AssistantActivity, previous)
                    if (turn != sessionGeneration) return@launch
                    if (retiringChat == previous) retiringChat = null
                }
                val opened = restored?.takeIf { LumoSupport.conversation(it) != null }
                    ?: LumoSupport.createAssistantSession(this@AssistantActivity, ChatProvider.LOCAL)
                if (turn != sessionGeneration) { LumoSupport.closeAssistant(opened); return@launch }
                chatUrl = opened
                message = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (turn == sessionGeneration) message = failure.message ?: "Local AI could not open. Try again." }
            finally { if (turn == sessionGeneration) loading = false }
        }
    }

    private fun updateScreenshot(value: Bitmap?) {
        screenshot = value
        copyManager?.release()
        copyManager = value?.let { CopyTextOverlayManager(this, it, localOnly = true).apply { prepareText() } }
        RippleAccessibilityService.setCopyTextManager(copyManager)
    }

    /** true transfers a crop; the full captured screen is never recycled by this method. */
    private fun stageImage(image: Bitmap, ownsBitmap: Boolean, afterAccepted: (() -> Unit)? = null): Boolean {
        val target = chatUrl ?: return false
        val conversation = LumoSupport.conversation(target) ?: return false
        if (staging || retainedAttachmentBusy() || conversation.busy || isFinishing) return false
        val turn = sessionGeneration
        staging = true; message = null
        stageJob = lifecycleScope.launch {
            var accepted = false
            try {
                accepted = target == chatUrl && conversation.stageImage(image, "Screen selection")
                if (turn == sessionGeneration && !accepted) message = "The photo could not be added. Try again after the reply finishes."
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (turn == sessionGeneration) message = failure.message ?: "This photo could not be added." }
            catch (_: OutOfMemoryError) { if (turn == sessionGeneration) message = "Not enough memory for this photo. Select a smaller area." }
            finally { if (ownsBitmap && !image.isRecycled) image.recycle(); if (turn == sessionGeneration) staging = false }
            if (accepted && turn == sessionGeneration && target == chatUrl && !isFinishing &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) afterAccepted?.invoke()
        }
        return true
    }

    private fun retainedAttachmentBusy(): Boolean =
        chatUrl?.let { ChatAttachmentOperations.state.value[it]?.busy } == true

    private fun requestDictation() {
        WakeWordRuntime.assistantWakeReady(this, false)
        voiceSession.cancelLaunch()
        if (retainedAttachmentBusy()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingMicrophoneChat = chatUrl
            microphone.launch(Manifest.permission.RECORD_AUDIO)
        } else { voiceMic.enable(); microphoneReady = true; voiceRevision++ }
    }

    private fun toggleMicrophone() {
        cancelSilenceDeadline()
        microphoneRestart?.cancel(); microphoneRestart = null
        voiceSession.discardPendingSpeech(); microphoneReady = false
        if (voiceMic.muted || !voiceMic.enabled || !dictation.retryAllowed) {
            speech.stop(); requestDictation()
        } else {
            voiceMic.toggle(); dictation.stop(); message = "Microphone muted. Hold to talk, or tap to unmute."
        }
    }

    private fun temporaryMicrophone(pressed: Boolean) {
        cancelSilenceDeadline()
        if (pressed) {
            WakeWordRuntime.assistantWakeReady(this, false)
            if (!voiceMic.hold()) return
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                voiceMic.pause(); message = "Tap the microphone to allow access, then hold to talk."; return
            }
            microphoneRestart?.cancel(); microphoneRestart = null
            speech.stop(); microphoneReady = true; voiceRevision++
        } else if (voiceMic.release()) {
            // stopListening preserves the final recognition result; cancel would lose it.
            microphoneRestart?.cancel(); microphoneRestart = null
            microphoneReady = false; dictation.finish(); voiceRevision++
        }
    }

    private fun isVoiceEcho(value: String): Boolean {
        voiceEcho.observe(speech.activeText.takeIf { speech.speaking }, android.os.SystemClock.elapsedRealtime())
        return voiceEcho.isCapturedEcho(value)
    }

    private fun beginDictation() {
        WakeWordRuntime.assistantWakeReady(this, false)
        val now = android.os.SystemClock.elapsedRealtime()
        voiceEcho.observe(speech.activeText.takeIf { speech.speaking }, now)
        voiceEcho.beginUtterance(now)
        WakeWordRuntime.assistantMicrophoneOwned(this, true)
        message = null; voiceTranscript = ""; dictation.start(autoSend = !voiceMic.holding)
        WakeWordRuntime.assistantMicrophoneOwned(this, dictation.microphoneOwned)
    }

    private fun armSilenceDeadline() {
        // A quick reply may reopen capture before the previous quiet deadline.
        // Automatic restarts must not extend silence into perpetual listening.
        if (microphoneSilence?.isActive == true && silenceDeadline.remaining(android.os.SystemClock.elapsedRealtime()) != null) return
        cancelSilenceDeadline()
        if (voiceMic.holding || !voiceMic.wantsInput || isFinishing ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val turn = sessionGeneration
        silenceDeadline.start(android.os.SystemClock.elapsedRealtime())
        microphoneSilence = lifecycleScope.launch {
            while (turn == sessionGeneration && !isFinishing && voiceMic.wantsInput && !voiceMic.holding &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                val remaining = silenceDeadline.remaining(android.os.SystemClock.elapsedRealtime()) ?: break
                if (remaining == 0L) { muteAfterSilence(); break }
                kotlinx.coroutines.delay(remaining)
            }
        }
    }

    private fun cancelSilenceDeadline() {
        silenceDeadline.cancel(); microphoneSilence?.cancel(); microphoneSilence = null
    }

    private fun muteAfterSilence() {
        cancelSilenceDeadline()
        if (isFinishing || voiceMic.holding || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        voiceMic.pause(); microphoneRestart?.cancel(); microphoneRestart = null; microphoneReady = false
        voiceSession.cancelLaunch()
        // Final decoding already owns voiced PCM. Muting input must not lose that
        // genuine utterance or interrupt the assistant's legitimate spoken reply.
        if (dictation.capturing) dictation.finish()
        message = "Microphone muted after 3 seconds of silence. Tap to unmute, or hold to talk."
    }

    private fun advanceVoice() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing) {
            WakeWordRuntime.assistantWakeReady(this, false); return
        }
        val conversation = chatUrl?.let(LumoSupport::conversation) ?: run {
            WakeWordRuntime.assistantWakeReady(this, false); return
        }
        val microphoneAvailable = !loading && !staging && !retainedAttachmentBusy() && !conversation.busy && !conversation.mediaConsentPending
        voiceEcho.observe(speech.activeText.takeIf { speech.speaking }, android.os.SystemClock.elapsedRealtime())
        if (voiceSession.claimLaunch(microphoneAvailable, true)) requestDictation()
        // Retire the previous turn before consuming a final transcript from the same frame.
        val finishedReply = if (voiceSession.waitingForReply && microphoneAvailable)
            voiceSession.completedReply(false, conversation.error, conversation.completedReplyId, conversation.messages.toList())
        else null
        val newSpeech = voiceSession.hasPendingSpeech
        voiceSession.takeSpeech(microphoneAvailable, true, captureReady = captureComplete)?.let { spoken ->
            if (!submitRequest(spoken, fromSpeech = true)) {
                conversation.draft = listOf(conversation.draft.trimEnd(), spoken).filter { it.isNotBlank() }.joinToString("\n")
                voiceMic.pause()
                if (message == null && !conversation.mediaConsentPending) message = "The voice request is in the composer. Review it and send when ready."
            }
        }
        finishedReply?.takeUnless { newSpeech }?.let { reply ->
            if (AssistantPreferences.speakReplies(this)) {
                WakeWordRuntime.assistantWakeReady(this, false)
                speech.speak(reply)
            }
        }
        val canListen = microphoneAvailable && !voiceSession.hasPendingSpeech &&  !conversation.busy && voiceMic.wantsInput && !dictation.listening && (dictation.retryAllowed || microphoneReady)
        if (microphoneReady && canListen) { microphoneReady = false; beginDictation() }
        else if (canListen && microphoneRestart?.isActive != true) {
            microphoneRestart = lifecycleScope.launch {
                kotlinx.coroutines.delay(dictation.retryDelayMillis)
                microphoneRestart = null
                val active = chatUrl?.let(LumoSupport::conversation)
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing &&
                    voiceMic.wantsInput && dictation.retryAllowed && !dictation.listening && !loading && !staging &&
                    !retainedAttachmentBusy() && active?.busy == false && !active.mediaConsentPending) beginDictation()
            }
        }
        refreshMutedWake()
    }

    private fun mutedWakeAvailable(): Boolean =
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing &&
            ::dictation.isInitialized && ::speech.isInitialized && voiceMic.muted && !voiceMic.holding &&
            !dictation.listening && !dictation.microphoneOwned && !speech.speaking && !speech.preparing &&
            !loading && !staging && captureComplete && !retainedAttachmentBusy() && pendingCamera == null &&
            chatUrl?.let(LumoSupport::conversation)?.let { !it.busy && !it.mediaConsentPending } == true

    private fun refreshMutedWake() {
        if (::dictation.isInitialized) WakeWordRuntime.assistantMicrophoneOwned(this, dictation.microphoneOwned)
        WakeWordRuntime.assistantWakeReady(this, mutedWakeAvailable(), ::resumeMutedVoiceFromWake)
    }

    private fun resumeMutedVoiceFromWake() {
        if (!mutedWakeAvailable()) return
        // The wake detector releases capture and native inference before invoking this callback.
        requestDictation()
    }

    /** Called only by explicit typed Send or the final result of user-started speech. */
    private fun submitRequest(raw: String, fromSpeech: Boolean = false): Boolean {
        WakeWordRuntime.assistantWakeReady(this, false)
        voiceSession.cancelLaunch()
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || loading || staging || retainedAttachmentBusy() || isFinishing) return false
        val conversation = chatUrl?.let(LumoSupport::conversation) ?: return false
        if (conversation.busy || conversation.mediaConsentPending) return false
        val queuedDispatch = conversation.queueDispatchPending
        val text = if (fromSpeech) raw.trim().replace(Regex("\\s+"), " ") else raw.trim()
        message = null; microphoneRestart?.cancel(); microphoneRestart = null; dictation.stop(); speech.stop(); microphoneReady = false
        voiceSession.forgetReply()
        cancelTranslation()
        // Only this submitted text is parsed. Captured screens, attachments and history are never translation commands.
        when (val request = AssistantTranslationRequest.decide(text).let {
            if (BraveWebsiteSettings.useForTranslation(this) && it is AssistantTranslationRequest.Decision.Translate)
                AssistantTranslationRequest.Decision.None else it
        }) {
            is AssistantTranslationRequest.Decision.Translate -> {
                if (queuedDispatch) return conversation.rejectQueuedSend("Send a translation-screen request directly from the composer. Your queued text is kept.")
                if (requireUnlock()) return false
                launchTranslation(conversation, request.request, text, fromSpeech)
                return true
            }
            is AssistantTranslationRequest.Decision.Clarify -> {
                if (queuedDispatch) return conversation.rejectQueuedSend("Review this translation request and send it directly. Your queued text is kept.")
                translation = AssistantTranslationPresentation("", AssistantTranslationEngine.Result.Unavailable(request.message))
                return true
            }
            AssistantTranslationRequest.Decision.None -> Unit
        }
        // This hook is limited to the original typed Send/final dictation, never OCR, model output or restored turns.
        if (!queuedDispatch && conversation.provider.isLocal && conversation.stagedAttachments.isEmpty() && !deviceLocked()) {
            conversation.tryTaskPlanSend(text, this, assistantExplicit = true, fromVoice = fromSpeech)?.let { return it }
        }
        AssistantCalendarRequest.parse(text)?.let { request ->
            if (queuedDispatch) return conversation.rejectQueuedSend("Review this phone request and send it directly. Your queued text is kept.")
            if (requireUnlock()) return false
            val accepted = conversation.sendCalendarRequest(text, request, this, fromVoice = fromSpeech)
            message = conversation.messages.lastOrNull { it.role == "assistant" }?.text ?: conversation.error
            if (accepted && AssistantPreferences.speakReplies(this)) message?.let { speech.speak(it) }
            return accepted
        }
        val hasDocuments = conversation.stagedAttachments.isNotEmpty() || conversation.messages.any { it.attachments.isNotEmpty() }
        val localPdfRequest=LocalPdfTool.handles(text,conversation.stagedAttachments.any { it.pdf!=null } ||
            conversation.messages.any { item -> item.attachments.any { it.pdf!=null } }) ||
            AssistantPdfTools.requested(text, hasDocuments) || AssistantConversionTools.requested(text, hasDocuments) || AssistantCapabilities.requested(text) || ExplicitMemoryRequest.requested(text)
        if (!localPdfRequest && AssistantScreenRequest.requested(text) && conversation.stagedAttachments.isEmpty()) {
            if (queuedDispatch) return conversation.rejectQueuedSend("Select the screen and send that request directly. Your queued text is kept.")
            val image = screenshot
            if (deviceLocked() || image == null) {
                message = "Unlock your phone and launch the assistant again to ask about the screen."
                return false
            }
            conversation.draft = text
            return stageImage(image, ownsBitmap = false) {
                if ((conversation.draft.isBlank() || conversation.draft == text) && submitRequest(text, fromSpeech)) {
                    if(conversation.draft == text) conversation.draft = ""
                }
            }
        }
        // PDF edits use the explicit attached document locally, independent of phone handoffs.
        if (localPdfRequest) {
            if (requireUnlock()) return false
            return conversation.send(text, phoneActionHost = this, fromVoice = fromSpeech)
        }
        // Only this current typed Send/final speech can request a Clock action. Retained media is never an action source.
        val clockBinding = if (conversation.stagedAttachments.isEmpty()) AssistantPhoneActions.bindClockRequest(text) else null
        if (clockBinding != null) {
            if (queuedDispatch) return conversation.rejectQueuedSend("Review this phone request and send it directly. Your queued text is kept.")
            if (requireUnlock()) return false
            val result = AssistantPhoneActions.launchClockBinding(this, clockBinding)
            message = result.message
            if (!result.opened && AssistantPreferences.speakReplies(this)) speech.speak(result.message)
            return true
        }
        if (text.isNotBlank() && AssistantPreferences.phoneActionsEnabled(this)) {
            when (val parsed = AssistantPhoneActions.parse(text)) {
                is AssistantPhoneActionResult.Ready -> {
                    if (queuedDispatch) return conversation.rejectQueuedSend("Send this phone handoff directly. Your queued text is kept.")
                    if (parsed.action is AssistantPhoneAction.Alarm || parsed.action is AssistantPhoneAction.Timer || parsed.action == AssistantPhoneAction.Alarms) {
                        message = "Remove the staged attachment, then send the Clock request again. Nothing was sent to Clock."
                        return true
                    }
                    if (requireUnlock()) return false
                    if (parsed.action is AssistantPhoneAction.OpenApp) {
                        openInstalledApp(parsed.action, text, fromSpeech)
                        return true
                    }
                    val mapPackage = if (parsed.action is AssistantPhoneAction.Map) {
                        val saved = com.plasticbuild.ripple.maps.DefaultMapsApp.selected(this)
                        if (com.plasticbuild.ripple.maps.DefaultMapsApp.preferredIntent(this,
                                com.plasticbuild.ripple.maps.MapPlace(query = parsed.action.query).geoUri(), saved) == null) {
                            pendingMapAction = parsed.action
                            return true
                        }
                        saved
                    } else null
                    val result = AssistantPhoneActions.launch(this, parsed.action, mapPackage)
                    message = result.message
                    return result.opened
                }
                is AssistantPhoneActionResult.Clarify -> {
                    if (queuedDispatch) return conversation.rejectQueuedSend("Review this phone request and send it directly. Your queued text is kept.")
                    message = parsed.message
                    if (AssistantPreferences.speakReplies(this)) speech.speak(parsed.message)
                    return true
                }
                null -> Unit
            }
        }
        var query = text
        if (conversation.ghost) {
            val route = AssistantGhostSearchRouting.resolve(text, conversation.provider.isLocal)
            if (route.blockedReason != null) { message = route.blockedReason; return false }
            if (queuedDispatch && route.query != text) return conversation.rejectQueuedSend("Review this search and send it directly. Your queued text is kept.")
            query = route.query
        } else AssistantSearchRequest.forHandoff(text, conversation.messages.toList(), preferExplicitDestination = fromSpeech)?.let { request ->
            val route = AssistantSearchRouting.resolve(this, request)
            if (route.blockedReason != null) { message = route.blockedReason; return false }
            if (route.target != "local") {
                if (queuedDispatch) return conversation.rejectQueuedSend("Choose the search destination and send it directly. Your queued text is kept.")
                if (route.target == "google" && ChatRoutingSettings.localOnly(this)) {
                    message = "Local only is on. Choose an online assistant and press Send to approve this search."
                    return false
                }
                val engine = when (route.target) { "google" -> "Google"; "lumo" -> "Lumo"; "ask_brave" -> AskBraveBrowser.NAME; else -> return false }
                val url = if (route.target == "lumo") {
                    // A fresh text-only search never borrows the private assistant's screen or history.
                    LumoSupport.prepareText(this, route.query, manualOnline = ChatRoutingSettings.localOnly(this)); LumoSupport.currentUrl()
                } else if (route.target == "ask_brave") {
                    LumoSupport.prepareBraveText(this, route.query, manualOnline = ChatRoutingSettings.localOnly(this))
                } else route.webUrl
                if (url.isNullOrBlank()) { message = "This search service is unavailable. Nothing was sent."; return false }
                searchNavigation = AssistantSearchNavigation(UUID.randomUUID().toString(), engine, url)
                message = if (ChatRoutingSettings.localOnly(this)) "Ready for $engine. Press Send when you want to search online." else "Searching with $engine…"
                return true
            }
            if (queuedDispatch && route.query != text) return conversation.rejectQueuedSend("Review this search and send it directly. Your queued text is kept.")
            query = route.query
        }
        if (fromSpeech && !conversation.provider.isLocal && ChatRoutingSettings.localOnly(this)) {
            message = "Your voice request is ready. Press Send to share this turn with ${conversation.provider.title}."
            return false
        }
        voiceSession.awaitingReply(conversation.messages.map { it.id }.toSet())
        val target = chatUrl
        val expectedGeneration = sessionGeneration
        if (conversation.send(query, explicitOnline = !fromSpeech, onMediaDecision = { accepted ->
                if (!isFinishing && sessionGeneration == expectedGeneration && chatUrl == target) {
                    if (!accepted) voiceSession.forgetReply()
                    message = if (accepted) null else conversation.error
                    voiceRevision++
                }
            }, phoneActionHost = this, fromVoice = fromSpeech)) { voiceRevision++; return true }
        if (conversation.mediaConsentPending) { voiceRevision++; return false }
        voiceSession.forgetReply()
        message = conversation.error ?: "Wait for the current request to finish, then try again."
        return false
    }

    private fun openInstalledApp(action: AssistantPhoneAction.OpenApp, text: String, fromSpeech: Boolean) {
        val target = chatUrl ?: return
        val conversation = LumoSupport.conversation(target) ?: return
        val turn = sessionGeneration
        val draft = AssistantHandoffDraft.capture(conversation.draft, text, fromSpeech)
        // The visible explicit command survives cancellation/missing/ambiguous apps.
        // Only a successful handoff removes our retained command, never newer edits.
        conversation.draft = draft.retained
        staging = true; message = "Finding the installed app…"
        phoneActionJob = lifecycleScope.launch {
            try {
                val result = AssistantPhoneActions.launchInstalledApp(this@AssistantActivity, action)
                if (turn == sessionGeneration && chatUrl == target) {
                    message = result.message
                    if (result.opened) conversation.draft = draft.complete(conversation.draft)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (turn == sessionGeneration) message = "Installed apps could not be checked. Your request is still in the composer." }
            catch (_: OutOfMemoryError) { if (turn == sessionGeneration) message = "Not enough memory to check installed apps. Your request is still in the composer." }
            finally { if (turn == sessionGeneration) staging = false }
        }
    }

    private fun launchTranslation(conversation: LumoConversation, request: AssistantTranslationRequest, submitted: String, fromSpeech: Boolean) {
        val target = chatUrl ?: return
        val turn = sessionGeneration
        val serial = ++translationSerial
        val draft = AssistantHandoffDraft.capture(conversation.draft, submitted, fromSpeech)
        conversation.draft = draft.retained
        staging = true
        translation = AssistantTranslationPresentation("Checking on-device translation…")
        fun current() = serial == translationSerial && turn == sessionGeneration && chatUrl == target &&
            LumoSupport.conversation(target) === conversation && !isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        translationJob = lifecycleScope.launch {
            try {
                val result = AssistantTranslationEngine.run(request, AssistantTranslationEngine.backend(this@AssistantActivity), ::current,
                    progress = { status -> if (current()) translation = AssistantTranslationPresentation(status) })
                if (current()) {
                    translation = AssistantTranslationPresentation("", result)
                    if (result is AssistantTranslationEngine.Result.Success) {
                        conversation.draft = draft.complete(conversation.draft)
                        if (!result.verbatim && AssistantPreferences.speakReplies(this@AssistantActivity)) readTranslation(result.text)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            finally { if (serial == translationSerial) { staging = false; translationJob = null; voiceRevision++ } }
        }
    }

    private fun cancelTranslation() {
        ++translationSerial
        val active = translationJob
        translationJob = null; translation = null
        active?.cancel()
        if (active != null) staging = false
    }

    private fun readTranslation(value: String) {
        if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        WakeWordRuntime.assistantWakeReady(this, false)
        voiceSession.cancelLaunch(); dictation.stop(); microphoneReady = false
        speech.speak(value)
    }

    private fun readReply() {
        WakeWordRuntime.assistantWakeReady(this, false)
        voiceSession.cancelLaunch()
        if (speech.speaking) { speech.stop(); return }
        message = null; dictation.stop()
        val translated = (translation?.result as? AssistantTranslationEngine.Result.Success)?.text
        speech.speak(translated ?: chatUrl?.let(LumoSupport::conversation)?.messages?.lastOrNull { it.role == "assistant" }?.text.orEmpty())
    }

    private fun deviceLocked(): Boolean {
        val keyguard = getSystemService(android.app.KeyguardManager::class.java) ?: return true
        return keyguard.isDeviceLocked || keyguard.isKeyguardLocked
    }

    private fun requireUnlock(): Boolean {
        if (!deviceLocked()) return false
        stopVoiceWork()
        message = "Unlock your phone, then send this request again."
        getSystemService(android.app.KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        return true
    }

    private fun takePhoto() {
        WakeWordRuntime.assistantWakeReady(this, false)
        if (requireUnlock()) return
        voiceSession.cancelLaunch()
        val target = chatUrl ?: return
        if (staging || retainedAttachmentBusy() || pendingCamera != null || LumoSupport.conversation(target)?.busy != false) return
        message = null; dictation.stop(); speech.stop()
        try {
            val uri = AssistantCamera.create(this, transient = LumoSupport.conversation(target)?.ghost == true)
            pendingCamera = uri; pendingCameraChat = target
            cameraGuardToken = ExternalActivityGuard.begin(this)
            camera.launch(uri)
        } catch (failure: Exception) {
            ExternalActivityGuard.finish(this, cameraGuardToken); cameraGuardToken = null
            pendingCamera?.let { AssistantCamera.delete(this, it) }; pendingCamera = null; pendingCameraChat = null
            message = "No camera app is available. You can attach a photo from the gallery instead."
        }
    }

    private fun stopVoiceWork() {
        cancelTranslation()
        WakeWordRuntime.assistantWakeReady(this, false)
        cancelSilenceDeadline()
        voiceEcho.clear()
        voiceMic.pause(); microphoneRestart?.cancel(); microphoneRestart = null
        voiceSession.cancel(); pendingMicrophoneChat = null; microphoneReady = false
        dictation.stop(); speech.stop()
        phoneActionJob?.cancel(); phoneActionJob = null
    }

    private fun startFreshChat() {
        val target = chatUrl ?: return
        val current = LumoSupport.conversation(target) ?: return
        if (loading || staging || retainedAttachmentBusy() || pendingCamera != null || current.busy || current.mediaConsentPending ||
            current.stagedAttachments.isNotEmpty() || current.editingMessageId != null) {
            message = "Finish the request and send or remove pending attachments before starting a new chat."
            return
        }
        stopVoiceWork()
        voiceTranscript = ""; pendingMapAction = null; searchNavigation = null
        sessionGeneration++
        val turn = sessionGeneration
        loading = true; message = null
        createJob?.cancel()
        createJob = lifecycleScope.launch {
            try {
                // Same-provider transfer(false) already saves the source and
                // resets Ghost normally. Keep the selected local configuration.
                val next = LumoSupport.transferAssistant(this@AssistantActivity, target, current.provider, false)
                if (turn != sessionGeneration || chatUrl != target || isFinishing) { LumoSupport.closeAssistant(next); return@launch }
                chatUrl = next
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (turn == sessionGeneration) message = failure.message ?: "A new chat could not open. Your current chat is kept." }
            finally { if (turn == sessionGeneration) loading = false }
        }
    }

    private fun changeGhost(enabled: Boolean) {
        val target = chatUrl ?: return
        val current = LumoSupport.conversation(target) ?: return
        if (current.ghost == enabled) return
        if (current.queuedMessages.isNotEmpty()) { message = "Send or remove queued messages before changing Ghost mode."; return }
        if (loading || staging || retainedAttachmentBusy() || pendingCamera != null || current.busy || current.mediaConsentPending ||
            current.stagedAttachments.isNotEmpty()) {
            message = "Finish the request and send or remove pending attachments before changing Ghost mode."
            return
        }
        stopVoiceWork()
        voiceTranscript = ""; pendingMapAction = null; searchNavigation = null
        sessionGeneration++
        val turn = sessionGeneration
        loading = true; message = null
        createJob?.cancel()
        createJob = lifecycleScope.launch {
            try {
                val next = LumoSupport.setAssistantGhost(this@AssistantActivity, target, enabled)
                if (turn != sessionGeneration || chatUrl != target || isFinishing) { LumoSupport.closeAssistant(next); return@launch }
                chatUrl = next
                message = if (enabled) "Ghost on. New private chat; the screen is not attached."
                    else "Ghost discarded. New normal chat; the screen is not attached."
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (turn == sessionGeneration) message = failure.message ?: "Ghost mode could not change. Your current chat is kept." }
            finally { if (turn == sessionGeneration) loading = false }
        }
    }

    private fun changeProvider(choice: AssistantProviderChoice, continueChat: Boolean, reviewedWebsiteHistory: Boolean = false) {
        val target = chatUrl ?: return
        if (LumoSupport.conversation(target)?.queuedMessages?.isNotEmpty() == true) {
            message = "Send or remove the private queue before changing providers."; return
        }
        if (loading || staging || retainedAttachmentBusy() || pendingCamera != null || LumoSupport.conversation(target)?.busy != false) return
        val turn = sessionGeneration
        loading = true; stopVoiceWork()
        createJob = lifecycleScope.launch {
            try {
                val destination = ProviderRegistry.resolve(this@AssistantActivity, choice.provider.key)
                    ?: throw java.io.IOException("This assistant connection was removed.")
                if (!destination.enabled) throw java.io.IOException("This assistant connection is disabled.")
                if (choice.provider == ChatProvider.LOCAL && choice.profileId != null &&
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { LocalModelManager.installedModel(this@AssistantActivity, choice.profileId) } == null)
                    throw java.io.IOException("This local model is no longer installed. Choose another model or open Settings.")
                if (choice.provider == ChatProvider.LOCAL && choice.automatic &&
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { LocalModelManager.profiles.none { LocalModelManager.installedModel(this@AssistantActivity, it.id) != null } })
                    throw java.io.IOException("No local models are installed. Install a pack in Settings first.")
                if (destination.kind == ProviderKind.LOCAL && destination.localModelId.isNotBlank() &&
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ImportedLocalModels.files(this@AssistantActivity, destination.localModelId) } == null)
                    throw java.io.IOException("This imported model is no longer available.")
                val transferred = LumoSupport.transferAssistant(this@AssistantActivity, target, choice.provider, continueChat, reviewedWebsiteHistory, choice.review)
                if (turn == sessionGeneration && chatUrl == target) {
                    // The transfer already adopted this session; keep it owned if preparation fails.
                    chatUrl = transferred; searchNavigation = null
                    choice.applyLocalSelection(
                        setFusion = { LocalFusion.setEnabled(this@AssistantActivity, it) },
                        selectAutomatic = { LocalModelManager.selectAutomatic(this@AssistantActivity) },
                        selectAndPrepare = { LocalModelManager.selectAndPrepareProfile(this@AssistantActivity, it) })
                    // The shared preparation notice reports actual loading/ready/error state.
                    message = if (choice.provider.isLocal) "${choice.title()} selected." else "${choice.provider.title} is ready. Press Send to share your next message and attached context."
                } else LumoSupport.closeAssistant(transferred)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (turn == sessionGeneration) message = failure.message ?: "Could not change providers. Your local conversation is kept." }
            finally { if (turn == sessionGeneration) loading = false }
        }
    }

    override fun onNewIntent(intent: Intent) {
        cancelTranslation()
        WakeWordRuntime.assistantWakeReady(this, false)
        super.onNewIntent(intent); setIntent(intent)
        if (screenDismissal?.check() == false || isFinishing) return
        assistantEffectStart = android.os.SystemClock.uptimeMillis()
        voiceEcho.clear()
        cancelSilenceDeadline()
        sessionGeneration++; staging = false; message = null; pendingMicrophoneChat = null
        voiceMic.pause(); microphoneRestart?.cancel(); microphoneRestart = null; voiceTranscript = ""
        voiceSession.cancel(); microphoneReady = false; searchNavigation = null; captureComplete = false
        dictation.stop(); speech.stop(); stageJob?.cancel(); createJob?.cancel(); phoneActionJob?.cancel(); phoneActionJob = null
        retiringChat = chatUrl ?: retiringChat
        retiringChat?.let { ChatAttachmentOperations.cancelTarget(it); LumoSupport.conversation(it)?.stop() }
        chatUrl = null
        clearPendingCamera()
        AssistantLaunchCapture.close(requestId)
        val invocation = intent.getStringExtra(REQUEST)?.takeIf(AssistantLaunchCapture::accepts)
        requestId = invocation ?: AssistantLaunchCapture.begin().also(AssistantLaunchCapture::completeWithoutScreenshot)
        voiceSession = AssistantVoiceSession(invocation != null && AssistantPreferences.voiceOnLaunch(this))
        updateScreenshot(null); openConversation(null)
        AssistantLaunchCapture.state.value.takeIf { it.requestId == requestId }?.let { capture ->
            capture.screenshot?.let(::updateScreenshot); captureComplete = capture.received
        }
    }

    private fun clearPendingCamera() {
        ExternalActivityGuard.finish(this, cameraGuardToken); cameraGuardToken = null
        pendingCamera?.let { AssistantCamera.delete(this, it) }
        pendingCamera = null; pendingCameraChat = null
    }

    override fun finish() {
        WakeWordRuntime.assistantWakeReady(this, false)
        // Retire ownership at Close/Back, before Android's delayed onDestroy. A
        // rapid next system invocation must never see this chat as still active.
        if (!isFinishing) {
            cancelTranslation()
            cancelSilenceDeadline()
            voiceEcho.clear()
            sessionGeneration++
            voiceMic.pause(); microphoneRestart?.cancel(); microphoneRestart = null
            voiceSession.cancel(); microphoneReady = false; pendingMicrophoneChat = null
            if (::dictation.isInitialized) dictation.stop()
            if (::speech.isInitialized) speech.stop()
            stageJob?.cancel(); createJob?.cancel(); phoneActionJob?.cancel(); phoneActionJob = null
            chatUrl?.let { ChatAttachmentOperations.cancelTarget(it); LumoSupport.closeAssistant(it) }; chatUrl = null
            retiringChat?.let { ChatAttachmentOperations.cancelTarget(it); LumoSupport.closeAssistant(it) }; retiringChat = null
            AssistantLaunchCapture.close(requestId)
            clearPendingCamera()
            copyManager?.release(); copyManager = null; screenshot = null; searchNavigation = null
            RippleAccessibilityService.setCopyTextManager(null)
            OverlayNavigation.closed(this); RippleAccessibilityService.setCaptureVisible(false)
        }
        super.finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(REQUEST, requestId)
        outState.putLong(EFFECT_START, assistantEffectStart)
        listOf(CHAT, RETIRING_CHAT, CAMERA, CAMERA_CHAT, CAMERA_GUARD).forEach(outState::remove)
        // A Ghost identity and its transient camera URI never enter Android saved state.
        chatUrl?.takeUnless { LumoSupport.conversation(it)?.ghost == true }?.let { outState.putString(CHAT, it) }
        retiringChat?.takeUnless { LumoSupport.conversation(it)?.ghost == true }?.let { outState.putString(RETIRING_CHAT, it) }
        if (pendingCameraChat?.let { LumoSupport.conversation(it)?.ghost } == false) {
            outState.putString(CAMERA, pendingCamera?.toString()); outState.putString(CAMERA_CHAT, pendingCameraChat)
            outState.putString(CAMERA_GUARD, cameraGuardToken)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onRetainCustomNonConfigurationInstance(): Any? = chatUrl
        ?.takeIf { LumoSupport.conversation(it)?.ghost == true }
        ?.let { url -> RetainedGhostOwner(requestId, url, pendingCamera.takeIf { pendingCameraChat == url }, cameraGuardToken) }

    override fun onResume() { super.onResume(); if (screenDismissal?.check() == false || isFinishing) return; WakeWordRuntime.assistantVisible(this, true); OverlayNavigation.resumed(this); RippleAccessibilityService.setCaptureVisible(true) }
    override fun onPause() {
        cancelTranslation()
        WakeWordRuntime.assistantWakeReady(this, false)
        cancelSilenceDeadline()
        screenDismissal?.check()
        voiceEcho.clear()
        voiceMic.pause(); microphoneRestart?.cancel(); microphoneRestart = null
        voiceSession.cancel(); microphoneReady = false
        if (phoneActionJob?.isActive == true) message = null
        phoneActionJob?.cancel(); phoneActionJob = null
        dictation.stop(); speech.stop(); RippleAccessibilityService.setCaptureVisible(false)
        WakeWordRuntime.assistantVisible(this, false)
        super.onPause()
    }
    override fun onStop() {
        chatUrl?.let { url -> lifecycleScope.launch {
            try { LumoSupport.saveAssistant(this@AssistantActivity, url) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* closeAssistant retains its own durable save queue on final exit. */ }
        } }
        super.onStop()
    }
    override fun onDestroy() {
        cancelTranslation()
        WakeWordRuntime.assistantWakeReady(this, false)
        cancelSilenceDeadline()
        screenDismissal?.close(); screenDismissal = null
        microphoneRestart?.cancel(); voiceMic.pause()
        dictation.stop(); speech.close(); copyManager?.release(); copyManager = null
        WakeWordRuntime.assistantVisible(this, false)
        RippleAccessibilityService.setCopyTextManager(null)
        OverlayNavigation.closed(this)
        RippleAccessibilityService.setCaptureVisible(false)
        if (isFinishing || !isChangingConfigurations && (chatUrl?.let { LumoSupport.conversation(it)?.ghost } == true || retiringChat?.let { LumoSupport.conversation(it)?.ghost } == true)) {
            ExternalActivityGuard.finish(this, cameraGuardToken); cameraGuardToken = null
            chatUrl?.let { ChatAttachmentOperations.cancelTarget(it); LumoSupport.closeAssistant(it) }
            retiringChat?.let { ChatAttachmentOperations.cancelTarget(it); LumoSupport.closeAssistant(it) }; retiringChat = null
            AssistantLaunchCapture.close(requestId)
            pendingCamera?.let { AssistantCamera.delete(this, it) }
        }
        screenshot = null
        super.onDestroy()
    }
}
