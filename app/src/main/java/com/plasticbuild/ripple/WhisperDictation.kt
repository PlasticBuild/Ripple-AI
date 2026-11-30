package com.plasticbuild.ripple

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import androidx.core.content.ContextCompat
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.math.sqrt

/** No network recognizer, saved recording, or language-specific Android speech service is used. */
internal object WhisperNative {
    init { System.loadLibrary("ripple_whisper") }
    external fun load(path: String): Long
    external fun transcribe(handle: Long, audio: FloatArray, language: String): String
    external fun cancel(handle: Long)
    external fun release(handle: Long)
}

internal fun interface WhisperSessionFactory {
    fun create(callbacks: WhisperRecordingCallbacks): WhisperRecordingSession
}

internal interface WhisperRecordingSession {
    fun start(autoSend: Boolean)
    fun finish()
    fun stop()
}

internal interface WhisperRecordingCallbacks {
    fun microphoneReady()
    /** Delivered after the capture lane has actually closed its microphone, even after cancellation. */
    fun microphoneReleased() = Unit
    fun voiceActivity(voiced: Boolean, capturedAtMillis: Long) = Unit
    fun silenceTimeout() = failed("No speech detected. Microphone muted after 3 seconds of silence.", canRetry = false)
    fun level(value: Float)
    fun partial(value: String)
    /** Monotonic capture times, independent of potentially delayed native decoding. */
    fun speechWindow(startedAtMillis: Long, endedAtMillis: Long) = Unit
    fun decoding()
    fun result(value: String)
    fun failed(message: String, canRetry: Boolean)
}

internal interface WhisperMicrophone : AutoCloseable {
    fun start()
    /** A nonblocking read. Only the capture worker owns or releases the recorder. */
    fun read(samples: ShortArray): Int
}

internal interface WhisperDecoder : AutoCloseable {
    fun transcribe(samples: FloatArray): String
    /** Requests native abort without waiting for decoding or releasing its context. */
    fun cancel()
}

/** A single decoder lane bounds native model memory even when the microphone is rapidly toggled. */
private object WhisperWorkers {
    private fun lane(name: String) = ThreadPoolExecutor(0, 1, 20L, TimeUnit.SECONDS,
        LinkedBlockingQueue<Runnable>()) { action -> Thread(action, name).apply { isDaemon = true } }
    val capture = lane("Ripple voice capture")
    val decode = lane("Ripple offline speech")
}

