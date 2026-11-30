package com.plasticbuild.ripple

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Invocation-local microphone consent; pause never leaves a microphone running. */
internal class AssistantMicrophoneState {
    var enabled by mutableStateOf(false); private set
    var muted by mutableStateOf(true); private set
    var holding by mutableStateOf(false); private set
    val wantsInput get() = enabled && (!muted || holding)
    fun enable() { enabled = true; muted = false; holding = false }
    fun toggle() { enabled = true; muted = !muted; holding = false }
    fun hold(): Boolean {
        if (!muted || holding) return false
        enabled = true; holding = true
        return true
    }
    fun release(): Boolean = holding.also { holding = false }
    fun pause() { enabled = false; muted = true; holding = false }
}
