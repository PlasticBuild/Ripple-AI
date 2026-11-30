package com.plasticbuild.ripple

/** Monotonic, invocation-owned silence deadline. Voice activity extends it; a transcript does not. */
internal class AssistantSilenceTimeout {
    private var lastActivity: Long? = null
    fun start(nowMillis: Long) { lastActivity = nowMillis }
    fun heard(nowMillis: Long) { lastActivity?.let { lastActivity = maxOf(it, nowMillis) } }
    fun remaining(nowMillis: Long): Long? = lastActivity?.let {
        (SILENCE_MILLIS - (nowMillis - it).coerceAtLeast(0L)).coerceAtLeast(0L)
    }
    fun cancel() { lastActivity = null }
    companion object { const val SILENCE_MILLIS = 3_000L }
}
