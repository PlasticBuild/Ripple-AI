package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

internal data class AssistantCapture(val requestId: String, val screenshot: Bitmap? = null, val received: Boolean = false)

/** One active system-assistant invocation; late screenshots cannot attach to its replacement. */
internal object AssistantLaunchCapture {
    private val current = MutableStateFlow(AssistantCapture(""))
    val state: StateFlow<AssistantCapture> = current

    fun begin(): String = UUID.randomUUID().toString().also { current.value = AssistantCapture(it) }
    fun accepts(id: String?) = !id.isNullOrBlank() && current.value.requestId == id

    fun deliver(context: Context, id: String, screenshot: Bitmap?): Boolean {
        val existing = current.value
        if (existing.requestId != id || existing.received) return false
        val valid = screenshot?.takeUnless { it.isRecycled }?.takeIf { it.width.toLong() * it.height <= 40_000_000L }
        // Framework captures may use GPU-only storage; OCR and attachment normalization draw
        // on a software Canvas and cannot safely consume a hardware-backed bitmap.
        val usable = try {
            if (valid?.config == Bitmap.Config.HARDWARE) valid.copy(Bitmap.Config.ARGB_8888, false) else valid
        } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
        current.value = existing.copy(screenshot = usable, received = true)
        // Privacy is chosen after launch. Keep the framework capture in memory;
        // recording it here would persist a screen before a Ghost owner exists.
        return true
    }

    fun completeWithoutScreenshot(id: String) {
        if (accepts(id) && !current.value.received) current.value = current.value.copy(received = true)
    }

    fun close(id: String) { if (accepts(id)) current.value = AssistantCapture("") }
}
