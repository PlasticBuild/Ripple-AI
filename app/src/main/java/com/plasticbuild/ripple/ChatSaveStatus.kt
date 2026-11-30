package com.plasticbuild.ripple

import androidx.compose.runtime.mutableStateMapOf

/** Save jobs can finish out of order, and one chat must never clear another's warning. */
internal class ChatSaveStatus {
    private data class Outcome(val version: Long, val error: String?)
    private val outcomes = mutableStateMapOf<String, Outcome>()
    fun error(id: String?) = id?.let { outcomes[it]?.error }
    fun complete(id: String, version: Long, error: String? = null) {
        if (version >= (outcomes[id]?.version ?: Long.MIN_VALUE)) outcomes[id] = Outcome(version, error)
    }
    fun remove(id: String) { outcomes.remove(id) }
    fun clear() { outcomes.clear() }
}