internal class WhisperDictationSession(
    private val context: Context,
    private val callbacks: WhisperRecordingCallbacks,
    private val microphoneFactory: () -> WhisperMicrophone = { AndroidWhisperMicrophone(context) },
    private val decoderFactory: () -> WhisperDecoder = { NativeWhisperDecoder(context) },
    private val clockMillis: () -> Long = { android.os.SystemClock.elapsedRealtime() }
) : WhisperRecordingSession {
    private data class Request(val samples: FloatArray, val final: Boolean,
        val speechStartedAt: Long, val speechEndedAt: Long)
    private val active = AtomicBoolean(false)
    private val finishing = AtomicBoolean(false)
    private val decoding = AtomicBoolean(false)
    private val requests = ArrayBlockingQueue<Request>(1)
    private val requestLock = Any()
    private val captureFinished = CountDownLatch(1)
    @Volatile private var decoder: WhisperDecoder? = null
    @Volatile private var lastPartial = ""

    override fun start(autoSend: Boolean) {
        check(active.compareAndSet(false, true)) { "A microphone session starts once." }
        // Capture starts independently of model extraction/loading so the beginning of speech is
        // retained. Both lanes retire after inactivity; neither owns a background microphone.
        WhisperWorkers.capture.execute { capture(autoSend) }
        WhisperWorkers.decode.execute(::decode)
    }

    override fun finish() { finishing.set(true) }

    override fun stop() {
        synchronized(requestLock) { active.set(false); discardRequests() }
        finishing.set(true)
        decoder?.cancel()
    }

    private fun capture(autoSend: Boolean) {
        var capturedUtterance: WhisperUtterance? = null
        var recordedPcm: ShortArray? = null
        var microphone: WhisperMicrophone? = null
        var lastLevelSamples = 0
        var lastPartialSamples = 0
        var voicedSinceLastLevel = false
        try {
            if (!active.get()) return
            val utterance = WhisperUtterance().also { capturedUtterance = it }
            val pcm = ShortArray(WhisperUtterance.FRAME_SAMPLES).also { recordedPcm = it }
            microphone = microphoneFactory()
            if (!active.get()) return
            microphone.start()
            if (active.get()) callbacks.microphoneReady()
            val startedAt = clockMillis()
            var lastAudioAt = startedAt
            var speechStartedAt: Long? = null
            var speechEndedAt = startedAt
            while (active.get()) {
                if (finishing.get()) { queueFinal(utterance, speechStartedAt ?: startedAt, speechEndedAt); break }
                val now = clockMillis()
                if (now - startedAt >= MAX_RECORDING_MILLIS) {
                    queueFinal(utterance, speechStartedAt ?: startedAt, speechEndedAt); break
                }
                if (autoSend && !utterance.hasSpeech && now - startedAt >= NO_SPEECH_MILLIS) {
                    silenceTimeout(); break
                }
                val count = microphone.read(pcm)
                if (count < 0) throw MicrophoneFailure()
                if (count == 0) {
                    if (now - lastAudioAt >= ZERO_AUDIO_MILLIS) {
                        fail("No microphone audio was received. Check microphone access, then tap to retry.", canRetry = false)
                        break
                    }
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(8))
                    continue
                }
                lastAudioAt = now
                val update = utterance.accept(pcm, count)
                voicedSinceLastLevel = voicedSinceLastLevel || update.voiced
                if (update.voiced && utterance.hasSpeech) {
                    if (speechStartedAt == null) speechStartedAt = maxOf(startedAt,
                        now - WhisperUtterance.ATTACK_SAMPLES * 1000L / WhisperUtterance.SAMPLE_RATE)
                    speechEndedAt = now
                }
                if (utterance.inputSamples - lastLevelSamples >= WhisperUtterance.SAMPLE_RATE / 10) {
                    lastLevelSamples = utterance.inputSamples
                    if (active.get()) { callbacks.level(update.level); callbacks.voiceActivity(voicedSinceLastLevel, now) }
                    voicedSinceLastLevel = false
                }
                if (utterance.atLimit || autoSend && update.endpoint) {
                    queueFinal(utterance, speechStartedAt ?: startedAt, speechEndedAt); break
                }
                if (autoSend && !utterance.hasSpeech && utterance.inputSamples >= NO_SPEECH_SAMPLES) {
                    silenceTimeout()
                    break
                }
                // Full-prefix partials preserve words across pauses. Do not queue more inference
                // while a decode is running, and throttle it to avoid competing with typing/UI.
                if (utterance.utteranceSamples >= FIRST_PARTIAL_SAMPLES &&
                    (lastPartialSamples == 0 || utterance.inputSamples - lastPartialSamples >= PARTIAL_INTERVAL_SAMPLES) &&
                    !decoding.get() && requests.isEmpty()) {
                    val samples = utterance.snapshot()
                    if (samples != null) {
                        lastPartialSamples = utterance.inputSamples
                        synchronized(requestLock) {
                            if (!active.get() || !requests.offer(Request(samples, false,
                                    speechStartedAt ?: startedAt, speechEndedAt))) samples.fill(0f)
                        }
                    }
                }
            }
        } catch (_: SecurityException) {
            fail("Microphone access was not allowed. You can type instead.", canRetry = false)
        } catch (_: OutOfMemoryError) {
            fail("Not enough free memory for offline voice. Close other apps and tap to retry.", canRetry = false)
        } catch (_: Exception) {
            fail("The microphone could not record. Check microphone access, then tap to retry.", canRetry = false)
        } finally {
            runCatching { microphone?.close() }
            recordedPcm?.fill(0); capturedUtterance?.clear()
            runCatching { callbacks.microphoneReleased() }
            captureFinished.countDown()
        }
    }

    private fun queueFinal(utterance: WhisperUtterance, speechStartedAt: Long, speechEndedAt: Long) {
        if (!active.get()) return
        finishing.set(true)
        val samples = utterance.snapshot()
        if (samples == null) {
            fail("No speech detected. Tap the microphone to try again, or type.", canRetry = true)
            return
        }
        synchronized(requestLock) {
            discardRequests()
            if (!active.get() || !requests.offer(Request(samples, true, speechStartedAt, speechEndedAt))) {
                samples.fill(0f); return
            }
        }
        if (active.get()) callbacks.decoding()
    }

    private fun decode() {
        var finalText: String? = null
        var finalWindow: Pair<Long, Long>? = null
        try {
            if (!active.get()) return
            // Speech inference has lower scheduler priority than input and rendering.
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            val engine = decoderFactory()
            decoder = engine
            if (!active.get()) { engine.cancel(); return }
            while (active.get()) {
                val request = requests.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (!active.get()) { request.samples.fill(0f); break }
                decoding.set(true)
                val text = try { WhisperTranscript.clean(engine.transcribe(request.samples)) }
                    finally { request.samples.fill(0f); decoding.set(false) }
                if (!active.get()) break
                if (request.final) {
                    // A completed partial is preferable to dropping a deliberate held utterance
                    // when the final pass reports empty. Both came only from voiced PCM.
                    finalText = text.ifBlank { lastPartial }
                    finalWindow = request.speechStartedAt to request.speechEndedAt
                    break
                }
                if (text.isNotBlank()) {
                    lastPartial = text
                    callbacks.speechWindow(request.speechStartedAt, request.speechEndedAt)
                    callbacks.partial(text)
                }
            }
        } catch (_: LinkageError) {
            fail("The offline voice runtime is unavailable. You can type instead.", canRetry = false)
        } catch (_: OutOfMemoryError) {
            fail("Not enough free memory for offline voice. Close other apps and tap to retry.", canRetry = false)
        } catch (_: Exception) {
            fail("Offline voice could not finish. Nothing was sent online; tap the microphone to retry.", canRetry = false)
        } finally {
            val engine = decoder; decoder = null
            runCatching { engine?.close() }
            discardRequests()
            // Recording ends before publishing a final turn, preventing a new automatic turn
            // from racing the previous recorder's release. The nonblocking owner exits quickly.
            if (finalText != null) {
                captureFinished.await(2, TimeUnit.SECONDS)
                if (active.compareAndSet(true, false)) {
                    finalWindow?.let { callbacks.speechWindow(it.first, it.second) }
                    callbacks.result(finalText!!)
                }
            }
            lastPartial = ""
        }
    }

    private fun fail(message: String, canRetry: Boolean) {
        if (active.compareAndSet(true, false)) {
            decoder?.cancel()
            callbacks.failed(message, canRetry)
        }
    }
    private fun silenceTimeout() {
        if (active.compareAndSet(true, false)) { decoder?.cancel(); callbacks.silenceTimeout() }
    }

    private fun discardRequests() {
        while (true) { val value = requests.poll() ?: return; value.samples.fill(0f) }
    }

    private class MicrophoneFailure : Exception()
    companion object {
        const val NO_SPEECH_SAMPLES = WhisperUtterance.SAMPLE_RATE * 3
        const val NO_SPEECH_MILLIS = 3_000L
        const val MAX_RECORDING_MILLIS = 60_000L
        const val ZERO_AUDIO_MILLIS = 2_500L
        const val FIRST_PARTIAL_SAMPLES = WhisperUtterance.SAMPLE_RATE * 3 / 2
        const val PARTIAL_INTERVAL_SAMPLES = WhisperUtterance.SAMPLE_RATE * 3
    }
}

