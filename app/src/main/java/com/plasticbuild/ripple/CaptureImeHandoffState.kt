package com.plasticbuild.ripple

/** Window startup must not consume the keyboard's own settling budget. */
internal class CaptureImeHandoffDeadline(private var phaseStartedAt: Long) {
    private var hiding = false

    fun remainingMillis(now: Long): Long {
        val budget = if (hiding) HIDE_SETTLE_TIMEOUT_MS else WINDOW_START_TIMEOUT_MS
        return (budget - (now - phaseStartedAt).coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    /** Only the first live, focused hide may start the second bounded phase. */
    fun startHide(now: Long): Boolean {
        if (hiding || remainingMillis(now) == 0L) return false
        hiding = true
        phaseStartedAt = now
        return true
    }

    companion object {
        internal const val WINDOW_START_TIMEOUT_MS = 10_000L
        internal const val HIDE_SETTLE_TIMEOUT_MS = 5_000L
    }
}

/** Only a settled, hidden IME may uncover the interactive capture window. */
internal class CaptureImeHandoffState {
    internal enum class Outcome { READY, BLOCKED }

    private var focused = false
    private var imeVisible: Boolean? = null
    private var hideRequested = false
    private var hiddenDraws = 0
    private var finished = false
    private val animations = mutableSetOf<Any>()

    fun onFocus(hasFocus: Boolean) {
        if (finished) return
        focused = hasFocus
        if (!hasFocus) hiddenDraws = 0
    }

    fun onInsets(visible: Boolean) {
        if (finished) return
        imeVisible = visible
        if (visible) hiddenDraws = 0
    }

    /** Claim once, before asking Android to hide, because its callbacks may be synchronous. */
    fun requestHideIfReady(): Boolean {
        if (finished || hideRequested || !focused || imeVisible == null) return false
        hideRequested = true
        hiddenDraws = 0
        return true
    }

    fun onAnimationPrepared(animation: Any) {
        if (finished) return
        animations.add(animation)
        hiddenDraws = 0
    }

    fun onAnimationEnded(animation: Any) {
        if (finished) return
        if (animations.remove(animation)) hiddenDraws = 0
    }

    fun onDraw(visible: Boolean?): Outcome? {
        if (finished) return null
        if (visible == null) {
            imeVisible = null
            hiddenDraws = 0
            return null
        }
        onInsets(visible)
        if (!focused || !hideRequested || visible || animations.isNotEmpty()) {
            hiddenDraws = 0
            return null
        }
        // End-state insets can arrive before the animation ends. Two idle draw
        // observations also avoid removing the native cover in that same layout.
        if (++hiddenDraws < 2) return null
        finished = true
        return Outcome.READY
    }

    fun onTimeout(): Outcome? {
        if (finished) return null
        finished = true
        return Outcome.BLOCKED
    }

    fun close() {
        finished = true
        animations.clear()
    }
}
