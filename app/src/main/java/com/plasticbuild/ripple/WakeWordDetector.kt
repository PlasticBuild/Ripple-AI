package com.plasticbuild.ripple

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal interface WakeWordMicrophone : AutoCloseable {
    fun start()
    fun read(frame: ShortArray): Int
}

internal interface WakeWordDecoder : AutoCloseable {
    fun transcribe(samples: FloatArray): String
    fun cancel()
}

/** One capture/decode lane: the mic is released before any model is loaded. */
internal class WakeWordDetector(
    private val microphoneFactory: () -> WakeWordMicrophone,
    private val decoderFactory: () -> WakeWordDecoder,
    private val allowed: () -> Boolean,
    private val onStatus: (String) -> Unit,
    private val onWake: () -> Unit,
    private val onFailure: (Throwable) -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val decodeCancelMs: Long = WakeWordPolicy.DECODE_CANCEL_MS,
    private val lane: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "ripple-wake-candidate")
    },
    private val deadlines: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ripple-wake-cancel").apply { isDaemon = true }
    },
    private val delivery: Executor = Executor { it.run() },
) : AutoCloseable {
    private val generation = AtomicInteger()
    private val requested = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val budget = WakeWordBudget()
    private var stopSignal: CountDownLatch? = null
    @Volatile private var microphone: WakeWordMicrophone? = null
    @Volatile private var decoder: WakeWordDecoder? = null

    val running: Boolean get() = requested.get()

    @Synchronized fun start() {
        if (closed.get() || !requested.compareAndSet(false, true)) return
        val token = generation.incrementAndGet()
        val stopped = CountDownLatch(1)
        stopSignal = stopped
        lane.execute { capture(token, stopped) }
    }

    fun stop() {
        val (mic, engine) = synchronized(this) {
            requested.set(false)
            generation.incrementAndGet()
            stopSignal?.countDown()
            stopSignal = null
            microphone to decoder
        }
        // Only stop resources owned by the retiring session. No native call under the state lock.
        runCatching { mic?.close() }
        runCatching { engine?.cancel() }
    }

    @Synchronized private fun retire(token: Int): Boolean {
        if (token != generation.get()) return false
        stopSignal = null
        return requested.getAndSet(false) && !closed.get()
    }

    private fun status(token: Int, message: String) {
        delivery.execute { if (active(token)) onStatus(message) }
    }

    private fun active(token: Int) = requested.get() && !closed.get() && generation.get() == token && allowed()

    private fun capture(token: Int, stopped: CountDownLatch) {
        var terminal: (() -> Unit)? = null
        val frame = ShortArray(WakeWordPolicy.FRAME_SAMPLES)
        val gate = WakeWordCandidateGate()
        try {
            while (active(token)) {
                if (!budget.canStart(now())) {
                    val seconds = ((budget.retryAt(now()) - now() + 999L) / 1_000L).coerceAtLeast(1)
                    status(token, "Wake recognition resumes in $seconds s · noise/work budget")
                    // The mic is closed here. Wait for the actual budget deadline or a stop,
                    // instead of polling ten times per second while the device is quiet.
                    while (active(token)) {
                        val time = now()
                        val delay = budget.retryAt(time) - time
                        if (delay <= 0) break
                        if (stopped.await(delay, TimeUnit.MILLISECONDS)) return
                    }
                    if (!active(token)) return
                }
                val mic = microphoneFactory()
                microphone = mic
                var candidate: FloatArray? = null
                try {
                    if (!active(token)) return
                    mic.start()
                    var lastAudio = now()
                    status(token, "Listening for Hey Ripple")
                    while (active(token) && candidate == null) {
                        val count = mic.read(frame)
                        when {
                            count > 0 -> { lastAudio = now(); candidate = gate.accept(frame, count) }
                            count == 0 -> {
                                check(now() - lastAudio <= 5_000L) { "The microphone is not providing audio" }
                                Thread.sleep(15L)
                            }
                            active(token) -> error("Microphone capture was interrupted")
                        }
                    }
                } finally {
                    mic.close()
                    if (microphone === mic) microphone = null
                }
                val audio = candidate ?: return
                try {
                    if (active(token) && recognize(token, audio)) {
                        if (active(token)) terminal = onWake
                        return
                    }
                } finally { audio.fill(0f); gate.clear() }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Throwable) {
            if (active(token)) terminal = { onFailure(error) }
        } finally {
            frame.fill(0)
            gate.clear()
            // Keep this request occupied until the service consumes its terminal event.
            // An eligibility refresh must not start another capture in the delivery gap.
            val event = terminal
            if (event == null) retire(token)
            else try {
                delivery.execute { if (retire(token) && allowed()) event() }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                retire(token)
            }
        }
    }

    private fun recognize(token: Int, audio: FloatArray): Boolean {
        val started = now()
        if (!budget.started(started)) return false
        val expired = AtomicBoolean()
        val candidateEngine = AtomicReference<WakeWordDecoder?>()
        var engine: WakeWordDecoder? = null
        val timeout = deadlines.schedule({
            expired.set(true)
            runCatching { candidateEngine.get()?.cancel() }
        }, decodeCancelMs, TimeUnit.MILLISECONDS)
        try {
            status(token, "Checking wake phrase on device")
            if (!active(token)) return false
            engine = decoderFactory()
            candidateEngine.set(engine)
            decoder = engine
            if (!active(token) || expired.get()) { engine.cancel(); return false }
            WhisperPcm.boostQuietSpeech(audio)
            val result = engine.transcribe(audio)
            return active(token) && !expired.get() && WakeWordPolicy.matches(result)
        } finally {
            timeout.cancel(false)
            candidateEngine.set(null)
            // The decoder closes only after transcribe returns, preventing cancel/free races.
            engine?.close()
            if (decoder === engine) decoder = null
            budget.finished(started, now())
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stop()
        lane.shutdownNow()
        deadlines.shutdownNow()
    }
}

internal class WakeWordNativeDecoder(context: Context) : WakeWordDecoder {
    private var handle = WhisperNative.load(WhisperModel.ensureBundled(context).absolutePath)
    private val lock = Any()
    init { check(handle != 0L) { "Offline wake model could not be loaded" } }
    override fun transcribe(samples: FloatArray): String {
        val current = synchronized(lock) { handle }
        check(current != 0L)
        return WhisperNative.transcribe(current, samples, "en")
    }
    override fun cancel() = synchronized(lock) { if (handle != 0L) WhisperNative.cancel(handle) }
    override fun close() = synchronized(lock) {
        if (handle != 0L) { WhisperNative.release(handle); handle = 0L }
    }
}

internal class WakeWordAudioRecord(context: Context) : WakeWordMicrophone {
    private val app = context.applicationContext
    private var recorder: AudioRecord? = null
    private val lock = Any()

    override fun start() = synchronized(lock) {
        // A service eligibility check can become stale before this worker obtains the mic.
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            throw SecurityException("Microphone permission is required for Hey Ripple")
        val minimum = AudioRecord.getMinBufferSize(WakeWordPolicy.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "The microphone format is unavailable" }
        try {
            val record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(WakeWordPolicy.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(minimum * 2, WakeWordPolicy.FRAME_SAMPLES * 4)).build()
            recorder = record
            check(record.state == AudioRecord.STATE_INITIALIZED) { "The microphone could not be initialized" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "The microphone did not start" }
        } catch (revoked: SecurityException) {
            // Android may revoke permission after the check or reject capture under its privacy policy.
            runCatching { close() }
            throw SecurityException("Microphone access was revoked or blocked by Android", revoked)
        }
    }

    override fun read(frame: ShortArray): Int = synchronized(lock) {
        val record = recorder ?: return@synchronized 0
        if (record.activeRecordingConfiguration?.isClientSilenced == true)
            error("Microphone access is currently silenced by Android")
        record.read(frame, 0, frame.size, AudioRecord.READ_NON_BLOCKING)
    }

    override fun close() = synchronized(lock) {
        val record = recorder ?: return@synchronized
        recorder = null
        try { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
        finally { record.release() }
    }
}