private class NativeWhisperDecoder(context: Context) : WhisperDecoder {
    private val prepared = WhisperModel.resolveSelected(context)
    @Volatile private var handle = WhisperNative.load(prepared.file.absolutePath)
    init { check(handle != 0L) { "The bundled voice model could not load." } }
    override fun transcribe(samples: FloatArray) = WhisperNative.transcribe(handle, samples, prepared.language)
    override fun cancel() { val current = handle; if (current != 0L) WhisperNative.cancel(current) }
    override fun close() {
        val current = handle; handle = 0L
        if (current != 0L) WhisperNative.release(current)
    }
}

private class AndroidWhisperMicrophone(private val context: Context) : WhisperMicrophone {
    private var recorder: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    override fun start() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Microphone access was revoked before recording started.")
        }
        val minimum = AudioRecord.getMinBufferSize(WhisperUtterance.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "16 kHz microphone capture is unavailable." }
        val active = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(WhisperUtterance.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum, WhisperUtterance.SAMPLE_RATE / 2)).build()
        recorder = active
        check(active.state == AudioRecord.STATE_INITIALIZED) { "Microphone initialization failed." }
        // Optional hardware AEC helps barge-in on supported devices; transcript echo filtering
        // in AssistantActivity remains the final gate. It cannot promise perfect speaker rejection.
        echoCanceler = runCatching {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(active.audioSessionId)
                ?.also { it.enabled = true } else null
        }.getOrNull()
        noiseSuppressor = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(active.audioSessionId)
                ?.also { it.enabled = true } else null
        }.getOrNull()
        active.startRecording()
        check(active.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "The microphone did not start." }
    }
    override fun read(samples: ShortArray): Int = recorder?.read(samples, 0, samples.size,
        AudioRecord.READ_NON_BLOCKING) ?: AudioRecord.ERROR_INVALID_OPERATION
    override fun close() {
        val active = recorder; recorder = null
        runCatching { active?.stop() }
        runCatching { echoCanceler?.release() }; echoCanceler = null
        runCatching { noiseSuppressor?.release() }; noiseSuppressor = null
        runCatching { active?.release() }
    }
}

