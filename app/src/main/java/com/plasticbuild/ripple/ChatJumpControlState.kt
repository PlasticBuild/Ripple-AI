package com.plasticbuild.ripple

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Actual consumed upward scroll replaces New chat until the list really reaches its bottom. */
internal class ChatJumpControlState {
    var active by mutableStateOf(false); private set
    fun consumed(verticalPixels: Float, atBottom: Boolean) {
        // Positive consumption proves the user moved off bottom, even before
        // the lazy-list measure updates its canScrollForward snapshot.
        if (verticalPixels.isFinite() && verticalPixels > 0f) active = true
        else if (atBottom) reachedBottom()
    }
    fun reachedBottom() { active = false }
}
