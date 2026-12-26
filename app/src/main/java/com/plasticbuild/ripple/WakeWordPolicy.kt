package com.plasticbuild.ripple

import java.util.Locale
import kotlin.math.max
import kotlin.math.sqrt

/** Cheap microphone gating only. Speech recognition is never run on silence. */
internal object WakeWordPolicy {
    const val SAMPLE_RATE = 16_000
    const val FRAME_SAMPLES = 800
    const val DECODE_CANCEL_MS = 5_000L

    fun matches(text: String): Boolean {
        val words = text.lowercase(Locale.ROOT).replace(Regex("[^a-z\\s]"), " ")
            .trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        // Deliberately no fuzzy matching: ordinary 'ripple' and similar sounds must not wake it.
        return words.size in 2..12 && words[0] == "hey" && words[1] == "ripple"
    }

    // Broadcasts and callbacks drive transitions. The timeout is a non-waking safety check.
    fun recheckMillis(pause: WakeWordPause?, observersReady: Boolean, pendingUnlock: Boolean): Long = when {
        pendingUnlock -> 1_000L
        !observersReady -> if (pause == null) 1_000L else 2_000L
        pause == null -> 5_000L
        pause == WakeWordPause.LOW_MEMORY || pause == WakeWordPause.NOT_DEFAULT ||
            pause == WakeWordPause.PERMISSION -> 2_000L
        else -> 30_000L
    }

    fun suspension(input: WakeWordEnvironment): WakeWordPause? = when {
        !input.enabled -> WakeWordPause.DISABLED
        !input.microphoneAllowed -> WakeWordPause.PERMISSION
        (!input.interactive || input.locked) && !(input.backgroundEnabled && input.defaultAssistant) -> WakeWordPause.LOCKED
        input.inCall -> WakeWordPause.CALL
        input.assistantVisible -> WakeWordPause.ASSISTANT
        input.powerSave -> WakeWordPause.POWER_SAVE
        input.lowMemory -> WakeWordPause.LOW_MEMORY
        input.interactive && !input.locked && input.appVisible && !input.foregroundEnabled -> WakeWordPause.APP_OPEN
        !input.appVisible && !input.backgroundEnabled -> WakeWordPause.APP_CLOSED
        !input.appVisible && !input.defaultAssistant -> WakeWordPause.NOT_DEFAULT
        else -> null
    }
}

internal data class WakeWordEnvironment(
    val enabled: Boolean, val microphoneAllowed: Boolean, val interactive: Boolean,
    val locked: Boolean, val inCall: Boolean, val assistantVisible: Boolean,
    val appVisible: Boolean, val backgroundEnabled: Boolean, val defaultAssistant: Boolean,
    val powerSave: Boolean = false, val lowMemory: Boolean = false,
    val foregroundEnabled: Boolean = true,
)

internal enum class WakeWordPause(val message: String) {
    DISABLED("Hey Ripple is off"), PERMISSION("Microphone permission is required"),
    LOCKED("Enable background Hey Ripple and set Ripple as default assistant to listen while locked"), CALL("Paused during a call"),
    ASSISTANT("Paused while the assistant is listening or responding"), POWER_SAVE("Paused in battery saver"),
    LOW_MEMORY("Paused while device memory is low"), APP_CLOSED("Paused while Ripple is closed"),
    APP_OPEN("Paused while Ripple is open"),
    NOT_DEFAULT("Set Ripple as the default assistant to listen while it is closed"),
}

/** A detected wake may await authentication briefly; no transcript/files survive. */
internal class LockedWakeRequest {
    private var expiresAt = 0L
    private var readyAt = 0L
    fun arm(now: Long) { expiresAt = now + 30_000L; readyAt = 0L }
    fun deferUntil(now: Long) { if (pending(now)) readyAt = now + 180L }
    fun pending(now: Long): Boolean {
        if (expiresAt == 0L || now >= expiresAt) { clear(); return false }
        return true
    }
    fun claim(now: Long, state: WakeWordEnvironment, started: Boolean): Boolean {
        if (!pending(now)) return false
        // The authentication cue itself may temporarily count as the foreground app.
        // A new call, Stop, mic loss or another assistant owner cancels the old wake.
        val pause = WakeWordPolicy.suspension(state)
        val permitted = started && state.backgroundEnabled && state.defaultAssistant &&
            (pause == null || pause == WakeWordPause.APP_OPEN)
        return claim(now, !state.locked && state.interactive, permitted)
    }
    fun claim(now: Long, unlocked: Boolean, permitted: Boolean): Boolean {
        if (!pending(now)) return false
        if (!permitted) { clear(); return false }
        if (!unlocked || now < readyAt) return false
        clear(); return true
    }
    fun clear() { expiresAt = 0L; readyAt = 0L }
}

/** Replenishing decode budget: fast rejected sounds do not consume a fixed
 * three-attempt minute. Still bounds work to ten seconds per minute over time.
 */
