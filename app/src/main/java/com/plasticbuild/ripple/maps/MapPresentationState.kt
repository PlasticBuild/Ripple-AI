/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

/** Main-thread intent, independent of the native camera's possibly intermediate saved position. */
internal class MapCameraIntent {
    var pending = false
        private set
    private var generation = 0L
    private var running: Long? = null

    fun restore(needsCenter: Boolean) {
        generation++
        running = null
        pending = needsCenter
    }
    fun request() = restore(true)
    fun userOverride() = restore(false)
    /** A tap before native camera creation cannot consume the selected-place intent. */
    fun <T : Any> userOverride(owner: T?, action: (T) -> Unit) {
        val ready = owner ?: return
        userOverride() // Must precede native animation, which may cancel the previous callback.
        action(ready)
    }
    fun begin(): Long? {
        if (!pending || running != null) return null
        return (++generation).also { running = it }
    }
    fun completed(ticket: Long) {
        if (running != ticket) return
        running = null
        pending = false
    }
    fun cancelled(ticket: Long) {
        if (running == ticket) running = null // A lifecycle interruption does not fulfil the intent.
    }
    fun pause() {
        generation++
        running = null // Native completion queued for the old owner cannot acknowledge a resumed attempt.
    }
}

/** Event-driven status only: no clock, polling, retry, tile download or per-frame counter. */
internal data class MapLoadState(val styleReady: Boolean = false, val detailsPending: Boolean = true) {
    fun styleLoading() = MapLoadState()
    fun styleLoaded() = MapLoadState(styleReady = true)
    fun cameraChanged() = if (detailsPending) this else copy(detailsPending = true)
    fun rendered(fully: Boolean): MapLoadState =
        if (!styleReady || detailsPending == !fully) this else copy(detailsPending = !fully)
    val pending get() = !styleReady || detailsPending
}
