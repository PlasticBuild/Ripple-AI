package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

class WakeWordDetectorTest {
    @Test fun sixtySecondsOfSilenceAndTypingNeverLoadOrRunTheSpeechModel() {
        val mic = Microphone(); val loads = AtomicInteger(); val allowed = AtomicBoolean(true)
        val detector = detector({ mic }, { loads.incrementAndGet(); Decoder() }, allowed)
        try {
            detector.start(); await(mic.started)
            repeat(1_200) { mic.frames += ShortArray(800) }
            repeat(100) { mic.frames += ShortArray(800).apply { this[14] = 12_000; this[15] = -9_000 } }
            awaitUntil { mic.reads.get() == 1_300 }
            detector.stop(); await(mic.closed)
            assertEquals(0, loads.get())
        } finally { detector.close() }
    }

    @Test fun microphoneAndDecoderAreReleasedBeforeARecognizedWakeIsPublished() {
        val mic = Microphone(); val decoder = Decoder(); val allowed = AtomicBoolean(true)
        val woke = CountDownLatch(1)
        val detector = detector({ mic }, {
            assertEquals(0L, mic.closed.count); decoder
        }, allowed, onWake = {
            assertEquals(0L, mic.closed.count); assertEquals(0L, decoder.closed.count)
            allowed.set(false); woke.countDown()
        })
        try {
            detector.start(); await(mic.started); candidate(mic)
            await(woke)
            assertEquals(1, decoder.calls.get())
            awaitUntil { decoder.audio!!.all { it == 0f } } // Candidate erased after recognition callback returns.
        } finally { detector.close() }
    }

    @Test fun assistantLockOrCallSuspensionClosesCaptureAndDiscardsUnfinishedSpeech() {
        val mic = Microphone(); val loads = AtomicInteger(); val allowed = AtomicBoolean(true)
        val detector = detector({ mic }, { loads.incrementAndGet(); Decoder() }, allowed)
        try {
            detector.start(); await(mic.started)
            repeat(8) { mic.frames += voice() }; awaitUntil { mic.reads.get() == 8 }
            allowed.set(false); detector.stop(); await(mic.closed)
            assertEquals(0, loads.get()); assertFalse(detector.running)
        } finally { detector.close() }
    }

    @Test fun cancellingAnInFlightCandidateCannotPublishLateHeyRipple() {
        val mic = Microphone(); val decoder = Decoder(block = true); val allowed = AtomicBoolean(true)
        val wakes = AtomicInteger()
        val detector = detector({ mic }, { decoder }, allowed, onWake = { wakes.incrementAndGet() })
        try {
            detector.start(); await(mic.started); candidate(mic); await(decoder.entered)
            allowed.set(false); detector.stop(); await(decoder.closed)
            assertTrue(decoder.cancels.get() >= 1); assertEquals(0, wakes.get())
            awaitUntil { decoder.audio!!.all { it == 0f } }
        } finally { decoder.resume.countDown(); detector.close() }
    }

    @Test fun decodeDeadlineRequestsNativeCancellationThenClosesWithoutActivation() {
        val mic = Microphone(); val decoder = Decoder(block = true); val allowed = AtomicBoolean(true)
        val wakes = AtomicInteger()
        val detector = detector({ mic }, { decoder }, allowed, onWake = { wakes.incrementAndGet() }, cancelMs = 50L)
        try {
            detector.start(); await(mic.started); candidate(mic)
            await(decoder.closed)
            allowed.set(false); detector.stop()
            assertTrue(decoder.cancels.get() >= 1); assertEquals(0, wakes.get())
        } finally { decoder.resume.countDown(); detector.close() }
    }

    @Test fun stoppingDuringModelPreparationPreventsInferenceWhenPreparationCompletes() {
        val mic = Microphone(); val decoder = Decoder(); val allowed = AtomicBoolean(true)
        val entered = CountDownLatch(1); val proceed = CountDownLatch(1); val wakes = AtomicInteger()
        val detector = detector({ mic }, {
            entered.countDown(); assertTrue(proceed.await(5, TimeUnit.SECONDS)); decoder
        }, allowed, onWake = { wakes.incrementAndGet() })
        try {
            detector.start(); await(mic.started); candidate(mic); await(entered)
            allowed.set(false); detector.stop(); proceed.countDown(); await(decoder.closed)
            assertEquals(0, decoder.calls.get()); assertEquals(0, wakes.get())
        } finally { proceed.countDown(); detector.close() }
    }

    @Test fun oldWakeAndStatusCannotCrossAPauseAndRestart() = queuedDelivery(failure = false, restart = true)
    @Test fun oldFailureCannotStopTheReplacementListener() = queuedDelivery(failure = true, restart = true)
    @Test fun currentWakeWaitsForDeliveryAndCannotLaunchTwice() = queuedDelivery(failure = false, restart = false)
    @Test fun currentFailureRetiresItsOwnRequestAfterCaptureEnds() = queuedDelivery(failure = true, restart = false)