/** PCM and energy endpointing are independent of Android/JNI and can be tested with real samples. */
internal class WhisperUtterance(private val quietMillis: Long = AssistantDictation.QUIET_MILLIS) {
    data class Update(val level: Float, val endpoint: Boolean, val voiced: Boolean)
    private val audio = FloatArray(MAX_SAMPLES)
    private val preRoll = FloatArray(PRE_ROLL_SAMPLES)
    private var preRollIndex = 0
    private var preRollCount = 0
    private var attackSamples = 0
    private var voicedSamples = 0
    private var quietSamples = 0
    private var voiceEnd = 0
    private var noiseFloor = .00075f
    var inputSamples = 0; private set
    var utteranceSamples = 0; private set
    var hasSpeech = false; private set
    val atLimit get() = utteranceSamples >= MAX_SAMPLES || inputSamples >= MAX_INPUT_SAMPLES

    fun accept(pcm: ShortArray, count: Int = pcm.size): Update {
        require(count in 1..pcm.size)
        val rms = WhisperPcm.rms(pcm, count)
        // Quieter/farther speech must not need phone-provider AGC to clear a loud fixed floor.
        // Reject high-crossing broadband noise before lowering the relative energy threshold.
        val transient = WhisperPcm.isTransient(pcm, count, rms)
        val voice = rms >= maxOf(.0025f, noiseFloor * 2.4f) &&
            WhisperPcm.crossingRate(pcm, count) < .38f && !transient
        inputSamples += count
        if (voice) { attackSamples += count; quietSamples = 0 }
        else {
            attackSamples = 0; quietSamples += count
            // A sharp keyboard tap must not raise the sustained room-noise estimate
            // and make the user's subsequent quiet words impossible to recognize.
            if (!hasSpeech && !transient) noiseFloor = (noiseFloor * .95f + rms * .05f).coerceIn(.0005f, .012f)
        }
        if (!hasSpeech) {
            for (index in 0 until count) {
                preRoll[preRollIndex] = WhisperPcm.sample(pcm[index])
                preRollIndex = (preRollIndex + 1) % preRoll.size
                preRollCount = minOf(preRollCount + 1, preRoll.size)
            }
            if (attackSamples >= ATTACK_SAMPLES) {
                hasSpeech = true
                val start = (preRollIndex - preRollCount + preRoll.size) % preRoll.size
                for (index in 0 until preRollCount) audio[utteranceSamples++] = preRoll[(start + index) % preRoll.size]
                voicedSamples = attackSamples; voiceEnd = utteranceSamples
            }
        } else {
            val copied = minOf(count, audio.size - utteranceSamples)
            for (index in 0 until copied) audio[utteranceSamples + index] = WhisperPcm.sample(pcm[index])
            utteranceSamples += copied
            if (voice) { voicedSamples += count; voiceEnd = utteranceSamples }
        }
        return Update(WhisperPcm.level(rms), hasSpeech && voicedSamples >= MIN_VOICED_SAMPLES &&
            quietSamples >= (quietMillis * SAMPLE_RATE / 1000).toInt(), voice)
    }

