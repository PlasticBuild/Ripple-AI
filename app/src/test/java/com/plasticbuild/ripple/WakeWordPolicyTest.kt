package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class WakeWordPolicyTest {
    private fun environment() = WakeWordEnvironment(enabled = true, microphoneAllowed = true,
        interactive = true, locked = false, inCall = false, assistantVisible = false,
        appVisible = true, backgroundEnabled = false, defaultAssistant = false)

    @Test fun listenerBackedChecksBackOffOnlyForStableStates() {
        assertEquals(5_000L, WakeWordPolicy.recheckMillis(null, true, false))
        for (pause in listOf(WakeWordPause.LOCKED, WakeWordPause.CALL, WakeWordPause.ASSISTANT,
            WakeWordPause.APP_OPEN, WakeWordPause.APP_CLOSED, WakeWordPause.POWER_SAVE)) {
            assertEquals(30_000L, WakeWordPolicy.recheckMillis(pause, true, false))
        }
        for (pause in listOf(WakeWordPause.PERMISSION, WakeWordPause.NOT_DEFAULT, WakeWordPause.LOW_MEMORY)) {
            assertEquals(2_000L, WakeWordPolicy.recheckMillis(pause, true, false))
        }
    }

    @Test fun legacyDevicesAndUnlockRequestsKeepFastRechecks() {
        assertEquals(1_000L, WakeWordPolicy.recheckMillis(null, false, false))
        assertEquals(2_000L, WakeWordPolicy.recheckMillis(WakeWordPause.CALL, false, false))
        assertEquals(1_000L, WakeWordPolicy.recheckMillis(WakeWordPause.LOCKED, true, true))
        assertEquals(1_000L, WakeWordPolicy.recheckMillis(null, true, true))
    }

    @Test fun exactWakePhraseAllowsPunctuationButNotSimilarWordsOrQuotedConversation() {
        listOf("Hey Ripple", "HEY, RIPPLE!", "hey ripple what is the time").forEach { assertTrue(it, WakeWordPolicy.matches(it)) }
        listOf("", "hey", "ripple", "hey ripples", "they ripple", "say hey ripple", "hey ri pp le", "heyripple").forEach {
            assertFalse(it, WakeWordPolicy.matches(it))
        }
    }

    @Test fun foregroundAndBackgroundAreIndependentAndBackgroundRequiresDefaultAssistant() {
        assertNull(WakeWordPolicy.suspension(environment()))
        assertEquals(WakeWordPause.APP_CLOSED, WakeWordPolicy.suspension(environment().copy(appVisible = false)))
        assertEquals(WakeWordPause.APP_OPEN, WakeWordPolicy.suspension(environment().copy(foregroundEnabled = false, backgroundEnabled = true)))
        assertEquals(WakeWordPause.NOT_DEFAULT, WakeWordPolicy.suspension(environment().copy(appVisible = false, backgroundEnabled = true)))
        assertNull(WakeWordPolicy.suspension(environment().copy(appVisible = false, backgroundEnabled = true, defaultAssistant = true)))
    }

    @Test fun lockedCallsAssistantAndResourcePressureSuspendBeforeAnyRecognition() {
        val input = environment()
        assertEquals(WakeWordPause.DISABLED, WakeWordPolicy.suspension(input.copy(enabled = false)))
        assertEquals(WakeWordPause.PERMISSION, WakeWordPolicy.suspension(input.copy(microphoneAllowed = false)))
        assertEquals(WakeWordPause.LOCKED, WakeWordPolicy.suspension(input.copy(interactive = false)))
        assertEquals(WakeWordPause.LOCKED, WakeWordPolicy.suspension(input.copy(locked = true)))
        assertEquals(WakeWordPause.CALL, WakeWordPolicy.suspension(input.copy(inCall = true)))
        assertEquals(WakeWordPause.ASSISTANT, WakeWordPolicy.suspension(input.copy(assistantVisible = true)))
        assertEquals(WakeWordPause.POWER_SAVE, WakeWordPolicy.suspension(input.copy(powerSave = true)))
        assertEquals(WakeWordPause.LOW_MEMORY, WakeWordPolicy.suspension(input.copy(lowMemory = true)))
    }

    @Test fun shortRejectsDoNotBlockAFourthWakeButDecodingRemainsRateLimited() {
        val checks = WakeWordBudget()
        for (start in listOf(0L, 3_100L, 6_200L, 9_300L)) {
            assertTrue(checks.started(start)); checks.finished(start, start + 50L)
        }
        assertFalse(checks.canStart(9_350L))
        assertTrue(checks.canStart(10_800L))
        val duration = WakeWordBudget()
        assertTrue(duration.started(0)); duration.finished(0, 5_000)
        assertTrue(duration.started(5_100)); duration.finished(5_100, 10_100)
        assertTrue(duration.started(10_200)); duration.finished(10_200, 15_200)
        assertFalse(duration.canStart(15_300))
        val retry = duration.retryAt(15_300)
        assertTrue(retry > 15_300); assertFalse(duration.canStart(retry - 1))
        assertTrue(duration.canStart(retry))
    }

    @Test fun lockScreenBackgroundNeedsOptInAndDefaultAssistantWithoutBypassingCalls() {
        val input = environment().copy(interactive = false, locked = true, backgroundEnabled = true,
            defaultAssistant = true, foregroundEnabled = false)
        assertNull(WakeWordPolicy.suspension(input))
        assertEquals(WakeWordPause.LOCKED, WakeWordPolicy.suspension(input.copy(backgroundEnabled = false)))
        assertEquals(WakeWordPause.LOCKED, WakeWordPolicy.suspension(input.copy(defaultAssistant = false)))
        assertEquals(WakeWordPause.CALL, WakeWordPolicy.suspension(input.copy(inCall = true)))
        assertEquals(WakeWordPause.ASSISTANT, WakeWordPolicy.suspension(input.copy(assistantVisible = true)))
    }

    @Test fun lockedWakeRequiresAuthenticationAndExpiresWithoutKeepingPrivateData() {
        val request = LockedWakeRequest()
        request.arm(100)
        assertFalse(request.claim(200, unlocked = false, permitted = true))
        assertTrue(request.claim(300, unlocked = true, permitted = true))
        assertFalse(request.claim(301, unlocked = true, permitted = true))
        request.arm(400)
        assertFalse(request.claim(500, unlocked = true, permitted = false))
        assertFalse(request.pending(600))
        request.arm(700)
        assertFalse(request.claim(30_700, unlocked = true, permitted = true))
        request.arm(40_000); request.clear(); assertFalse(request.pending(40_001))
    }
    @Test fun lockedWakeCannotOutliveACallPermissionLossOrStop() {
        val eligible = environment().copy(backgroundEnabled = true, defaultAssistant = true, foregroundEnabled = false)
        val request = LockedWakeRequest()
        for (invalid in listOf(eligible.copy(inCall = true), eligible.copy(assistantVisible = true),
            eligible.copy(enabled = false), eligible.copy(microphoneAllowed = false), eligible.copy(powerSave = true),
            eligible.copy(defaultAssistant = false), eligible.copy(backgroundEnabled = false), eligible.copy(lowMemory = true))) {
            request.arm(0)
            assertFalse(request.claim(100, invalid, true))
            assertFalse(request.claim(200, eligible, true))
        }
        request.arm(300)
        assertFalse(request.claim(400, eligible, false))
        assertFalse(request.pending(500))
    }

    @Test fun lockedWakeStillHonorsScreenStateAndExplicitUnlockCueDelay() {
        val eligible = environment().copy(backgroundEnabled = true, defaultAssistant = true, foregroundEnabled = false)
        val request = LockedWakeRequest()
        request.arm(100)
        assertFalse(request.claim(101, eligible.copy(interactive = false), true))
        assertFalse(request.claim(102, eligible.copy(locked = true), true))
        request.deferUntil(110)
        assertFalse(request.claim(289, eligible, true))
        assertTrue(request.claim(290, eligible, true))
        assertFalse(request.claim(291, eligible, true))
    }

    @Test fun privateCaptureWaitsForTheUnlockCueToLeave() {
        val request = LockedWakeRequest()
        request.arm(100)
        request.deferUntil(200)
        assertFalse(request.claim(201, unlocked = true, permitted = true))
        assertFalse(request.claim(379, unlocked = true, permitted = true))
        assertTrue(request.claim(380, unlocked = true, permitted = true))
        assertFalse(request.claim(381, unlocked = true, permitted = true))
    }

    @Test fun silenceKeyboardClicksAndBriefNoiseNeverProduceASpeechCandidate() {
        val gate = WakeWordCandidateGate()
        repeat(600) { assertNull(gate.accept(ShortArray(800), 800)) }
        repeat(70) { index ->
            val click = ShortArray(800).apply { this[(index * 71) % 800] = 12_000; this[(index * 71 + 1) % 800] = -9_000 }
            assertNull(gate.accept(click, click.size))
        }
        repeat(3) { assertNull(gate.accept(voice(), 800)) }
        repeat(10) { assertNull(gate.accept(ShortArray(800), 800)) }
    }

    @Test fun shortVoicedCandidateIncludesPreRollAndEndsOnlyAfterQuiet() {
        val gate = WakeWordCandidateGate()
        repeat(8) { assertNull(gate.accept(voice(), 800)) }
        repeat(5) { assertNull(gate.accept(ShortArray(800), 800)) }
        val audio = gate.accept(ShortArray(800), 800)
        assertNotNull(audio); assertEquals(11_200, audio!!.size)
        assertTrue(audio.take(6_400).any { it != 0f })
        repeat(20) { assertNull(gate.accept(ShortArray(800), 800)) }
    }

    @Test fun longUnbrokenNoiseIsDiscardedWithoutGrowingTheCandidateBuffer() {
        val gate = WakeWordCandidateGate()
        repeat(180) { assertNull(gate.accept(voice(), 800)) }
        gate.clear()
        repeat(20) { assertNull(gate.accept(ShortArray(800), 800)) }
    }

    private fun voice() = ShortArray(800) { (sin(2 * PI * 220 * it / 16_000) * 4_000).toInt().toShort() }
}
