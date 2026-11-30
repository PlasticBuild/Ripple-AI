package com.plasticbuild.ripple

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import java.util.Locale

/** A foreground utterance recorded locally and decoded by the user's selected offline Whisper model. */
internal class AssistantDictation(context: Context, private val onText: (String) -> Unit,
    private val onPartial: (String) -> Unit = {},
    private val sessionFactory: WhisperSessionFactory = WhisperSessionFactory { callbacks ->
        WhisperDictationSession(context.applicationContext, callbacks)
    }, private val onSpeechWindow: (Long, Long) -> Unit = { _, _ -> },
    private val onMicrophoneReady: () -> Unit = {},
    private val onVoiceActivity: (Boolean, Long) -> Unit = { _, _ -> },
    private val onSilence: () -> Unit = {},
    private val onMicrophoneReleased: () -> Unit = {}) {
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var session: WhisperRecordingSession? = null
    private var generation = 0
    private var finishing = false
    private val microphoneOwners = mutableSetOf<Int>()
    var microphoneOwned by mutableStateOf(false); private set
    var listening by mutableStateOf(false); private set
    var capturing by mutableStateOf(false); private set
    var status by mutableStateOf<String?>(null); private set
    var partial by mutableStateOf(""); private set
    var level by mutableStateOf(0f); private set
    var retryAllowed by mutableStateOf(true); private set
    var retryDelayMillis by mutableStateOf(1_200L); private set
    var revision by mutableStateOf(0); private set

    fun start(autoSend: Boolean = true) {
        stop(); retryAllowed = true
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            retryAllowed = false; status = "Allow microphone access to dictate. You can also type."; return
        }
        val turn = ++generation
        listening = true; status = "Starting offline voice…"
        fun current() = turn == generation && listening
        fun deliver(action: () -> Unit) { handler.post { if (current()) action() } }
        val callbacks = object : WhisperRecordingCallbacks {
            override fun microphoneReleased() {
                // This acknowledgment survives stop(), but an old token cannot release a newer mic.
                handler.post {
                    if (microphoneOwners.remove(turn)) {
                        microphoneOwned = microphoneOwners.isNotEmpty()
                        onMicrophoneReleased()
                    }
                }
            }
            override fun microphoneReady() = deliver {
                if (!finishing) { capturing = true; status = "Listening on device… Speak now."; onMicrophoneReady() }
            }
            override fun voiceActivity(voiced: Boolean, capturedAtMillis: Long) = deliver { onVoiceActivity(voiced, capturedAtMillis) }
            override fun silenceTimeout() = deliver {
                stop(); retryAllowed = false
                status = "Microphone muted after 3 seconds of silence. Tap to unmute, or hold to talk."
                onSilence()
            }
            override fun level(value: Float) = deliver {
                level = value.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            }
            override fun partial(value: String) = deliver {
                val text = value.trim().take(4000)
                if (text.isNotBlank()) { partial = text; onPartial(text) }
            }
            override fun speechWindow(startedAtMillis: Long, endedAtMillis: Long) = deliver {
                onSpeechWindow(startedAtMillis, endedAtMillis)
            }
            override fun decoding() = deliver {
                finishing = true; capturing = false; level = 0f
                // Keep listening true until the worker releases the mic and native model. Otherwise
                // Activity's multi-turn listener can start another microphone during final decoding.
                status = "Recognizing your speech on device…"
            }
            override fun result(value: String) = deliver {
                val text = value.trim().take(4000)
                stop()
                if (text.isNotBlank()) onText(text)
                else status = "No speech recognized. Tap the microphone to try again, or type."
            }
            override fun failed(message: String, canRetry: Boolean) = deliver {
                stop(); retryAllowed = canRetry; retryDelayMillis = 1_500L; status = message
            }
        }
        try {
            val active = sessionFactory.create(callbacks)
            session = active
            microphoneOwners.add(turn); microphoneOwned = true
            active.start(autoSend)
        } catch (_: Exception) {
            stop(); retryAllowed = false
            microphoneOwners.remove(turn); microphoneOwned = microphoneOwners.isNotEmpty()
            status = "Offline voice could not start. Nothing was sent online; you can type instead."
        }
    }

    fun finish() {
        if (!listening || finishing) return
        finishing = true; status = "Recognizing your speech on device…"
        session?.finish()
    }

    fun stop() {
        generation++
        val previous = session; session = null
        previous?.stop()
        finishing = false; capturing = false; listening = false; partial = ""; level = 0f; status = null; revision++
    }

    companion object { const val QUIET_MILLIS = 1_500L }
}

/** Speaks only with a voice advertised as installed and offline by the system TTS engine. */
internal class AssistantSpeech(context: Context) {
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var closed = false
    private var pending: String? = null
    private var generation = 0
    private var initialization = 0
    private var initializationDeadline: Runnable? = null
    private var utteranceDeadline: Runnable? = null
    private var previewPending = false
    var loadingVoices by mutableStateOf(false); private set
    var voices by mutableStateOf<List<AssistantInstalledVoice>>(emptyList()); private set
    var voiceEngine by mutableStateOf(""); private set
    var defaultVoiceName by mutableStateOf<String?>(null); private set
    var speaking by mutableStateOf(false); private set
    var status by mutableStateOf<String?>(null); private set

    var activeText by mutableStateOf(""); private set
    var preparing by mutableStateOf(false); private set

    fun speak(text: String) = speak(text, preview = false)

    fun preview() = speak("Hello. This is your assistant voice. You can adjust the speed and pitch here.", preview = true)

