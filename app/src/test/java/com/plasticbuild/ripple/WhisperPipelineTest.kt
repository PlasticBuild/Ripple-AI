package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WhisperPipelineTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun voice() = ShortArray(WhisperUtterance.FRAME_SAMPLES) {
        (sin(2 * PI * 220 * it / WhisperUtterance.SAMPLE_RATE) * 4000).toInt().toShort()
    }

    @Test fun deliberateReleaseDecodesVoicedPcmAndReleasesBothResourcesBeforeResult() {
        val microphone = Microphone()
        val decoder = Decoder()
        val callbacks = Callbacks()
        val session = WhisperDictationSession(app, callbacks, { microphone }, { decoder })
        try {
            session.start(autoSend = false); await(callbacks.ready)
            repeat(12) { microphone.frames += voice() }
            awaitUntil { microphone.readCount.get() >= 12 }
            session.finish(); await(callbacks.ended)
            assertEquals(listOf("Merhaba dünya"), callbacks.results.toList())
            assertEquals(1, decoder.calls.get())
            await(callbacks.released)
            assertEquals(0L, microphone.closed.count); assertEquals(0L, decoder.closed.count)
            assertTrue(decoder.audioSizes.single() >= 16_000 / 5)
            assertTrue(callbacks.failures.isEmpty())
            assertEquals(1, callbacks.windows.size)
            assertTrue(callbacks.windows.single().first <= callbacks.windows.single().second)
        } finally { session.stop() }
    }

    @Test fun cancellingAnInFlightDecodeAbortsItAndNeverPublishesItsLateResult() {
        val microphone = Microphone()
        val decoder = Decoder(block = true)
        val callbacks = Callbacks()
        val session = WhisperDictationSession(app, callbacks, { microphone }, { decoder })
        try {
            session.start(autoSend = false); await(callbacks.ready)
            repeat(12) { microphone.frames += voice() }
            awaitUntil { microphone.readCount.get() >= 12 }
            session.finish(); await(decoder.entered)
            session.stop(); await(decoder.closed); await(microphone.closed); await(callbacks.released)
            assertTrue(decoder.cancels.get() >= 1)
            assertTrue(callbacks.results.isEmpty()); assertTrue(callbacks.partials.isEmpty())
        } finally { session.stop(); decoder.continueDecode.countDown() }
    }

    @Test fun silenceTimesOutWithoutAnyWhisperInferenceOrHallucinatedTurn() {
        val microphone = Microphone()
        val decoder = Decoder()
        val callbacks = Callbacks()
        val loaded = CountDownLatch(1)
        val session = WhisperDictationSession(app, callbacks, { microphone }, {
            loaded.countDown(); decoder
        })
        try {
            session.start(autoSend = true); await(callbacks.ready); await(loaded)
            repeat(245) { microphone.frames += ShortArray(800) }
            await(callbacks.ended); await(microphone.closed); await(decoder.closed)
            assertEquals(0, decoder.calls.get()); assertTrue(callbacks.results.isEmpty())
            assertEquals(listOf(false), callbacks.retryFlags.toList())
            assertTrue(callbacks.failures.single().contains("No speech"))
        } finally { session.stop() }
    }

    @Test fun partialInferenceDoesNotOverlapFinalInferenceAndAQuietEndpointSendsOnce() {
        val microphone = Microphone()
        val decoder = Decoder(block = true)
        val callbacks = Callbacks()
        val session = WhisperDictationSession(app, callbacks, { microphone }, { decoder })
        try {
            session.start(autoSend = true); await(callbacks.ready)
            repeat(40) { microphone.frames += voice() }
            await(decoder.entered)
            repeat(32) { microphone.frames += ShortArray(800) }
            await(callbacks.finalQueued)
            assertEquals(1, decoder.calls.get())
            decoder.continueDecode.countDown()
            await(callbacks.ended); await(decoder.closed); await(microphone.closed)
            assertEquals(2, decoder.calls.get())
            assertEquals(1, decoder.maximumConcurrent.get())
            assertEquals(listOf("Merhaba dünya"), callbacks.results.toList())
        } finally { session.stop(); decoder.continueDecode.countDown() }
    }

    @Test fun typingClicksTimeOutMutedWithoutInferenceOrHallucinatedWords() {
        val microphone = Microphone(); val decoder = Decoder(); val callbacks = Callbacks()
        val session = WhisperDictationSession(app, callbacks, { microphone }, { decoder })
        try {
            session.start(autoSend = true); await(callbacks.ready)
            repeat(70) { index ->
                microphone.frames += ShortArray(800).apply {
                    this[(index * 71) % 800] = 12_000
                    this[(index * 71 + 1) % 800] = -9_000
                }
            }
            await(callbacks.ended); await(microphone.closed)
            assertEquals(0, decoder.calls.get()); assertTrue(callbacks.results.isEmpty())
            assertEquals(listOf(false), callbacks.retryFlags.toList())
            assertTrue(callbacks.activities.none { it })
        } finally { session.stop() }
    }

    @Test fun continuousVoicePastThreeSecondsDoesNotTriggerSilenceMute() {
        val microphone = Microphone(); val decoder = Decoder(); val callbacks = Callbacks()
        val session = WhisperDictationSession(app, callbacks, { microphone }, { decoder })
        try {
            session.start(autoSend = true); await(callbacks.ready)
            repeat(100) { microphone.frames += voice() }
            awaitUntil { microphone.readCount.get() >= 100 }
            assertTrue(callbacks.failures.isEmpty()); assertTrue(callbacks.activities.any { it })
            assertEquals(1L, callbacks.ended.count)
            session.finish(); await(callbacks.ended)
            assertEquals(listOf("Merhaba dünya"), callbacks.results.toList())
        } finally { session.stop() }
    }

    @Test fun modelFailureClosesRecordingAndDoesNotKeepRetryingADeadRuntime() {
        val microphone = Microphone()
        val callbacks = Callbacks()
        val session = WhisperDictationSession(app, callbacks, { microphone }, {
            throw IllegalStateException("Synthetic model failure")
        })
        try {
            session.start(autoSend = true); await(callbacks.ended)
            // If loading fails before the capture lane starts, there is intentionally no recorder.
            awaitUntil { microphone.started.get() == 0 || microphone.closed.count == 0L }
            assertEquals(listOf(false), callbacks.retryFlags.toList())
            assertTrue(callbacks.results.isEmpty())
        } finally { session.stop() }
    }

    @Test fun cancellingBeforeModelLoadCompletesCannotStartTranscriptionAfterward() {
        val microphone = Microphone()
        val decoder = Decoder()
        val loading = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val callbacks = Callbacks()
        val session = WhisperDictationSession(app, callbacks, { microphone }, {
            loading.countDown(); assertTrue(proceed.await(5, TimeUnit.SECONDS)); decoder
        })
        try {
            session.start(autoSend = false); await(loading)
            repeat(12) { microphone.frames += voice() }
            session.finish(); session.stop(); proceed.countDown()
            await(decoder.closed)
            assertEquals(0, decoder.calls.get()); assertTrue(callbacks.results.isEmpty())
        } finally { proceed.countDown(); session.stop() }
    }

    @Test fun microphoneReturningZeroForeverHasAWallClockTimeoutAndReleasesIt() {
        val microphone = Microphone()
        val decoder = Decoder()
        val callbacks = Callbacks()
        val clock = AtomicLong(0)
        val session = WhisperDictationSession(app, callbacks, { microphone }, { decoder },
            clockMillis = { clock.getAndAdd(500L) })
        try {
            session.start(autoSend = true); await(callbacks.ended); await(microphone.closed)
            assertEquals(0, decoder.calls.get())
            assertTrue(callbacks.results.isEmpty())
            assertEquals(listOf(false), callbacks.retryFlags.toList())
            assertTrue(callbacks.failures.single().contains("No microphone audio"))
        } finally { session.stop() }
    }

    private fun await(latch: CountDownLatch) = assertTrue("Worker did not reach its bounded checkpoint", latch.await(5, TimeUnit.SECONDS))
    private fun awaitUntil(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < until) Thread.sleep(8)
        assertTrue("Worker condition did not complete", condition())
    }

    private class Microphone : WhisperMicrophone {
        val frames = LinkedBlockingQueue<ShortArray>()
        val readCount = AtomicInteger()
        val started = AtomicInteger()
        val closed = CountDownLatch(1)
        override fun start() { started.incrementAndGet() }
        override fun read(samples: ShortArray): Int {
            val frame = frames.poll() ?: return 0
            frame.copyInto(samples); readCount.incrementAndGet(); return frame.size
        }
        override fun close() { closed.countDown() }
    }
    private class Decoder(private val block: Boolean = false) : WhisperDecoder {
        val calls = AtomicInteger(); val cancels = AtomicInteger()
        val closed = CountDownLatch(1); val entered = CountDownLatch(1)
        val continueDecode = CountDownLatch(if (block) 1 else 0)
        val audioSizes = ConcurrentLinkedQueue<Int>()
        val maximumConcurrent = AtomicInteger(); private val running = AtomicInteger()
        override fun transcribe(samples: FloatArray): String {
            calls.incrementAndGet(); audioSizes += samples.size
            maximumConcurrent.updateAndGet { maxOf(it, running.incrementAndGet()) }
            entered.countDown()
            try {
                assertTrue(continueDecode.await(5, TimeUnit.SECONDS))
                return "Merhaba dünya"
            } finally { running.decrementAndGet() }
        }
        override fun cancel() { cancels.incrementAndGet(); continueDecode.countDown() }
        override fun close() { closed.countDown() }
    }
    private class Callbacks : WhisperRecordingCallbacks {
        val released = CountDownLatch(1)
        val ready = CountDownLatch(1); val ended = CountDownLatch(1); val finalQueued = CountDownLatch(1)
        val results = ConcurrentLinkedQueue<String>(); val partials = ConcurrentLinkedQueue<String>()
        val failures = ConcurrentLinkedQueue<String>(); val retryFlags = ConcurrentLinkedQueue<Boolean>()
        val windows = ConcurrentLinkedQueue<Pair<Long, Long>>()
        val activities = ConcurrentLinkedQueue<Boolean>()
        override fun microphoneReady() { ready.countDown() }
        override fun microphoneReleased() { released.countDown() }
        override fun level(value: Float) = Unit
        override fun voiceActivity(voiced: Boolean, capturedAtMillis: Long) { activities += voiced }
        override fun partial(value: String) { partials += value }
        override fun speechWindow(startedAtMillis: Long, endedAtMillis: Long) {
            windows += startedAtMillis to endedAtMillis
        }
        override fun decoding() { finalQueued.countDown() }
        override fun result(value: String) { results += value; ended.countDown() }
        override fun failed(message: String, canRetry: Boolean) {
            failures += message; retryFlags += canRetry; ended.countDown()
        }
    }
}