internal class WakeWordBudget {
    private var creditMs = 10_000.0
    private var updatedAt = Long.MIN_VALUE
    private var lastStarted = Long.MIN_VALUE
    private var reservedAt: Long? = null

    @Synchronized fun canStart(now: Long): Boolean {
        replenish(now)
        return reservedAt == null && creditMs >= 1_000.0 &&
            (lastStarted == Long.MIN_VALUE || now - lastStarted >= 1_500L)
    }

    @Synchronized fun started(now: Long): Boolean {
        if (!canStart(now)) return false
        lastStarted = now
        reservedAt = now
        creditMs -= 1_000.0
        return true
    }

    @Synchronized fun finished(started: Long, ended: Long) {
        if (reservedAt != started) return
        replenish(ended)
        creditMs -= max(1_000L, ended - started) - 1_000L
        reservedAt = null
    }

    @Synchronized fun retryAt(now: Long): Long {
        replenish(now)
        val spacing = if (lastStarted == Long.MIN_VALUE) now else lastStarted + 1_500L
        val refill = now + kotlin.math.ceil((1_000.0 - creditMs).coerceAtLeast(0.0) * 6.0).toLong()
        return max(now, max(spacing, refill))
    }

    private fun replenish(now: Long) {
        if (updatedAt != Long.MIN_VALUE) creditMs = minOf(10_000.0, creditMs + max(0L, now - updatedAt) / 6.0)
        updatedAt = max(if (updatedAt == Long.MIN_VALUE) now else updatedAt, now)
    }
}

/** Fixed-size in-memory pre-roll/candidate; no recordings or decoded text are persisted. */
internal class WakeWordCandidateGate {
    private val preRoll = FloatArray(WakeWordPolicy.SAMPLE_RATE / 5)
    private val candidate = FloatArray(WakeWordPolicy.SAMPLE_RATE * 4)
    private var prePosition = 0
    private var preCount = 0
    private var count = 0
    private var voiced = 0
    private var attack = 0
    private var quiet = 0
    private var noise = .0015f
    private var recording = false
    private var suppressSamples = 0

    fun accept(samples: ShortArray, length: Int): FloatArray? {
        if (length <= 0) return null
        require(length <= samples.size)
        var mean = 0.0
        for (i in 0 until length) mean += samples[i].toDouble() / 32768.0
        mean /= length
        var squares = 0.0
        var peak = 0.0
        var crossings = 0
        var previous = samples[0].toDouble() / 32768.0 - mean
        for (i in 0 until length) {
            val value = samples[i].toDouble() / 32768.0 - mean
            squares += value * value
            peak = max(peak, kotlin.math.abs(value))
            if ((value >= 0) != (previous >= 0)) crossings++
            previous = value
        }
        val rms = sqrt(squares / length).toFloat()
        val crossingRate = crossings.toFloat() / length
        val speech = rms >= max(.003f, noise * 2.8f) && crossingRate in .018f.. .42f &&
            peak <= rms * 10.0 // Sharp isolated keyboard/impact spikes are not voiced frames.
        if (!recording && !speech) noise = noise * .995f + minOf(rms, .015f) * .005f
        if (suppressSamples > 0) {
            suppressSamples -= length
            remember(samples, length)
            return null
        }
        if (!recording) {
            if (speech) attack += length else attack = 0
            if (attack >= WakeWordPolicy.SAMPLE_RATE / 5) {
                recording = true
                count = 0
                val start = (prePosition - preCount + preRoll.size) % preRoll.size
                for (i in 0 until preCount) candidate[count++] = preRoll[(start + i) % preRoll.size]
                voiced = attack - length
                quiet = 0
            } else {
                remember(samples, length)
                return null
            }
        }
        if (count + length > candidate.size) {
            resetCandidate()
            suppressSamples = WakeWordPolicy.SAMPLE_RATE
            return null // Continuous noise/long conversations do not cause repeated decoding.
        }
        for (i in 0 until length) candidate[count++] = samples[i].toFloat() / 32768f
        if (speech) { voiced += length; quiet = 0 } else quiet += length
        if (quiet < WakeWordPolicy.SAMPLE_RATE * 3 / 10) return null
        val result = if (voiced >= WakeWordPolicy.SAMPLE_RATE * 7 / 20)
            candidate.copyOf(count) else null // Short keyboard clicks and noise bursts are discarded.
        resetCandidate()
        return result
    }

    fun clear() {
        preRoll.fill(0f)
        prePosition = 0
        preCount = 0
        suppressSamples = 0
        noise = .0015f
        resetCandidate()
    }

    private fun remember(samples: ShortArray, length: Int) {
        for (i in 0 until length) {
            preRoll[prePosition] = samples[i].toFloat() / 32768f
            prePosition = (prePosition + 1) % preRoll.size
        }
        preCount = minOf(preRoll.size, preCount + length)
    }

    private fun resetCandidate() {
        candidate.fill(0f, 0, count)
        count = 0
        voiced = 0
        attack = 0
        quiet = 0
        recording = false
        preRoll.fill(0f)
        prePosition = 0
        preCount = 0
    }
}