    /** Remove long trailing silence, preserving a short word-ending margin. */
    fun snapshot(): FloatArray? = if (!hasSpeech || voicedSamples < MIN_VOICED_SAMPLES) null
        else audio.copyOf(minOf(utteranceSamples, voiceEnd + SAMPLE_RATE / 4)).also(WhisperPcm::boostQuietSpeech)

    fun clear() { audio.fill(0f); preRoll.fill(0f) }
    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_SAMPLES = SAMPLE_RATE / 20
        const val PRE_ROLL_SAMPLES = SAMPLE_RATE * 3 / 10
        const val ATTACK_SAMPLES = SAMPLE_RATE / 10
        const val MIN_VOICED_SAMPLES = SAMPLE_RATE * 3 / 20
        const val MAX_SAMPLES = SAMPLE_RATE * 30
        const val MAX_INPUT_SAMPLES = SAMPLE_RATE * 60
    }
}

internal object WhisperPcm {
    fun sample(value: Short): Float = value.toFloat() / 32768f
    /** Removing DC rejects constant offsets and prevents invalid animation levels. */
    fun rms(samples: ShortArray, count: Int): Float {
        require(count in 1..samples.size)
        var sum = 0.0; var squared = 0.0
        for (index in 0 until count) {
            val value = sample(samples[index]).toDouble()
            sum += value; squared += value * value
        }
        val mean = sum / count
        return sqrt((squared / count - mean * mean).coerceAtLeast(0.0)).toFloat()
    }
    fun level(rms: Float) = if (rms.isFinite()) (rms * 9f).coerceIn(0f, 1f) else 0f

    /** Sparse keyboard taps have sharp peaks and little sustained energy. */
    fun isTransient(samples: ShortArray, count: Int, rms: Float): Boolean {
        if (!rms.isFinite() || rms <= 0f) return true
        var total = 0L
        for (index in 0 until count) total += samples[index]
        val mean = total.toFloat() / count
        var peak = 0f
        val windows = minOf(5, count)
        var sustained = 0
        for (window in 0 until windows) {
            val start = window * count / windows
            val end = (window + 1) * count / windows
            var energy = 0.0
            for (index in start until end) {
                val value = (samples[index] - mean) / 32768f
                peak = maxOf(peak, kotlin.math.abs(value))
                energy += value * value
            }
            if (sqrt(energy / (end - start)) >= rms * .5f) sustained++
        }
        return peak > rms * 8f || sustained * 5 < windows * 3
    }

    fun crossingRate(samples: ShortArray, count: Int): Float {
        if (count < 2) return 0f
        var total = 0L
        for (index in 0 until count) total += samples[index]
        val mean = total.toFloat() / count
        var crossings = 0
        var positive = samples[0] >= mean
        for (index in 1 until count) {
            val next = samples[index] >= mean
            if (next != positive) crossings++
            positive = next
        }
        return crossings.toFloat() / (count - 1)
    }

    /** Gain is applied only after voiced frames passed endpointing; it never promotes silence. */
    fun boostQuietSpeech(samples: FloatArray) {
        if (samples.isEmpty()) return
        var squared = 0.0; var peak = 0f
        for (value in samples) {
            squared += value * value
            peak = maxOf(peak, kotlin.math.abs(value))
        }
        val rms = sqrt(squared / samples.size).toFloat()
        if (!rms.isFinite() || rms <= 0f || peak <= 0f) return
        val gain = minOf(8f, .04f / rms, .95f / peak).coerceAtLeast(1f)
        if (gain > 1f) for (index in samples.indices) samples[index] *= gain
    }
}

internal object WhisperTranscript {
    private val tokens = Regex("\\[[_A-Z][^]]*]|<\\|[^>]+\\|>")
    private val spaces = Regex("\\s+")
    fun clean(value: String): String {
        val text = value.replace(tokens, " ").replace(spaces, " ").trim().take(4000)
        return text.takeIf { it.any(Char::isLetterOrDigit) }.orEmpty()
    }
}
