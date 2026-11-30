package com.plasticbuild.ripple

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Only app-authored, high-level state belongs here; model output never enters it. */
internal object ChatProgress {
    suspend fun <T> online(provider: ProviderRecord, status: (String?) -> Unit, send: suspend () -> T): T {
        require(provider.kind != ProviderKind.LOCAL)
        status("Checking online through ${provider.title}…")
        return try { send() } finally { status(null) }
    }
    suspend fun <T> local(finalAnswer: Boolean, status: (String?) -> Unit, generate: suspend () -> T): T {
        status(if (finalAnswer) "Preparing your answer…" else "Thinking locally…")
        return try { generate() } finally { status(null) }
    }
}

/** Transient UI state, owned by a single turn and never included in saved messages. */
internal class ConversationProgress {
    var message by mutableStateOf<String?>(null); private set
    var activity by mutableStateOf<List<String>>(emptyList()); private set
    private var turn = 0L
    private var active = false
    fun start(value: Long) { turn = value; active = true; message = null; activity = emptyList() }
    fun update(value: Long, status: String?) {
        if (!active || turn != value) return
        message = status
        // This is an observational list of app-authored stages, not a full trace.
        // A cleared current subtitle does not erase earlier stages in the turn.
        val stage = status?.trim()?.take(MAX_STATUS_LENGTH)?.takeIf(String::isNotEmpty) ?: return
        if (activity.lastOrNull() != stage) activity = (activity + stage).takeLast(MAX_ACTIVITIES)
    }
    fun finish(value: Long) { if (turn == value) clear() }
    fun clear() { active = false; message = null; activity = emptyList() }

    companion object {
        const val MAX_ACTIVITIES = 12
        const val MAX_STATUS_LENGTH = 180
    }
}