    /** Called only while the explicit voice-options screen is open; never synthesizes audio. */
    fun prepareVoices() {
        if (closed) return
        if (ready) { updateVoices(); return }
        initialize()
    }

    private fun speak(text: String, preview: Boolean) {
        if (closed) return
        val value = spokenText(text)
        if (value.isBlank()) { status = "There is no reply to read aloud yet."; return }
        stop()
        pending = value; activeText = value; preparing = true
        previewPending = preview
        status = "Preparing offline voice…"
        if (ready) { speakPending(); return }
        initialize()
    }

    private fun initialize() {
        if (engine != null) return
        val attempt = ++initialization
        loadingVoices = true
        try {
            engine = TextToSpeech(app) { result ->
                handler.post {
                    if (closed || attempt != initialization) return@post
                    initializationDeadline?.let(handler::removeCallbacks); initializationDeadline = null
                    loadingVoices = false
                    ready = result == TextToSpeech.SUCCESS
                    if (ready) { updateVoices(); speakPending() } else {
                        discardEngine()
                        status = "A text-to-speech engine is unavailable. The reply is still shown as text."
                    }
                }
            }
            initializationDeadline = Runnable {
                if (attempt == initialization && !ready) {
                    discardEngine()
                    status = "The offline voice did not start. Tap Read aloud to try again."
                }
            }.also { handler.postDelayed(it, 8_000) }
        } catch (_: Exception) { discardEngine(); status = "Offline read aloud is unavailable on this device." }
    }

    private fun updateVoices() {
        val tts = engine ?: return
        try {
            voiceEngine = tts.defaultEngine.orEmpty()
            defaultVoiceName = tts.defaultVoice?.name
            voices = tts.voices.orEmpty().map { voice ->
                AssistantInstalledVoice(voice.name, voice.locale.toLanguageTag(), voice.quality, voice.latency,
                    voice.isNetworkConnectionRequired, TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty())
            }.filter { it.offline }.sortedWith(compareBy<AssistantInstalledVoice> { it.languageLabel() }.thenBy { it.name })
            if (voices.isEmpty()) status = "No installed offline voice is available. Open Android voice settings to add one."
        } catch (_: Exception) {
            voices = emptyList()
            status = "Installed voices could not be read. Open Android voice settings or try again."
        }
    }

    private fun speakPending() {
        val tts = engine ?: return
        val value = pending ?: return
        pending = null; preparing = false
        val preview = previewPending
        previewPending = false
        try {
            updateVoices()
            val options = AssistantVoicePreferences.load(app)
            val chosen = AssistantVoiceSelection.choose(voices, voiceEngine, defaultVoiceName, options, Locale.getDefault())
            val voice = tts.voices.orEmpty().firstOrNull { it.name == chosen?.name && offlineVoice(it.isNetworkConnectionRequired, it.features.orEmpty()) }
            if (voice == null || tts.setVoice(voice) != TextToSpeech.SUCCESS) {
                status = "No installed offline voice is available. Install a voice in Android's text-to-speech settings."
                return
            }
            if (tts.setSpeechRate(options.rate) != TextToSpeech.SUCCESS || tts.setPitch(options.pitch) != TextToSpeech.SUCCESS) {
                status = "This voice could not apply the speech settings. Try System default or another installed voice."
                return
            }
            val turn = ++generation
            val id = "assistant-$turn"
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) { handler.post { if (turn == generation) { speaking = true; status = "Reading aloud on device…" } } }
                override fun onDone(utteranceId: String?) { handler.post { if (turn == generation) { clearUtteranceDeadline(); speaking = false; status = null } } }
                @Deprecated("Android compatibility callback")
                override fun onError(utteranceId: String?) { failed() }
                override fun onError(utteranceId: String?, errorCode: Int) { failed() }
                private fun failed() { handler.post { if (turn == generation) { clearUtteranceDeadline(); speaking = false; status = "Offline read aloud could not finish." } } }
            })
            if (tts.speak(value, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.ERROR) status = "Offline read aloud could not start."
            else {
                speaking = true
                if (preview) utteranceDeadline = Runnable {
                    if (turn == generation) { stop(); status = "Preview finished. Tap Preview voice to listen again." }
                }.also { handler.postDelayed(it, 20_000) }
            }
        } catch (_: Exception) { speaking = false; status = "Offline read aloud is unavailable." }
    }

    fun stop() {
        generation++; pending = null
        previewPending = false
        clearUtteranceDeadline()
        runCatching { engine?.stop() }
        speaking = false; preparing = false; activeText = ""; status = null
    }

    fun close() {
        stop(); closed = true
        discardEngine()
    }

    private fun discardEngine() {
        initialization++
        loadingVoices = false
        initializationDeadline?.let(handler::removeCallbacks); initializationDeadline = null
        pending = null; preparing = false; activeText = ""
        runCatching { engine?.shutdown() }; engine = null; ready = false
    }

    private fun clearUtteranceDeadline() { utteranceDeadline?.let(handler::removeCallbacks); utteranceDeadline = null }

    companion object {
        internal fun offlineVoice(network: Boolean, features: Set<String>) = !network && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features
        internal fun spokenText(text: String): String = text.replace(Regex("```[\\s\\S]*?```"), " Code block. ")
            .replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
            .replace(Regex("https?://\\S+"), " link ").replace(Regex("[*#`]+"), "")
            .trim().take(minOf(4000, TextToSpeech.getMaxSpeechInputLength()))
    }
}
