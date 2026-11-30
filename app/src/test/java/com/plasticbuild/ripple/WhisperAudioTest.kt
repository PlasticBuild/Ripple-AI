package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class WhisperAudioTest {
    private fun voice(amplitude: Int = 2500) = ShortArray(WhisperUtterance.FRAME_SAMPLES) {
        (sin(2 * PI * 220 * it / WhisperUtterance.SAMPLE_RATE) * amplitude).toInt().toShort()
    }
    private val quiet = ShortArray(WhisperUtterance.FRAME_SAMPLES)

    @Test fun signedPcmConversionPreservesWhispersExpectedScale() {
        assertEquals(-1f, WhisperPcm.sample(Short.MIN_VALUE), 0f)
        assertEquals(32767f / 32768f, WhisperPcm.sample(Short.MAX_VALUE), 0f)
        assertEquals(0f, WhisperPcm.sample(0), 0f)
    }

    @Test fun constantDcOffsetAndSilenceCannotStartAnUtterance() {
        val utterance = WhisperUtterance()
        repeat(60) { assertFalse(utterance.accept(ShortArray(800) { 3200 }).endpoint) }
        assertFalse(utterance.hasSpeech); assertNull(utterance.snapshot())
        assertEquals(0f, WhisperPcm.rms(ShortArray(800) { 3200 }, 800), .00001f)
    }

    @Test fun roomNoiseAndOneClickAreRejectedWithoutRunningRecognition() {
        val utterance = WhisperUtterance()
        repeat(20) { utterance.accept(voice(amplitude = 100)) }
        utterance.accept(voice(amplitude = 12_000))
        repeat(40) { utterance.accept(quiet) }
        assertFalse(utterance.hasSpeech); assertNull(utterance.snapshot())
    }

    @Test fun quietVoicedSpeechIsRecognizedByEndpointAndGivenBoundedInputGain() {
        val utterance = WhisperUtterance()
        repeat(12) { utterance.accept(quiet) }
        repeat(12) { utterance.accept(voice(amplitude = 150)) }
        assertTrue(utterance.hasSpeech)
        val samples = utterance.snapshot()!!
        assertTrue(samples.any { it > .02f })
        assertTrue(samples.maxOf { kotlin.math.abs(it) } <= 8f * 150f / 32768f + .00001f)
    }

    @Test fun broadbandNoiseAboveQuietSpeechFloorDoesNotBecomeARequest() {
        val utterance = WhisperUtterance()
        val random = java.util.Random(7L)
        repeat(80) {
            val noise = ShortArray(800) { (random.nextInt(801) - 400).toShort() }
            assertFalse(utterance.accept(noise).endpoint)
        }
        assertFalse(utterance.hasSpeech); assertNull(utterance.snapshot())
    }

    @Test fun repeatedKeyboardImpulsesCannotBecomeAHallucinatedUtterance() {
        val utterance = WhisperUtterance()
        repeat(80) { frame ->
            val click = ShortArray(800)
            click[(frame * 71) % 800] = 12_000
            click[((frame * 71) + 1) % 800] = -9_000
            assertFalse(utterance.accept(click).voiced)
        }
        assertFalse(utterance.hasSpeech); assertNull(utterance.snapshot())
    }

    @Test fun resonantTypingTapsDoNotMaskQuietSpeechThatFollows() {
        val utterance = WhisperUtterance()
        val tap = ShortArray(800) { index ->
            (sin(2 * PI * 1100 * index / WhisperUtterance.SAMPLE_RATE) *
                kotlin.math.exp(-index / 100.0) * 8000).toInt().toShort()
        }
        repeat(35) { assertFalse(utterance.accept(tap).voiced) }
        assertFalse(utterance.hasSpeech)
        repeat(12) { utterance.accept(voice(amplitude = 150)) }
        assertTrue(utterance.hasSpeech); assertNotNull(utterance.snapshot())
    }

    @Test fun shortAcknowledgmentGetsDecodedWhileOneMicrophoneClickDoesNot() {
        val acknowledgment = WhisperUtterance()
        repeat(3) { acknowledgment.accept(voice(amplitude = 150)) }
        assertNotNull(acknowledgment.snapshot())
        val click = WhisperUtterance()
        click.accept(voice(amplitude = 12_000))
        repeat(40) { click.accept(quiet) }
        assertNull(click.snapshot())
    }

    @Test fun gainDoesNotClipNormalSpeechOrAmplifySilence() {
        val silence = FloatArray(800)
        WhisperPcm.boostQuietSpeech(silence); assertTrue(silence.all { it == 0f })
        val normal = floatArrayOf(.7f, -.7f, .2f, -.2f)
        val copy = normal.copyOf()
        WhisperPcm.boostQuietSpeech(normal)
        assertArrayEquals(copy, normal, 0f)
    }

    @Test fun voicedSpeechWaitsForFullQuietWindowBeforeSending() {
        val utterance = WhisperUtterance(quietMillis = 1500)
        repeat(12) { assertFalse(utterance.accept(voice()).endpoint) }
        assertTrue(utterance.hasSpeech)
        repeat(29) { assertFalse(utterance.accept(quiet).endpoint) }
        assertTrue(utterance.accept(quiet).endpoint)
        assertNotNull(utterance.snapshot())
    }

    @Test fun resumedSpeechRestartsTheQuietDeadlineAndKeepsTheWholeRequest() {
        val utterance = WhisperUtterance(quietMillis = 1500)
        repeat(12) { utterance.accept(voice()) }
        repeat(20) { assertFalse(utterance.accept(quiet).endpoint) }
        repeat(10) { assertFalse(utterance.accept(voice()).endpoint) }
        repeat(29) { assertFalse(utterance.accept(quiet).endpoint) }
        assertTrue(utterance.accept(quiet).endpoint)
        assertTrue(utterance.snapshot()!!.size > WhisperUtterance.SAMPLE_RATE)
    }

    @Test fun capturedSpeechKeepsPrerollAndOnlyAShortTrailingSilenceMargin() {
        val utterance = WhisperUtterance()
        repeat(20) { utterance.accept(quiet) }
        repeat(10) { utterance.accept(voice()) }
        repeat(35) { utterance.accept(quiet) }
        val samples = utterance.snapshot()!!
        assertTrue(samples.take(3200).all { it == 0f })
        assertTrue(samples.any { it > .05f })
        assertTrue(samples.size < WhisperUtterance.SAMPLE_RATE * 2)
        assertTrue(samples.takeLast(WhisperUtterance.SAMPLE_RATE / 4).all { it == 0f })
    }

    @Test fun microphoneDataCannotGrowPastThirtySecondsOfSpeech() {
        val utterance = WhisperUtterance()
        repeat(850) { utterance.accept(voice()) }
        assertTrue(utterance.atLimit)
        assertEquals(WhisperUtterance.MAX_SAMPLES, utterance.utteranceSamples)
        assertEquals(WhisperUtterance.MAX_SAMPLES, utterance.snapshot()!!.size)
    }

    @Test fun foregroundTurnAlsoHasASixtySecondWallOfSamplesLimit() {
        val utterance = WhisperUtterance()
        repeat(1200) { utterance.accept(quiet) }
        assertTrue(utterance.atLimit); assertNull(utterance.snapshot())
    }

    @Test fun copiesDoNotChangeWhenFurtherMicrophoneSamplesArriveOrBufferIsCleared() {
        val utterance = WhisperUtterance()
        repeat(12) { utterance.accept(voice()) }
        val first = utterance.snapshot()!!
        val copy = first.copyOf()
        repeat(20) { utterance.accept(quiet) }; utterance.clear()
        assertArrayEquals(copy, first, 0f)
    }

    @Test fun invalidEnergyCannotPoisonTheAnimatedMicrophone() {
        assertEquals(0f, WhisperPcm.level(Float.NaN), 0f)
        assertEquals(0f, WhisperPcm.level(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, WhisperPcm.level(-8f), 0f)
        assertEquals(1f, WhisperPcm.level(8f), 0f)
        assertTrue(WhisperPcm.level(WhisperPcm.rms(voice(), 800)) > .1f)
    }

    @Test fun cleaningKeepsTurkishAndChineseButDropsSpecialTokensAndEmptyNoise() {
        assertEquals("Merhaba dünya 中文", WhisperTranscript.clean(" [BLANK_AUDIO]  Merhaba dünya\n 中文 <|endoftext|>"))
        assertEquals("", WhisperTranscript.clean("[MUSIC] … --"))
        assertEquals("Can you help?", WhisperTranscript.clean(" Can\n you help? "))
    }
}
