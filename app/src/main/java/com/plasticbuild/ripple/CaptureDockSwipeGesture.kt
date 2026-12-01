package com.plasticbuild.ripple

import kotlin.math.abs
import kotlin.math.max

/** Single-pointer arbitration shared by Compose, native toolbars and the drawn selection bubble. */
class CaptureDockSwipeGesture(private val slop: Float, distance: Float) {
    private enum class Axis { PENDING, HORIZONTAL, VERTICAL, BLOCKED }
    private val distance = max(distance, slop * 2f)
    private var axis = Axis.PENDING
    private var active = false
    private var x = 0f
    private var y = 0f
    private var dy = 0f
    val consumed: Boolean get() = active && (axis == Axis.VERTICAL || axis == Axis.BLOCKED)

    fun begin(x: Float, y: Float) {
        this.x = x; this.y = y; dy = 0f; active = true; axis = Axis.PENDING
    }
    fun move(x: Float, y: Float) {
        if (!active) return
        dy = y - this.y
        if (axis != Axis.PENDING) return
        val dx = abs(x - this.x)
        val vertical = abs(dy)
        // Once horizontal scrolling owns the stream, a later diagonal does not steal it.
        if (dx > slop && dx >= vertical) axis = Axis.HORIZONTAL
        else if (vertical > slop && vertical > dx * 1.25f) axis = Axis.VERTICAL
    }
    /** Additional pointers cancel the toolbar operation and its pending child click. */
    fun block() { if (active) axis = Axis.BLOCKED }
    /** true=top, false=bottom; short/aborted/horizontal/multi-pointer streams never dock. */
    fun finish(): Boolean? {
        val result = if (active && axis == Axis.VERTICAL && abs(dy) >= distance) dy < 0 else null
        cancel()
        return result
    }
    fun cancel() { active = false; axis = Axis.PENDING; dy = 0f }
}