    private fun queuedDelivery(failure: Boolean, restart: Boolean) {
        val first = Microphone()
        val second = Microphone()
        val opened = AtomicInteger()
        val events = mutableListOf<String>()
        val lane = Executors.newSingleThreadExecutor()
        val main = LinkedBlockingQueue<Runnable>()
        val clock = java.util.concurrent.atomic.AtomicLong(0)
        val detector = WakeWordDetector(
            { if (opened.incrementAndGet() == 1) first else second },
            { if (failure) error("synthetic failure") else Decoder() },
            { true }, { events += "status" }, { events += "wake" }, { events += "failure" },
            now = clock::get, lane = lane, delivery = java.util.concurrent.Executor { main.add(it) })
        try {
            candidate(first)
            detector.start()
            lane.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(first.closed.count == 0L)
            assertTrue("Service refresh must wait for the queued outcome", detector.running)
            val old = mutableListOf<Runnable>()
            main.drainTo(old)
            assertTrue(old.size >= 3)
            if (restart) {
                detector.stop()
                clock.set(3000)
                detector.start()
                await(second.started)
            } else detector.start() // periodic eligibility refresh before the worker result is delivered
            old.forEach { it.run() }
            old.last().run()
            if (restart) {
                assertTrue(events.isEmpty())
                assertTrue(detector.running)
                assertEquals(1L, second.closed.count)
            } else {
                assertEquals(1, opened.get())
                assertEquals(listOf("status", "status", if (failure) "failure" else "wake"), events)
                assertFalse(detector.running)
            }
        } finally { detector.close() }
    }

    @Test fun losingEligibilityBeforeDeliveryDropsTheRecognizedPhraseWithoutStartingAnAssistant() {
        val mic = Microphone()
        val allowed = AtomicBoolean(true)
        val main = LinkedBlockingQueue<Runnable>()
        val lane = Executors.newSingleThreadExecutor()
        val detector = WakeWordDetector({ mic }, { Decoder() }, allowed::get, { fail("stale status") },
            { fail("stale wake") }, { fail("stale failure") }, now = { 0L }, lane = lane,
            delivery = java.util.concurrent.Executor { main.add(it) })
        try {
            candidate(mic)
            detector.start()
            lane.submit {}.get(5, TimeUnit.SECONDS)
            allowed.set(false)
            assertTrue(main.isNotEmpty())
            while (main.isNotEmpty()) main.remove().run()
            assertFalse(detector.running)
        } finally { detector.close() }
    }

    @Test fun stoppingBudgetWaitReleasesTheLaneEvenWhenTheClockIsFrozen() {
        val mic = Microphone()
        val parked = CountDownLatch(1)
        val lane = Executors.newSingleThreadExecutor()
        val decoder = object : WakeWordDecoder {
            override fun transcribe(samples: FloatArray) = "not the wake phrase"
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val detector = WakeWordDetector({ mic }, { decoder }, { true },
            { if (it.contains("budget")) parked.countDown() }, { fail("unexpected wake") },
            { throw AssertionError("unexpected failure", it) }, now = { 0L }, lane = lane)
        try {
            candidate(mic)
            detector.start()
            await(parked)
            await(mic.closed)
            detector.stop()
            lane.submit {}.get(5, TimeUnit.SECONDS)
            assertFalse(detector.running)
        } finally { detector.close() }
    }

    private fun detector(microphone: () -> WakeWordMicrophone, decoder: () -> WakeWordDecoder,
        allowed: AtomicBoolean, onWake: () -> Unit = {}, cancelMs: Long = 5_000L) = WakeWordDetector(
        microphone, decoder, allowed::get, {}, onWake, { throw AssertionError("Unexpected wake failure", it) },
        now = { System.nanoTime() / 1_000_000L }, decodeCancelMs = cancelMs,
        lane = Executors.newSingleThreadExecutor(), deadlines = Executors.newSingleThreadScheduledExecutor())

    private fun candidate(mic: Microphone) {
        repeat(8) { mic.frames += voice() }; repeat(6) { mic.frames += ShortArray(800) }
    }
    private fun voice() = ShortArray(800) { (sin(2 * PI * 220 * it / 16_000) * 4_000).toInt().toShort() }
    private fun await(latch: CountDownLatch) = assertTrue("Wake worker missed checkpoint", latch.await(5, TimeUnit.SECONDS))
    private fun awaitUntil(test: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!test() && System.nanoTime() < until) Thread.sleep(5)
        assertTrue("Wake condition did not complete", test())
    }
    private class Microphone : WakeWordMicrophone {
        val frames = LinkedBlockingQueue<ShortArray>(); val reads = AtomicInteger()
        val started = CountDownLatch(1); val closed = CountDownLatch(1)
        override fun start() { started.countDown() }
        override fun read(frame: ShortArray): Int {
            val next = frames.poll() ?: return 0
            next.copyInto(frame); reads.incrementAndGet(); return next.size
        }
        override fun close() { closed.countDown() }
    }
    private class Decoder(private val block: Boolean = false) : WakeWordDecoder {
        val calls = AtomicInteger(); val cancels = AtomicInteger()
        val entered = CountDownLatch(1); val closed = CountDownLatch(1)
        val resume = CountDownLatch(if (block) 1 else 0)
        var audio: FloatArray? = null
        override fun transcribe(samples: FloatArray): String {
            calls.incrementAndGet(); audio = samples; entered.countDown()
            assertTrue(resume.await(5, TimeUnit.SECONDS))
            return "Hey Ripple!"
        }
        override fun cancel() { cancels.incrementAndGet(); resume.countDown() }
        override fun close() { closed.countDown() }
    }
}
