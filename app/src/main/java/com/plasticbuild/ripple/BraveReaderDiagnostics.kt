package com.plasticbuild.ripple

import android.content.Context

/** Closed structural checkpoints only. Never retain a prompt, DOM text, URL or website reason. */
internal class BraveReaderDiagnostics(private val context: Context, private val privateRequest: Boolean) {
    private val seen = mutableSetOf<DiagnosticEvent>()
    private var lastWait: DiagnosticEvent? = null
    private var finished = false
    private var firstCallback = false
    init { emitOnce(DiagnosticEvent.BRAVE_READ_START) }
    private fun emitOnce(event: DiagnosticEvent) {
        if (!privateRequest && seen.add(event)) DebugDiagnostics.record(context, event)
    }
    fun waitingForFirstCallback() {
        if (finished || firstCallback) return
        firstCallback = true
        waiting("callback")
    }
    fun waiting(phase: String?) {
        if (finished) return
        val event = when (phase) {
            "page" -> DiagnosticEvent.BRAVE_WAIT_PAGE
            "attachment" -> DiagnosticEvent.BRAVE_WAIT_ATTACHMENT
            "callback" -> DiagnosticEvent.BRAVE_WAIT_CALLBACK
            "round" -> DiagnosticEvent.BRAVE_WAIT_ROUND
            "question" -> DiagnosticEvent.BRAVE_WAIT_QUESTION
            "completion" -> DiagnosticEvent.BRAVE_WAIT_COMPLETION
            "answer" -> DiagnosticEvent.BRAVE_WAIT_ANSWER
            else -> return
        }
        lastWait = event
        emitOnce(event)
    }
    fun finished(event: DiagnosticEvent) {
        require(event in setOf(DiagnosticEvent.BRAVE_READ_COMPLETE, DiagnosticEvent.BRAVE_READ_REFUSED,
            DiagnosticEvent.BRAVE_READ_FORMAT))
        if (finished) return
        finished = true
        emitOnce(event)
    }
    fun timedOut() {
        if (finished) return
        finished = true
        // Repeat the final CLOSED wait code once: earlier page transitions must
        // not make the timeout appear to have happened in an outdated stage.
        if (!privateRequest) lastWait?.let { DebugDiagnostics.record(context, it) }
        emitOnce(DiagnosticEvent.BRAVE_READ_TIMEOUT)
    }
}
