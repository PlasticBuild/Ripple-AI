package com.plasticbuild.ripple

/** Suppress the speaker only while it plays, plus a bounded acoustic tail after it stops. */
internal class AssistantVoiceEcho {
    private data class Playback(val text: String, val startedAt: Long, var endedAt: Long = Long.MAX_VALUE)
    private val playbacks = ArrayDeque<Playback>()
    private var currentPlayback: Playback? = null
    private var heardWindow: Pair<Long, Long>? = null
    private var reply = ""
    private var speaking = false
    private var until = 0L

    fun observe(activeReply: String?, now: Long): String {
        if (!activeReply.isNullOrBlank()) {
            if (!speaking || reply != activeReply) {
                currentPlayback?.endedAt = now + CAPTURE_TAIL_MS
                currentPlayback = Playback(activeReply, now).also {
                    playbacks.addLast(it)
                    while (playbacks.size > 8) playbacks.removeFirst()
                }
            }
            reply = activeReply; speaking = true
            return reply
        }
        if (speaking) {
            speaking = false
            until = now + TAIL_MS
            currentPlayback?.endedAt = now + CAPTURE_TAIL_MS
            currentPlayback = null
        }
        if (now < until) return reply
        reply = ""; until = 0L
        return ""
    }

    /** A retained transcript belongs to this capture, never indefinitely to the last AI reply. */
    fun beginUtterance(now: Long) {
        playbacks.clear(); heardWindow = null
        currentPlayback = currentPlayback?.copy(startedAt = now)?.also(playbacks::addLast)
    }

    fun heardBetween(startedAt: Long, endedAt: Long) {
        heardWindow = if (startedAt >= 0L && endedAt >= startedAt) startedAt to endedAt else null
    }

    fun isCapturedEcho(transcript: String): Boolean {
        val window = heardWindow ?: return false
        // Acknowledgments and interruption commands must remain conversational. Without speaker
        // diarization, a lone "yes", "no" or "stop" cannot safely be rejected as speaker playback.
        if (Regex("[\\p{L}\\p{N}]+").findAll(transcript).take(3).count() < 3) return false
        return playbacks.any { playback ->
            window.first >= playback.startedAt - CAPTURE_SLOP_MS && window.second <= playback.endedAt &&
                AssistantVoicePolicy.isEcho(transcript, playback.text)
        }
    }

    fun clear() {
        reply = ""; speaking = false; until = 0L
        playbacks.clear(); currentPlayback = null; heardWindow = null
    }
    companion object {
        internal const val TAIL_MS = 1_500L
        private const val CAPTURE_TAIL_MS = 200L
        private const val CAPTURE_SLOP_MS = 100L
    }
}
